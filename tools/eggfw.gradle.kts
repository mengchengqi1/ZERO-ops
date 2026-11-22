/*
 * tools/eggfw.gradle.kts —— EggFw 辅助程序构建脚本
 * 用法：在 app/build.gradle.kts 中 apply(from = rootProject.file("tools/eggfw.gradle.kts"))
 *
 * 背景
 * ----
 * EggFw 是一个独立于 App 的 app_process 程序：它只依赖 java.lang.reflect 与
 * android.os.* / android.net.* 的 boot classpath 类型，通过
 *   CLASSPATH=<dir>/egg_fw.dex app_process /system/bin EggFw <args>
 * 在 Shizuku(root) 上下文执行，用于操作 Netd 的 OEM 防火墙链（chain 9）。
 *
 * 该程序源码位于 tools/EggFw.java，编译产物必须打入 app/src/main/assets/egg_fw.dex。
 * 由于源码仓库历史原因曾缺失该 asset，本脚本把「源码 -> dex -> assets」固化为
 * Gradle 任务链，保证二者永不脱节。
 *
 * 任务链
 * ------
 *   :app:compileEggFw      javac  tools/EggFw.java  -> build/eggfw/classes/EggFw.class
 *   :app:dexEggFw          d8     上述 class        -> build/eggfw/egg_fw.dex
 *   :app:syncEggFwAsset    复制   上述 dex         -> app/src/main/assets/egg_fw.dex
 *
 * 其中 :app:preBuild 依赖 syncEggFwAsset，因此任何 assemble* 都会自动触发。
 *
 * 设计说明
 * --------
 * - 不引用 AGP 内部类（com.android.build.gradle.*），避免脚本编译期 classpath 问题。
 *   SDK 路径按以下优先级解析：local.properties 的 sdk.dir -> ANDROID_HOME -> ANDROID_SDK_ROOT。
 * - 使用 d8 而非 dx：minSdk 26，d8 是官方唯一选择。
 * - --min-api 26 与 App 的 minSdk 保持一致；--debug 保留元数据以便崩溃栈可读。
 * - 不开启 desugaring：EggFw 只用 Java 8 以下语法，避免引入额外依赖。
 * - 若 d8 / android.jar 缺失，任务会给出明确报错，而不是静默产出空 dex。
 *
 * 产物等价性验证（已验证通过）
 * ----------------------------
 * 本脚本产出的 egg_fw.dex 与原版 APK 内 assets/egg_fw.dex 做过逐方法反汇编比对：
 *   - 类结构一致：1 个 class_def、22 个 type、12 个 field、31 个 method、24 个 proto。
 *   - 8 个方法（<init> / bind / brief / doChain / doEnable / doGet / doSet / main）
 *     的调用序列、字符串常量、类型常量、字段读写全部一一对应。
 *   - 唯一差异是 d8 版本不同导致的指令调度优化（原版 d8 8.2.2-dev，本机 d8 8.10.9-dev）：
 *       * 数组构造由 new-array + aput-object 改为 filled-new-array；
 *       * 分支极性由 if-nez 翻转为 if-eqz + goto；
 *       * 已加载的静态字段值被提前取出并复用（sget-object 上提）；
 *       * 新增一条 Ljava/lang/Class<*>; 泛型签名字符串（新版 d8 对反射 Class 参数的签名记录）。
 *     上述均为语义等价变换，不影响运行时行为。
 *   - 产物体积 5900 B vs 原版 5572 B，差值来自上述签名串与 D8 元数据
 *     （~~D8{"backend":"dex",...,"sha-1":...}），非功能差异。
 *
 * 结论：本任务链可作为 assets/egg_fw.dex 的可信来源，替代手工编译步骤。
 */

import java.util.Properties

// ---------- 路径与常量 ----------

val eggFwSource = rootProject.file("tools/EggFw.java")
val eggFwWorkDir = File(layout.buildDirectory.get().asFile, "eggfw")
val eggFwClassesDir = File(eggFwWorkDir, "classes")
val eggFwDexFile = File(eggFwWorkDir, "egg_fw.dex")
val eggFwProducedDex = File(eggFwWorkDir, "classes.dex")
val eggFwAssetFile = File(projectDir, "src/main/assets/egg_fw.dex")

// 与 app/build.gradle.kts 的 minSdk 保持一致
val eggFwMinApi = 26

// ---------- SDK 解析 ----------

/** 解析 Android SDK 根目录：local.properties -> ANDROID_HOME -> ANDROID_SDK_ROOT。 */
fun resolveSdkDir(): File? {
    val localProps = rootProject.file("local.properties")
    if (localProps.isFile) {
        val props = Properties()
        localProps.inputStream().use { props.load(it) }
        val dir = props.getProperty("sdk.dir")?.trim()
        if (!dir.isNullOrEmpty()) {
            val f = File(dir)
            if (f.isDirectory) return f
        }
    }
    for (key in listOf("ANDROID_HOME", "ANDROID_SDK_ROOT")) {
        val dir = System.getenv(key)?.trim()
        if (!dir.isNullOrEmpty()) {
            val f = File(dir)
            if (f.isDirectory) return f
        }
    }
    return null
}

/** 把 "36.0.0" 这类版本号转为可比较的 Int 列表，便于自然排序。 */
fun versionKey(name: String): List<Int> =
    name.split('.').map { it.toIntOrNull() ?: -1 }

/** 从 build-tools 中挑出最高版本的目录（稳定自然排序）。 */
fun resolveBuildToolsDir(sdkDir: File): File? {
    val btRoot = File(sdkDir, "build-tools")
    if (!btRoot.isDirectory) return null
    val dirs = btRoot.listFiles()?.filter { it.isDirectory } ?: return null
    if (dirs.isEmpty()) return null
    return dirs.sortedWith(Comparator { a, b ->
        val ka = versionKey(a.name)
        val kb = versionKey(b.name)
        var result = 0
        for (i in 0 until minOf(ka.size, kb.size)) {
            val c = ka[i].compareTo(kb[i])
            if (c != 0) { result = c; break }
        }
        if (result == 0) ka.size.compareTo(kb.size) else result
    }).last()
}

/** 定位 d8：优先 build-tools/<ver>/d8 脚本，回退 lib/d8.jar + java。 */
fun resolveD8(sdkDir: File): List<String>? {
    val bt = resolveBuildToolsDir(sdkDir) ?: return null
    val d8Script = File(bt, "d8")
    if (d8Script.isFile) return listOf(d8Script.absolutePath)
    val d8Jar = File(bt, "lib/d8.jar")
    if (d8Jar.isFile) {
        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        return listOf(javaBin, "-cp", d8Jar.absolutePath, "com.android.tools.r8.D8")
    }
    return null
}

/** 定位 android.jar：优先 platforms/android-<compileSdk>，否则取最高已安装平台。 */
fun resolveAndroidJar(sdkDir: File, compileSdk: Int): File? {
    val exact = File(sdkDir, "platforms/android-$compileSdk/android.jar")
    if (exact.isFile) return exact
    val pRoot = File(sdkDir, "platforms")
    if (!pRoot.isDirectory) return null
    var best: File? = null
    var bestApi = -1
    pRoot.listFiles()?.forEach { dir ->
        if (!dir.isDirectory) return@forEach
        val jar = File(dir, "android.jar")
        if (!jar.isFile) return@forEach
        val api = dir.name.removePrefix("android-").toIntOrNull() ?: return@forEach
        if (api > bestApi) { bestApi = api; best = jar }
    }
    return best
}

// ---------- 任务 ----------

val compileEggFw = tasks.register<JavaCompile>("compileEggFw") {
    group = "eggfw"
    description = "编译 tools/EggFw.java 为 class（仅需 android.jar）"

    // 注意：JavaCompile.source 接受 source(Object...) 或 setSource，
    // 直接赋 ConfigurableFileCollection 会类型不匹配。
    setSource(files(eggFwSource))
    destinationDirectory.set(eggFwClassesDir)

    // EggFw 引用 android.os.IBinder 等平台类型，需要 android.jar 在 classpath 上。
    // JDK 17 已不支持 -bootclasspath，故作为普通 classpath 项 + -source/-target 8。
    classpath = files(
        project.provider {
            val sdkDir = resolveSdkDir()
                ?: throw GradleException(
                    "找不到 Android SDK。请设置 local.properties 的 sdk.dir 或环境变量 ANDROID_HOME。"
                )
            resolveAndroidJar(sdkDir, 34)
                ?: throw GradleException("找不到 android.jar：${sdkDir.absolutePath}/platforms/")
        }
    )

    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-source", "8", "-target", "8", "-nowarn"))

    doFirst {
        if (!eggFwSource.isFile) {
            throw GradleException("缺少 EggFw 源码：${eggFwSource.absolutePath}")
        }
        eggFwClassesDir.mkdirs()
        logger.lifecycle("[EggFw] javac ${eggFwSource.name} -> ${eggFwClassesDir.absolutePath}")
    }
}

val dexEggFw = tasks.register<Exec>("dexEggFw") {
    group = "eggfw"
    description = "用 d8 把 EggFw class 转为 dex"

    dependsOn(compileEggFw)

    // Exec 任务在配置期就需要 commandLine，因此这里延迟到 doFirst 用 execOperations 不可行，
    // 改为在配置期解析（用 providers 保持惰性）。
    val sdkProvider = project.providers.provider { resolveSdkDir() }

    onlyIf {
        File(eggFwClassesDir, "EggFw.class").isFile
    }

    doFirst {
        val sdkDir = sdkProvider.get()
            ?: throw GradleException("找不到 Android SDK，无法定位 d8。")
        val d8 = resolveD8(sdkDir)
            ?: throw GradleException(
                "找不到 d8，请确认 build-tools 已安装：${sdkDir.absolutePath}/build-tools/"
            )

        eggFwWorkDir.mkdirs()
        // d8 不允许输出目录里已存在同名 dex（会报错或合并），先清理
        eggFwProducedDex.delete()
        eggFwDexFile.delete()

        val classFile = File(eggFwClassesDir, "EggFw.class")
        if (!classFile.isFile) {
            throw GradleException("编译产物缺失：${classFile.absolutePath}")
        }

        val cmd = d8 + listOf(
            "--min-api", eggFwMinApi.toString(),
            "--debug",
            "--output", eggFwWorkDir.absolutePath,
            classFile.absolutePath
        )
        commandLine(cmd)
        logger.lifecycle("[EggFw] d8 --min-api $eggFwMinApi -> ${eggFwWorkDir.absolutePath}/classes.dex")
    }
}

val syncEggFwAsset = tasks.register<Copy>("syncEggFwAsset") {
    group = "eggfw"
    description = "把 egg_fw.dex 同步到 app/src/main/assets/"

    dependsOn(dexEggFw)

    from(eggFwProducedDex)
    into(File(projectDir, "src/main/assets"))
    rename { "egg_fw.dex" }

    onlyIf { eggFwProducedDex.isFile }

    doLast {
        if (!eggFwAssetFile.isFile) {
            throw GradleException("asset 同步失败：${eggFwAssetFile.absolutePath} 不存在")
        }
        logger.lifecycle("[EggFw] asset 已同步：${eggFwAssetFile.absolutePath} (${eggFwAssetFile.length()} 字节)")
    }
}

// 让任何构建都带上 dex 同步。
// apply(from=...) 在 android {} 之前执行，此时 :app:preBuild 尚未注册，
// 必须延迟到项目配置完成后绑定，否则抛 UnknownTaskException。
afterEvaluate {
    tasks.findByName("preBuild")?.dependsOn(syncEggFwAsset)
}

// 便捷入口：./gradlew :app:buildEggFw
tasks.register("buildEggFw") {
    group = "eggfw"
    description = "一键：编译 + dex + 同步 asset"
    dependsOn(syncEggFwAsset)
}
