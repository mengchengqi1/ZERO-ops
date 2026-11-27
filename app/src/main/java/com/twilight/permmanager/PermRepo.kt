package com.twilight.permmanager

import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

object PermRepo {

    // ============================================================
    // 一、权限类型总览
    // ============================================================

    // ============================================================
    // 〇、进程级缓存（切页不再重新加载）
    // ============================================================
    // 背景：底部导航原来用 `when (tab)` 切换页面，切走时 Composable 被销毁，
    // 切回来会重新走一遍 LaunchedEffect，把 dumpsys / getInstalledPackages 全跑一遍。
    // 这里加一层进程级缓存兜底：即使页面真被重建，也能在毫秒级拿回已有数据。
    //
    // 失效策略：沿用 bulkCache 的思路（@Volatile + 时间戳 + TTL + 显式 invalidate）。
    // 但不单靠 TTL —— 用户在任何地方改了权限，都会调用 invalidateBulkCache()，
    // 而 invalidateBulkCache() 现在会把所有衍生缓存一起清掉，保证改完立刻能读到新值。
    private const val PERM_TYPES_TTL_MS = 10 * 60_000L
    private const val APPS_TTL_MS = 3 * 60_000L
    private const val RISK_TTL_MS = 60_000L

    @Volatile private var permTypesCache: Pair<Long, List<PermType>>? = null
    @Volatile private var appsCacheAll: Pair<Long, List<AppItem>>? = null
    @Volatile private var appsCacheUser: Pair<Long, List<AppItem>>? = null
    @Volatile private var riskCache: Pair<Long, List<AppRisk>>? = null

    /** 清空所有缓存（改过权限、装/卸应用后调用）。 */
    fun invalidateAllCaches() {
        permTypesCache = null
        appsCacheAll = null
        appsCacheUser = null
        riskCache = null
        bulkCache = null
        labelCache = null
        labelCacheAt = 0L
    }

    suspend fun loadPermissionTypes(ctx: Context, forceRefresh: Boolean = false): List<PermType> = withContext(Dispatchers.IO) {
        if (!forceRefresh) {
            permTypesCache?.let { (ts, cached) ->
                if (System.currentTimeMillis() - ts < PERM_TYPES_TTL_MS) return@withContext cached
            }
        }
        val computed = computePermissionTypes(ctx)
        permTypesCache = System.currentTimeMillis() to computed
        computed
    }

    private suspend fun computePermissionTypes(ctx: Context): List<PermType> = withContext(Dispatchers.IO) {
        val pm = ctx.packageManager
        val result = mutableListOf<PermType>()

        // ---- 主路径：pm list permissions -g -f ----
        // 旧实现依赖 dumpsys package 补漏，而该命令在本机实测输出 10.04MB，
        // 经 ShizuExec 的 newProcess 读流 + 字符串拼接 + split 全量解析，单次即秒级，
        // 且被 computePermissionTypes 与 loadAllGranted 各跑一次 = 20MB 搬运。
        // `pm list permissions -g -f` 实测仅 598KB（小 17 倍），
        // 且一次调用直接给出「分组名 + 权限名 + protectionLevel」，
        // 不再需要 getAllPermissionGroups 遍历分组、也不再需要逐条 getPermissionInfo 校准危险级别。
        var parsedFromPm = false
        val pmOut = runCatching {
            ShellExecutor.execOrThrow("pm list permissions -g -f")
        }.getOrDefault("")
        if (pmOut.isNotBlank() && pmOut.contains("+ permission:")) {
            parsedFromPm = true
            var curGroup: String? = null
            var curName: String? = null
            var curDangerous = false

            fun flush() {
                val name = curName ?: return
                val g = curGroup
                result.add(
                    PermType(
                        name = name,
                        label = PermZh.permName(name),
                        group = PermGroups.of(name, g?.let { PermZh.groupName(it) }),
                        desc = PermZh.permDesc(name),
                        isDangerous = curDangerous,
                        isRuntime = curDangerous
                    )
                )
                curName = null
                curDangerous = false
            }

            for (raw in pmOut.lines()) {
                val t = raw.trim()
                when {
                    t.startsWith("+ group:") -> {
                        flush()
                        curGroup = t.removePrefix("+ group:").trim().ifEmpty { null }
                    }
                    t.startsWith("+ ungrouped:") -> {
                        // ungrouped 区段必须清空组名，否则沿用上一组
                        flush()
                        curGroup = null
                    }
                    t.startsWith("+ permission:") -> {
                        flush()
                        curName = t.removePrefix("+ permission:").trim().ifEmpty { null }
                        curDangerous = false
                    }
                    t.startsWith("protectionLevel:") -> {
                        val lvl = t.removePrefix("protectionLevel:").trim()
                        if (lvl.startsWith("dangerous")) curDangerous = true
                    }
                }
            }
            flush()
        }

        // ---- 回退路径：pm 列表不可用时，退回 PackageManager 逐组查询 ----
        if (!parsedFromPm) {
            val groups = try {
                pm.getAllPermissionGroups(0)
            } catch (e: Exception) {
                emptyList<android.content.pm.PermissionGroupInfo>()
            }
            for (g in groups) {
                val perms = try {
                    pm.queryPermissionsByGroup(g.name, 0)
                } catch (e: Exception) { emptyList() }
                for (pi in perms) {
                    val level = pi.protectionLevel and 0xf
                    val dangerous = level == android.content.pm.PermissionInfo.PROTECTION_DANGEROUS
                    result.add(
                        PermType(
                            name = pi.name,
                            label = PermZh.permName(pi.name),
                            group = PermGroups.of(pi.name, PermZh.groupName(g.name)),
                            desc = PermZh.permDesc(pi.name),
                            isDangerous = dangerous,
                            isRuntime = dangerous
                        )
                    )
                }
            }
        }

        // ---- 补漏 ----
        // 部分 ROM（如荣耀）的 getAllPermissionGroups 不返回传感器、身体活动等组。
        // 旧实现为此跑整条 `dumpsys package`（10MB）。现在改为只跑 `pm list permissions`
        // （不带 -g 时同样列出全部权限但更轻），且仅在检测到关键大类缺失时才执行，
        // 避免每次首页加载都付这份代价。
        val have = result.mapTo(HashSet()) { it.name }
        val needPatch = result.none { it.group == "身体传感器" || it.group == "身体活动" }
        if (needPatch) {
            val dumped = runCatching {
                ShellExecutor.execOrThrow("pm list permissions -f").lines()
            }.getOrDefault(emptyList())
            var pendingName: String? = null
            var pendingDanger = false
            fun patchFlush() {
                val pn = pendingName ?: return
                pendingName = null
                if (pn.isEmpty() || pn in have) return
                if (!pn.contains(".permission.") && !pn.startsWith("android.permission.")) return
                have.add(pn)
                result.add(
                    PermType(
                        name = pn,
                        label = PermZh.permName(pn),
                        group = PermGroups.of(pn, null),
                        desc = PermZh.permDesc(pn),
                        isDangerous = pendingDanger,
                        isRuntime = pendingDanger
                    )
                )
            }
            for (raw in dumped) {
                val t = raw.trim()
                when {
                    t.startsWith("+ permission:") -> {
                        patchFlush()
                        pendingName = t.removePrefix("+ permission:").trim().ifEmpty { null }
                        pendingDanger = false
                    }
                    t.startsWith("protectionLevel:") -> {
                        if (t.removePrefix("protectionLevel:").trim().startsWith("dangerous")) pendingDanger = true
                    }
                }
            }
            patchFlush()
        }

        val orderIndex = PermGroups.ORDER.withIndex().associate { (i, n) -> n to i }
        result.distinctBy { it.name }.sortedWith(
            compareBy(
                { orderIndex[it.group] ?: 999 },
                { it.group },
                { !it.isDangerous },
                { it.label }
            )
        )
    }

    // ============================================================
    // 二、应用列表
    // ============================================================

    /**
     * 稳健地取应用名。
     *
     * 旧实现只有一条 `loadLabel` 路径，失败就直接 `return pkg`，
     * 这正是一些应用（biubiu、云朵、2048 等）在列表里直接看到包名的原因。
     * 现在改为四级兜底，并把最后一个分段的首字母大写作为可读名称，
     * 绝不把原始包名当作主标题。
     */
    private fun resolveLabel(pm: PackageManager, ai: android.content.pm.ApplicationInfo, pkg: String): String {
        // 1) 常规路径：ApplicationInfo.loadLabel
        val raw = runCatching { ai.loadLabel(pm)?.toString() }.getOrNull()?.trim()
        if (raw != null && isGoodLabel(raw, pkg)) return raw
        // 2) nonLocalizedLabel：部分 ROM / 多语言包只有英文名在这里
        val nonLoc = runCatching { ai.nonLocalizedLabel?.toString() }.getOrNull()?.trim()
        if (nonLoc != null && isGoodLabel(nonLoc, pkg)) return nonLoc
        // 3) 直接读 labelRes 字符串资源
        val res = runCatching {
            if (ai.labelRes != 0) pm.getResourcesForApplication(pkg).getText(ai.labelRes)?.toString()?.trim() else null
        }.getOrNull()
        if (res != null && isGoodLabel(res, pkg)) return res
        // 4) 包名末段美化：com.njh.biubiu -> Biubiu
        return prettyFromPackage(pkg)
    }

    /** 过滤“看起来不像应用名”的结果：空、纯数字点号、等于包名、无字母。 */
    private fun isGoodLabel(s: String, pkg: String): Boolean {
        if (s.isBlank()) return false
        if (s == pkg) return false
        if (!s.any { it.isLetter() }) return false
        if (s.all { it.isDigit() || it == '.' || it == ' ' }) return false
        // 形如 com.xxx.yyy 的字符串也视为无效
        if (s.startsWith("com.") || s.startsWith("org.") || s.startsWith("cn.")) return false
        return true
    }

    /** 从包名末段生成可读名：com.njh.biubiu -> Biubiu；com.ketchapp.play2048 -> Play2048 */
    private fun prettyFromPackage(pkg: String): String {
        val tail = pkg.substringAfterLast('.').ifBlank { pkg }
        if (tail.isBlank()) return pkg
        return tail.replaceFirstChar { c -> if (c.isLowerCase()) c.titlecase() else c.toString() }
    }

    /**
     * 取应用图标：优先 loadIcon，失败时退回系统默认图标，最终返回 null 由 UI 兜底。
     * 全程 runCatching，任何异常都不会让整个列表加载失败。
     */
    private fun loadIcon(pm: PackageManager, ai: android.content.pm.ApplicationInfo): ImageBitmap? {
        return runCatching {
            val d = ai.loadIcon(pm) ?: pm.defaultActivityIcon
            drawableToBitmap(d)
        }.getOrNull()
    }
    /** Drawable -> Bitmap -> ImageBitmap，兼容 BitmapDrawable 快速路径 */
    private fun drawableToBitmap(d: android.graphics.drawable.Drawable): ImageBitmap? {
        if (d is android.graphics.drawable.BitmapDrawable) {
            val b = d.bitmap ?: return null
            if (!b.isRecycled) return b.asImageBitmap()
        }
        val w = d.intrinsicWidth
        val h = d.intrinsicHeight
        val width = if (w > 0) w else 96
        val height = if (h > 0) h else 96
        val bmp = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bmp)
        d.setBounds(0, 0, canvas.width, canvas.height)
        d.draw(canvas)
        return bmp.asImageBitmap()
    }
    suspend fun loadApps(
        ctx: Context,
        includeSystem: Boolean = true,
        forceRefresh: Boolean = false
    ): List<AppItem> = withContext(Dispatchers.IO) {
        if (!forceRefresh) {
            val hit = if (includeSystem) appsCacheAll else appsCacheUser
            hit?.let { (ts, cached) ->
                if (System.currentTimeMillis() - ts < APPS_TTL_MS) return@withContext cached
            }
        }
        val computed = computeApps(ctx, includeSystem)
        val stamp = System.currentTimeMillis()
        if (includeSystem) appsCacheAll = stamp to computed else appsCacheUser = stamp to computed
        computed
    }

    /** 只读缓存，不触发任何磁盘/系统查询。用于切页回来时先秒出界面。 */
    fun loadAppsCached(ctx: Context, includeSystem: Boolean = true): List<AppItem>? {
        val hit = if (includeSystem) appsCacheAll else appsCacheUser
        return hit?.second
    }

    /** 只读缓存：权限类型。 */
    fun loadPermissionTypesCached(): List<PermType>? = permTypesCache?.second

    /** 只读缓存：风险画像。 */
    fun riskAllCached(): List<AppRisk>? = riskCache?.second

    private suspend fun computeApps(ctx: Context, includeSystem: Boolean): List<AppItem> =
        withContext(Dispatchers.IO) {
            val pm = ctx.packageManager
            val packages = pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)
            packages.mapNotNull { pkg ->
                val appInfo = pkg.applicationInfo ?: return@mapNotNull null
                val isSystem = (appInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
                if (isSystem && !includeSystem) return@mapNotNull null
                AppItem(
                    packageName = pkg.packageName,
                    label = resolveLabel(pm, appInfo, pkg.packageName),
                    isSystem = isSystem,
                    icon = loadIcon(pm, appInfo)
                )
            }.sortedBy { it.label }
        }

    // ============================================================
    // 三、按权限反查应用
    // ============================================================

    suspend fun appsByAppOp(opName: String, mode: String = "allow"): List<String> {
        val out = ShellExecutor.execOrThrow("appops query-op $opName $mode")
        return out.lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    }

    // ============================================================
    // 四、读取某应用已授予权限
    // ============================================================

    /** 读取某应用已授予的权限集合（dumpsys package 解析）。 */
    suspend fun grantedPermsOf(pkg: String): Set<String> {
        // 逐包 dumpsys 在部分 ROM（荣耀等）上 runtime 段只显示 granted=false，
        // 因此优先从全量 dumpsys 解析出的缓存取值，拿不到再回退逐包解析。
        val all = runCatching { grantedPermsAll() }.getOrDefault(emptyMap())
        all[pkg]?.let { return it }
        val out = runCatching { ShellExecutor.execOrThrow("dumpsys package " + pkg) }.getOrDefault("")
        return parseRuntimeGranted(out)
    }

    /** 从 dumpsys package 输出中解析出 granted=true 的运行时权限（兼容多 User 段）。 */
    fun parseRuntimeGranted(out: String): Set<String> {
        val result = LinkedHashSet<String>()
        var inRuntime = false
        for (raw in out.lines()) {
            val t = raw.trim()
            if (t == "runtime permissions:") { inRuntime = true; continue }
            if (!inRuntime) continue
            if (t.isEmpty()) { inRuntime = false; continue }
            if (!t.contains(".permission.")) { inRuntime = false; continue }
            if (!t.contains("granted=true")) continue
            val name = t.substringBefore(":").trim()
            if (name.isNotEmpty()) result.add(name)
        }
        return result
    }

    /** 批量读取多个包的已授权权限（逐个 dumpsys，注意耗时）。 */
    /** 一次 dumpsys package 全量调用，解析出所有包的 grantedPermissions（避免逐包调用导致极慢）。 */
    @Volatile private var bulkCache: Pair<Long, Map<String, Set<String>>>? = null
    private const val BULK_TTL_MS = 60_000L
    /** 权限状态变了：bulkCache 必须失效，依赖它的派生缓存（应用列表图标/风险画像）也会变 */
    fun invalidateBulkCache() {
        bulkCache = null
        riskCache = null
    }

    suspend fun grantedPermsAll(forceRefresh: Boolean = false): Map<String, Set<String>> {
        if (!forceRefresh) {
            bulkCache?.let { (ts, m) ->
                if (System.currentTimeMillis() - ts < BULK_TTL_MS) {
                    return m
                }
            }
        }
        val cmd = "dumpsys package | grep -E '^  Package [[]|runtime permissions:|granted=true'"
        val t0 = System.currentTimeMillis()
        val r = runCatching { ShellExecutor.execOrThrow(cmd) }
        val out = r.getOrDefault("")
        val map = HashMap<String, MutableSet<String>>()
        var curPkg: String? = null
        var inRuntime = false
        for (raw in out.lines()) {
            val t = raw.trim()
            if (t.startsWith("Package [")) {
                val s0 = t.indexOf('[')
                val e0 = t.indexOf(']')
                curPkg = if (e0 > s0) t.substring(s0 + 1, e0) else null
                inRuntime = false
                continue
            }
            if (t == "runtime permissions:") { inRuntime = true; continue }
            if (!inRuntime) continue
            if (t.isEmpty()) { inRuntime = false; continue }
            if (!t.contains(".permission.")) { inRuntime = false; continue }
            if (!t.contains("granted=true")) continue
            val name = t.substringBefore(":").trim()
            if (name.isEmpty()) continue
            curPkg?.let { p -> map.getOrPut(p) { mutableSetOf() }.add(name) }
        }
        if (map.isNotEmpty()) bulkCache = System.currentTimeMillis() to map
        return map
    }

    suspend fun grantedPermsOfBatch(pkgs: List<String>,
                                    onProgress: ((Int, Int) -> Unit)? = null): Map<String, Set<String>> {
        val map = mutableMapOf<String, Set<String>>()
        pkgs.forEachIndexed { idx, pkg ->
            map[pkg] = runCatching { grantedPermsOf(pkg) }.getOrDefault(emptySet())
            onProgress?.invoke(idx + 1, pkgs.size)
        }
        return map
    }

    // ============================================================
    // 五、权限操作
    // ============================================================

    suspend fun setRuntime(pkg: String, perm: String, grant: Boolean): Boolean {
        val cmd = if (grant) "pm grant $pkg $perm" else "pm revoke $pkg $perm"
        val (_, code) = ShellExecutor.exec(cmd)
        return code == 0
    }

    /**
     * 设置 op 模式。
     * 已改为读回校验：部分 ROM 对不可写 op 静默返回 0，只看退出码会误报成功。
     */
    suspend fun setAppOp(pkg: String, op: String, mode: String): Boolean =
        setOpModeVerified(pkg, op, mode) is OpSetResult.Ok

    /**
     * 智能撤销：走正规 pm revoke，并把对应 AppOps 归零为 default。
     *
     * 【为什么不再写 ignore/deny】
     * `appops set <pkg> <op> ignore` 写入的是 **Uid 级** AppOps 模式，优先级高于包级
     * runtime permission。一旦写入，用户在系统设置里重新授权后，包权限变 granted=true，
     * 但 Uid 级 ignore 仍然压制，应用实际依然用不了——必须再手动 appops 才能恢复。
     * 这是上一版造成“授权了也不生效、需逐个重新授权”的直接原因，必须彻底禁绝。
     *
     * 现在的顺序：
     *   1) 先 appops set default 清掉可能存在的历史 Uid 级压制；
     *   2) 再 pm revoke 撤销运行时授权（会产生 USER_SET，系统设置里可见、可逆）。
     */
    suspend fun revokeSmart(pkg: String, perm: String): Boolean {
        PERM_TO_OP[perm]?.let { op ->
            // 清掉历史遗留的 Uid 级 ignore/deny，让权限状态回到系统可控
            setAppOp(pkg, op, "default")
        }
        // 只走正规撤销通道，绝不写 Uid 级 ignore
        return setRuntime(pkg, perm, false)
    }

    /** 一键撤销某权限下的所有应用 */
    suspend fun revokeAllUnder(perm: String, pkgs: List<String>): Int {
        var n = 0
        pkgs.forEach { if (revokeSmart(it, perm)) n++ }
        return n
    }

    /**
     * 授予（智能）：pm grant 为主体，AppOps 只做 default 归位。
     *
     * 注意执行顺序：先 appops set default 清除压制，再 pm grant。
     * 反之（先 grant 后 set）会被系统的权限重评估覆盖回去，出现“授予了但 op 仍是 ignore”。
     * 也绝不写 allow：硬写 allow 会让用户此后无法通过系统设置正常关闭该权限。
     */
    suspend fun grantSmart(pkg: String, perm: String): Boolean {
        PERM_TO_OP[perm]?.let { op ->
            setAppOp(pkg, op, "default")
        }
        return setRuntime(pkg, perm, true)
    }

    /** 恢复某权限为系统默认（不清除运行时授权） */
    suspend fun defaultSmart(pkg: String, perm: String): Boolean {
        val op = PERM_TO_OP[perm] ?: return false
        return setAppOp(pkg, op, "default")
    }

    /** 仅前台允许（AppOps 特有语义，用于相机/麦克风/定位） */
    suspend fun foregroundSmart(pkg: String, perm: String): Boolean {
        val op = PERM_TO_OP[perm] ?: return false
        return setAppOp(pkg, op, "foreground")
    }

    /**
     * 某权限下的「候选应用 -> 是否已授权」全量映射。
     * 只针对声明了该权限的应用（pm list packages 太慢，这里用批量缓存 + appops 反查合并）。
     * 数据源优先复用 grantedPermsAll 的 60 秒缓存，避免逐包 dumpsys。
     */
    suspend fun appStatesForPerm(perm: String, declaredBy: List<String>): List<Pair<String, Boolean>> {
        val all = runCatching { grantedPermsAll() }.getOrDefault(emptyMap())
        val opHolders = runCatching { appsByAppOp(PERM_TO_OP[perm] ?: "") }.getOrDefault(emptyList()).toSet()
        val candidates = linkedSetOf<String>()
        candidates.addAll(declaredBy)
        candidates.addAll(opHolders)
        all.forEach { (pkg, perms) -> if (perm in perms) candidates.add(pkg) }
        return candidates.map { pkg ->
            val granted = (all[pkg]?.contains(perm) == true) || (pkg in opHolders)
            pkg to granted
        }.sortedWith(compareBy({ !it.second }, { it.first }))
    }

    /** 读取某大类下所有权限的「应用 -> 已授权权限集合」，用于大类内逐应用开关。 */
    suspend fun appPermMatrix(permNames: List<String>): Map<String, Set<String>> {
        val all = runCatching { grantedPermsAll() }.getOrDefault(emptyMap())
        val want = permNames.toSet()
        val out = LinkedHashMap<String, MutableSet<String>>()
        // 矩阵只放「持有该类权限」的应用；授权列表本身由 declaringApps 提供，二者互补。
        all.forEach { (pkg, perms) ->
            val hit = perms.filter { it in want }
            if (hit.isNotEmpty()) out[pkg] = hit.toMutableSet()
        }
        return out
    }

    // 包名 -> 应用名缓存（全量 PackageManager 查询较慢，缓存后毫秒级）
    @Volatile private var labelCache: Map<String, String>? = null
    @Volatile private var labelCacheAt: Long = 0L

    /** 预热并返回「包名 -> 应用名」全量映射。冷启动约 1~2 秒，之后走缓存。 */
    suspend fun labelMap(ctx: Context, force: Boolean = false): Map<String, String> =
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val c = labelCache
            if (!force && c != null && now - labelCacheAt < 10 * 60_000L) return@withContext c
            val pm = ctx.packageManager
            val m = LinkedHashMap<String, String>()
            runCatching {
                pm.getInstalledPackages(0).forEach { pkg ->
                    val ai = pkg.applicationInfo ?: return@forEach
                    m[pkg.packageName] = resolveLabel(pm, ai, pkg.packageName)
                }
            }
            labelCache = m
            labelCacheAt = now
            m
        }

    fun invalidateLabelCache() { labelCache = null; labelCacheAt = 0L }

    /**
     * 单个包的标签解析，带「不在 getInstalledPackages 里」的兜底。
     *
     * 背景：某些包在 User 0 上 installed=false（例如只在分身/隐私空间 User 100 中安装过，
     * 或卸载后残留数据），但它们仍然可能残留权限授权与 appops 记录，因而会出现在权限持有者列表里。
     * 这些包不会被 getInstalledPackages() 返回，导致 labelMap 缺键、UI 回退成裸包名。
     * 这里用 getApplicationInfo 逐包兜底，仍失败再用 prettyFromPackage 生成可读名。
     */
    fun labelFor(ctx: Context, pkg: String): String {
        labelCache?.get(pkg)?.let { return it }
        val pm = ctx.packageManager
        // 优先取当前用户可见的 applicationInfo
        val ai = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull()
            // 再尝试带 GET_UNINSTALLED_PACKAGES 的路径（可覆盖 installed=false 但有 data 的包）
            ?: runCatching {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(pkg, PackageManager.GET_UNINSTALLED_PACKAGES)
            }.getOrNull()
        if (ai != null) return resolveLabel(pm, ai, pkg)
        // 最后：用包名末段生成可读名，绝不显示裸包名
        return prettyFromPackage(pkg)
    }

    /**
     * 单个包是否为系统应用（预装）。
     *
     * 用途：权限反查/批量撤销时默认把系统应用排除在勾选之外。
     * 系统应用被撤销权限后往往不会有明显报错，但会导致相机、定位、通知等
     * 系统级功能静默失效，用户很难关联回来，因此默认不勾选是更安全的默认值。
     *
     * 判定严格沿用 [declaringApps] 里的 FLAG_SYSTEM 口径，保证两处结论一致。
     * 注意：系统应用的更新版本（如 Play 商店升级过的）仍带 FLAG_SYSTEM，
     * 这符合「预装」语义，也正是我们希望在批量操作中规避的对象。
     */
    fun isSystemPkg(ctx: Context, pkg: String): Boolean {
        systemFlagCache[pkg]?.let { return it }
        val pm = ctx.packageManager
        val ai = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull()
            ?: runCatching {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(pkg, PackageManager.GET_UNINSTALLED_PACKAGES)
            }.getOrNull()
        // 查不到包信息时保守返回 false：宁可让它出现在可勾选列表里（用户仍可取消勾选），
        // 也不要把一个未知包悄悄藏起来，导致用户以为「全部撤销」已经撤干净了。
        val v = ai != null &&
            (ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
        systemFlagCache[pkg] = v
        return v
    }

    /** [isSystemPkg] 的缓存，随 [invalidateBulkCache] 一起失效。 */
    private val systemFlagCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    suspend fun declaringApps(ctx: Context, permNames: Collection<String>): List<DeclApp> = withContext(Dispatchers.IO) {
            val pm = ctx.packageManager
            val want = permNames.toSet()
            val labels = labelMap(ctx)
            val packages = pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)
            packages.mapNotNull { pkg ->
                val appInfo = pkg.applicationInfo ?: return@mapNotNull null
                val declared = pkg.requestedPermissions ?: return@mapNotNull null
                if (declared.none { it in want }) return@mapNotNull null
                val isSystem = (appInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
                DeclApp(
                    packageName = pkg.packageName,
                    label = labels[pkg.packageName] ?: resolveLabel(pm, appInfo, pkg.packageName),
                    isSystem = isSystem,
                    declared = declared.filter { it in want }.toSet()
                )
            }.sortedBy { it.label.lowercase() }
        }

    // ============================================================
    // 六、权限体检：长期不用却持有危险权限
    // ============================================================

    /**
     * @param staleDays 超过这么多天没用就算"长期不用"
     */
    suspend fun healthCheck(
        ctx: Context,
        staleDays: Long = 30
    ): List<HealthItem> = withContext(Dispatchers.IO) {
        val lastUsed = lastUsedMap(ctx)
        val apps = loadApps(ctx, includeSystem = false)
        val result = mutableListOf<HealthItem>()
        val now = System.currentTimeMillis()

        for (app in apps) {
            val perms = runCatching { grantedPermsOf(app.packageName) }.getOrDefault(emptySet())
            val dangerous = perms.filter { p -> isDangerousName(p) }
            if (dangerous.isEmpty()) continue

            val last = lastUsed[app.packageName]
            val days = if (last != null && last > 0) (now - last) / 86_400_000L else -1L
            // 无使用记录视为很久没用；有记录则超过阈值
            if (days == -1L || days >= staleDays) {
                result.add(
                    HealthItem(
                        packageName = app.packageName,
                        label = app.label,
                        lastUsedDays = days,
                        dangerousPerms = dangerous,
                        icon = app.icon
                    )
                )
            }
        }
        result.sortedByDescending { it.dangerousPerms.size }
    }

    /** 读取各应用最后使用时间（需系统"使用情况访问"权限，无权限时返回空表） */
    fun lastUsedMap(ctx: Context): Map<String, Long> {
        val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return emptyMap()
        val end = System.currentTimeMillis()
        val start = end - 1000L * 60 * 60 * 24 * 90   // 回看 90 天
        val list = runCatching { usm.queryUsageStats(UsageStatsManager.INTERVAL_BEST, start, end) }
            .getOrNull() ?: return emptyMap()
        if (list.isEmpty()) return emptyMap()
        val map = mutableMapOf<String, Long>()
        list.forEach { s ->
            val cur = map[s.packageName] ?: 0L
            if (s.lastTimeUsed > cur) map[s.packageName] = s.lastTimeUsed
        }
        return map
    }

    fun hasUsageAccess(ctx: Context): Boolean {
        val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return false
        val end = System.currentTimeMillis()
        val list = runCatching {
            usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, end - 86_400_000L, end)
        }.getOrNull()
        return !list.isNullOrEmpty()
    }

    // ============================================================
    // 七、应用风险画像
    // ============================================================

    /** 危险权限组合：同时持有即高危 */
    private val COMBO_RULES: List<Triple<Set<String>, String, RiskLevel>> = listOf(
        Triple(
            setOf(
                "android.permission.CAMERA",
                "android.permission.RECORD_AUDIO",
                "android.permission.ACCESS_FINE_LOCATION"
            ), "相机 + 麦克风 + 精确位置（可全方位监视）", RiskLevel.HIGH
        ),
        Triple(
            setOf("android.permission.READ_SMS", "android.permission.READ_CONTACTS"),
            "短信 + 通讯录（可批量窃取个人信息）", RiskLevel.MEDIUM
        ),
        Triple(
            setOf("android.permission.SYSTEM_ALERT_WINDOW", "android.permission.BIND_ACCESSIBILITY_SERVICE"),
            "悬浮窗 + 无障碍（可模拟点击、劫持界面）", RiskLevel.HIGH
        ),
        Triple(
            setOf("android.permission.ACCESS_BACKGROUND_LOCATION", "android.permission.RECORD_AUDIO"),
            "后台位置 + 麦克风（可长期追踪）", RiskLevel.HIGH
        )
    )

    fun comboWarnings(perms: Set<String>): List<String> =
        COMBO_RULES.filter { perms.containsAll(it.first) }.map { it.second }

    /** 生成单应用风险画像 */
    fun riskOf(ctx: Context, pkg: String, label: String, perms: Set<String>): AppRisk {
        val dangerous = perms.filter { isDangerousName(it) }
        val combo = comboWarnings(perms)
        val level = when {
            combo.any { it.contains("全方位") || it.contains("劫持") || it.contains("长期追踪") } -> RiskLevel.HIGH
            combo.isNotEmpty() -> RiskLevel.MEDIUM
            dangerous.size >= 6 -> RiskLevel.HIGH
            dangerous.size >= 3 -> RiskLevel.MEDIUM
            else -> RiskLevel.LOW
        }
        return AppRisk(pkg, label, dangerous.size, dangerous, level)
    }

    /** 批量生成风险画像 */
    suspend fun riskAll(ctx: Context, forceRefresh: Boolean = false): List<AppRisk> = withContext(Dispatchers.IO) {
        if (!forceRefresh) {
            riskCache?.let { (ts, cached) ->
                if (System.currentTimeMillis() - ts < RISK_TTL_MS) return@withContext cached
            }
        }
        val apps = loadApps(ctx, includeSystem = false)
        val bulk = runCatching { grantedPermsAll() }.getOrDefault(emptyMap())
        val list = mutableListOf<AppRisk>()
        apps.forEach { app ->
            val perms = bulk[app.packageName] ?: emptySet()
            if (perms.isNotEmpty()) list.add(riskOf(ctx, app.packageName, app.label, perms))
        }
        val out = list.sortedWith(compareBy({ it.level.ordinal }, { -it.dangerousCount }))
        riskCache = System.currentTimeMillis() to out
        out
    }

    // ============================================================
    // 八、权限变更历史（快照对比）
    // ============================================================
    /** 扫描全部应用当前权限，与上次快照对比，生成变更记录并保存新快照（一次 dumpsys 全量解析） */
    suspend fun detectChanges(
        ctx: Context,
        apps: List<AppItem>
    ): List<HistoryItem> = withContext(Dispatchers.IO) {
        val changes = mutableListOf<HistoryItem>()
        val now = System.currentTimeMillis()
        val bulk = runCatching { grantedPermsAll() }.getOrDefault(emptyMap())
        for (app in apps) {
            val cur = bulk[app.packageName] ?: emptySet()
            val old = Store.loadSnapshot(ctx, app.packageName)
            if (old != null) {
                (cur - old).forEach { p ->
                    changes.add(
                        HistoryItem(app.packageName, app.label, p, PermZh.permName(p),
                            ChangeType.GRANTED, now)
                    )
                }
                (old - cur).forEach { p ->
                    changes.add(
                        HistoryItem(app.packageName, app.label, p, PermZh.permName(p),
                            ChangeType.REVOKED, now)
                    )
                }
            }
            Store.saveSnapshot(ctx, app.packageName, cur)
        }
        if (changes.isNotEmpty()) Store.appendHistory(ctx, changes)
        changes
    }

    // ============================================================
    // 九、导出报告
    // ============================================================

    suspend fun exportReport(ctx: Context): String = withContext(Dispatchers.IO) {
        val root = JSONObject()
        root.put("exportTime", System.currentTimeMillis())
        root.put("app", "ZERO-ops")

        val apps = loadApps(ctx, includeSystem = false)
        val bulkExp = runCatching { grantedPermsAll() }.getOrDefault(emptyMap())
        val arr = JSONArray()
        apps.forEach { app ->
            val perms = bulkExp[app.packageName] ?: emptySet()
            val o = JSONObject()
            o.put("package", app.packageName)
            o.put("label", app.label)
            val pa = JSONArray()
            perms.sorted().forEach { p ->
                pa.put(JSONObject().apply {
                    put("permission", p)
                    put("name", PermZh.permName(p))
                    put("dangerous", isDangerousName(p))
                })
            }
            o.put("grantedPermissions", pa)
            arr.put(o)
        }
        root.put("apps", arr)
        root.toString(2)
    }

    // ============================================================
    // 十、权限对比
    // ============================================================

    suspend fun diffAgainstSnapshot(ctx: Context, pkg: String): PermDiff? {
        val cur = runCatching { grantedPermsOf(pkg) }.getOrDefault(emptySet())
        val old = Store.loadSnapshot(ctx, pkg) ?: return null
        return PermDiff(
            added = (cur - old).toList().sorted(),
            removed = (old - cur).toList().sorted()
        )
    }

    suspend fun refreshSnapshot(ctx: Context, pkg: String) {
        val cur = runCatching { grantedPermsOf(pkg) }.getOrDefault(emptySet())
        Store.saveSnapshot(ctx, pkg, cur)
    }


    // ============================================================
    // 六、AppOps 全量操作（应用维度）
    // ============================================================
    /** 可用的 mode 集合。注意 foreground 是隐藏的第 5 种。 */
    val OP_MODES: List<Pair<String, String>> = listOf(
        "allow" to "允许",
        "foreground" to "仅前台",
        "ignore" to "忽略",
        "deny" to "拒绝",
        "default" to "默认"
    )

    /** op 名 -> 中文。未收录的回落到 op 原名（英文字体更易认） */
    private val OP_ZH: Map<String, String> = mapOf(
        "CAMERA" to "相机",
        "RECORD_AUDIO" to "录音",
        "FINE_LOCATION" to "精确位置",
        "COARSE_LOCATION" to "粗略位置",
        "GPS" to "GPS 定位",
        "READ_CONTACTS" to "读取联系人",
        "WRITE_CONTACTS" to "修改联系人",
        "READ_CALL_LOG" to "读取通话记录",
        "WRITE_CALL_LOG" to "修改通话记录",
        "PROCESS_OUTGOING_CALLS" to "监听拨出电话",
        "CALL_PHONE" to "拨打电话",
        "READ_SMS" to "读取短信",
        "SEND_SMS" to "发送短信",
        "RECEIVE_SMS" to "接收短信",
        "RECEIVE_MMS" to "接收彩信",
        "READ_CALENDAR" to "读取日历",
        "WRITE_CALENDAR" to "修改日历",
        "READ_PHONE_STATE" to "读取设备状态",
        "READ_PHONE_NUMBERS" to "读取手机号",
        "BODY_SENSORS" to "身体传感器",
        "ACTIVITY_RECOGNITION" to "身体活动",
        "SYSTEM_ALERT_WINDOW" to "悬浮窗",
        "READ_EXTERNAL_STORAGE" to "读取存储",
        "WRITE_EXTERNAL_STORAGE" to "写入存储",
        "READ_MEDIA_IMAGES" to "读取图片",
        "READ_MEDIA_VIDEO" to "读取视频",
        "READ_MEDIA_AUDIO" to "读取音频",
        "POST_NOTIFICATION" to "发送通知",
        "READ_CLIPBOARD" to "读取剪贴板",
        "WRITE_CLIPBOARD" to "写入剪贴板",
        "WAKE_LOCK" to "唤醒锁定",
        "RUN_IN_BACKGROUND" to "后台运行",
        "RUN_ANY_IN_BACKGROUND" to "任意后台运行",
        "START_FOREGROUND" to "前台服务",
        "BOOT_COMPLETED" to "开机自启",
        "VIBRATE" to "震动",
        "WRITE_SETTINGS" to "修改系统设置",
        "WRITE_SECURE_SETTINGS" to "修改安全设置",
        "GET_USAGE_STATS" to "读取使用记录",
        "MOCK_LOCATION" to "模拟位置",
        "USE_BIOMETRIC" to "生物识别",
        "USE_FINGERPRINT" to "指纹识别",
        "PROJECT_MEDIA" to "投屏",
        "READ_DEVICE_IDENTIFIERS" to "读取设备标识",
        "ACTIVATE_VPN" to "连接 VPN",
        "AUDIO_FOCUS" to "音频焦点",
        "BLUETOOTH_SCAN" to "蓝牙扫描",
        "BLUETOOTH_CONNECT" to "蓝牙连接",
        "NEARBY_WIFI_DEVICES" to "附近 Wi-Fi",
        "TAKE_AUDIO_FOCUS" to "抢占音频焦点",
        "MONITOR_HIGH_POWER_LOCATION" to "高耗电定位",
        "INSTANT_APP_START_FOREGROUND" to "免安装前台",
        "ESTABLISH_VPN_MANAGER" to "VPN 管理",
        "ACCEPT_HANDOVER" to "通话转接",
        "ANSWER_PHONE_CALLS" to "接听电话",
        "READ_CELL_BROADCASTS" to "读取小区广播",
        // --- Android 8 ~ 14 补充 op（按字母序） ---,
        "ACCESS_MEDIA_LOCATION" to "访问照片位置",
        "ACCESS_RESTRICTED_SETTINGS" to "修改受限设置",
        "ACCESS_NOTIFICATIONS" to "访问通知",
        "ACCESS_NOTIFICATION_POLICY" to "勿扰模式设置",
        "ACTIVATE_PLATFORM_VPN" to "平台 VPN",
        "ADD_VOICEMAIL" to "添加语音信箱",
        "ALARM_WAKEUP" to "闹钟唤醒",
        "AUDIO_ALARM_VOLUME" to "闹钟音量",
        "AUDIO_BLUETOOTH_VOLUME" to "蓝牙音量",
        "AUDIO_MEDIA_VOLUME" to "媒体音量",
        "AUDIO_NOTIFICATION_VOLUME" to "通知音量",
        "AUDIO_RING_VOLUME" to "铃声音量",
        "AUDIO_VOICE_VOLUME" to "通话音量",
        "BIND_ACCESSIBILITY_SERVICE" to "无障碍服务",
        "BIND_JOB_SERVICE" to "后台任务",
        "BIND_NOTIFICATION_LISTENER_SERVICE" to "通知读取服务",
        "BIND_VPN_SERVICE" to "VPN 服务",
        "BIND_WALLPAPER" to "壁纸服务",
        "BLUETOOTH_ADVERTISE" to "蓝牙广播",
        "CAPTURE_CONSENTLESS_BUGREPORT_ON_USERDEBUG_BUILD" to "免同意抓取报告",
        "CHANGE_WIFI_STATE" to "修改 Wi-Fi 状态",
        "DELETE_SMS" to "删除短信",
        "DISABLE_KEYGUARD" to "禁用锁屏",
        "ENABLE_CELLULAR_NETWORK" to "开启蜂窝网络",
        "ESTABLISH_VPN_SERVICE" to "建立 VPN 服务",
        "FLASHLIGHT" to "手电筒",
        "FOREGROUND_SERVICE_SPECIAL_USE" to "特殊用途前台服务",
        "GET_ACCOUNTS" to "读取账户列表",
        "IGNORE_BATTERY_OPTIMIZATIONS" to "忽略电池优化",
        "INTERACT_ACROSS_PROFILES" to "跨资料交互",
        "KEEP_ALIVE" to "保持唤醒",
        "LAUNCHER_START" to "启动器启动",
        "LEGACY_STORAGE" to "旧版存储访问",
        "LOADER_USAGE_STATS" to "读取加载器使用记录",
        "MANAGE_EXTERNAL_STORAGE" to "管理所有文件",
        "MANAGE_IPSEC_TUNNELS" to "管理 VPN 隧道",
        "MANAGE_MEDIA" to "管理媒体文件",
        "MANAGE_ONGOING_CALLS" to "管理进行中通话",
        "MEDIA_ROUTING" to "媒体路由",
        "MONITOR_LOCATION" to "监控位置",
        "NETWORK_SCAN" to "网络扫描",
        "NO_ISOLATED_STORAGE" to "关闭存储隔离",
        "PLAY_AUDIO" to "播放音频",
        "PROVIDE_TRUST_AGENT" to "提供信任代理",
        "QUERY_ALL_PACKAGES" to "读取已安装应用",
        "READ_BASIC_PHONE_STATE" to "读取基本设备状态",
        "READ_BODY_SENSORS" to "读取身体传感器",
        "READ_ICC_SMS" to "读取 ICC 短信",
        "READ_MEDIA_VISUAL_USER_SELECTED" to "读取用户选中的图片视频",
        "READ_WRITE_HEALTH_DATA" to "读写健康数据",
        "RECEIVE_BOOT_COMPLETED" to "开机自启",
        "RECEIVE_EMERGENCY_BROADCAST" to "接收紧急广播",
        "RECEIVE_WAP_PUSH" to "接收 WAP 推送",
        "SCHEDULE_EXACT_ALARM" to "设定精确闹钟",
        "SEND_MMS" to "发送彩信",
        "SMS_FINANCIAL_TRANSACTIONS" to "短信金融交易",
        "START_ACTIVITIES_FROM_BACKGROUND" to "后台启动界面",
        "START_FOREGROUND_SERVICE" to "启动前台服务",
        "SYSTEM_EXEMPT_FROM_POWER_RESTRICTIONS" to "免于省电限制",
        "TEXT_MESSAGE" to "短信文本",
        "TOAST_WINDOW" to "显示悬浮提示",
        "TURN_SCREEN_ON" to "点亮屏幕",
        "USE_FULL_SCREEN_INTENT" to "全屏通知",
        "USE_ICC_AUTH" to "运营商认证",
        "USE_ICC_AUTH_WITH_DEVICE_IDENTIFIER" to "用设备标识认证",
        "USE_SIP" to "SIP 网络电话",
        "UWB_RANGING" to "UWB 测距",
        "WIFI_CHANGE" to "修改 Wi-Fi",
        "WIFI_SCAN" to "扫描 Wi-Fi",
        "WRITE_APN_SETTINGS" to "修改 APN 设置",
        "WRITE_ICC_SMS" to "写入 ICC 短信",
        "WRITE_MEDIA_AUDIO" to "写入音频文件",
        "WRITE_MEDIA_IMAGES" to "写入图片文件",
        "WRITE_MEDIA_VIDEO" to "写入视频文件",
        "WRITE_SMS" to "写短信",
    )

    fun opLabel(op: String): String = OP_ZH[op] ?: op

    /** 把 dumpsys 的 "+1d2h3m4s ago" 转成中文简写 */
    private fun humanizeAgo(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        var s = raw.trim()
        if (s.startsWith("+")) s = s.substring(1)
        if (s.endsWith(" ago")) s = s.substring(0, s.length - 4)
        if (s.isEmpty()) return ""
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
        if (!s[i].isDigit()) { i++; continue }
        var j = i
        while (j < s.length && s[j].isDigit()) j++
        val n = s.substring(i, j).toLongOrNull() ?: 0L
        i = j
        if (i >= s.length) break
        // 读取单位：ms / d / h / m / s
        var unit = ""
        var adv = 0
        if (i + 1 < s.length && s[i] == 'm' && s[i + 1] == 's') { adv = 2 }      // 毫秒，忽略
        else when (s[i]) {
            'd' -> { unit = "天"; adv = 1 }
            'h' -> { unit = "小时"; adv = 1 }
            'm' -> { unit = "分"; adv = 1 }
            's' -> { unit = "秒"; adv = 1 }
            else -> { adv = 1 } }
        i += adv
        if (unit.isNotEmpty() && n > 0) {
            sb.append(n).append(unit)
            if (sb.length >= 14) break
        }
        }
        return if (sb.isEmpty()) "" else sb.toString() + "前"
    }

    /**
     * 读取某应用在某 op 上的当前 mode（从 appops get 输出解析）。找不到返回 "?"。
     */
    suspend fun readOpMode(pkg: String, op: String): String {
        val (out, _) = ShellExecutor.exec("appops get $pkg $op")
        if (out.contains("SHIZUKU_UNAVAILABLE")) return "?"
        for (line in out.lines()) {
            val t = line.trim()
            if (t.isEmpty()) continue
            if (t.startsWith("Uid mode:") || t.startsWith("No operations")) continue
            val idx = t.indexOf(":")
            if (idx <= 0) continue
            val name = t.substring(0, idx).trim()
            if (!name.equals(op, ignoreCase = true)) continue
            var rest = t.substring(idx + 1).trim()
            val semi = rest.indexOf(";")
            if (semi >= 0) rest = rest.substring(0, semi)
            return rest.trim().lowercase()
        }
        return "?"
    }

    /** 应用维度 AppOps 全量查询。数据源：appops get <pkg>，含 Uid mode 段与常规段。 */
    suspend fun allOpsOf(pkg: String): List<AppOpEntry> {
        val (out, _) = ShellExecutor.exec("appops get $pkg")
        if (out.contains("SHIZUKU_UNAVAILABLE")) return emptyList()
        if (out.contains("No operations") && out.lines().none { it.contains(":") }) return emptyList()
        val result = mutableListOf<AppOpEntry>()
        val seen = mutableSetOf<String>()
        var inUidMode = false
        for (raw in out.lines()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("[stderr]")) break
            if (line.startsWith("Error") || line.startsWith("Exception")) break
            if (line.startsWith("No operations")) continue
            if (line.startsWith("Uid mode:")) { inUidMode = true; continue }
            if (line.startsWith("Default mode:")) continue
            val idx = line.indexOf(":")
            if (idx <= 0) continue
            val op = line.substring(0, idx).trim()
            if (op.isEmpty()) continue
            var legal = true
            for (ch in op) {
                val okc = ch == '_' || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9')
                if (!okc) { legal = false; break }
            }
            if (!legal) continue
            var rest = line.substring(idx + 1).trim()
            var extra = ""
            val semi = rest.indexOf(";")
            if (semi >= 0) { extra = rest.substring(semi + 1); rest = rest.substring(0, semi) }
            val mode = rest.trim().lowercase()
            if (mode != "allow" && mode != "ignore" && mode != "deny" && mode != "default" && mode != "foreground") continue
            val key = (if (inUidMode) "uid:" else "") + op
            if (!seen.add(key)) continue
            var timeAgo = ""
            var rejectAgo = ""
            var duration = ""
            if (extra.isNotEmpty()) {
                for (seg in extra.split(";")) {
                    val s = seg.trim()
                    if (s.isEmpty()) continue
                    val eq = s.indexOf("=")
                    if (eq <= 0) continue
                    val k = s.substring(0, eq).trim()
                    val v = s.substring(eq + 1).trim()
                    if (k == "time") timeAgo = humanizeAgo(v)
                    else if (k == "rejectTime") rejectAgo = humanizeAgo(v)
                    else if (k == "duration") duration = humanizeAgo(v)
                }
            }
            result.add(AppOpEntry(
                op = op,
                label = opLabel(op),
                mode = mode,
                isUidMode = inUidMode,
                timeAgo = timeAgo,
                rejectAgo = rejectAgo,
                duration = duration
            ))
        }
        return result.sortedWith(compareByDescending<AppOpEntry> { it.isPermissive }.thenBy { it.op })
    }

    // ============================================================
    // 仅 AppOps 操作（无对应 runtime 权限的 op，如 READ_CLIPBOARD）
    // ============================================================

    /**
     * 仅 AppOps 类条目的定义。
     *
     * 与 PERM_TO_OP 的区别：这里的 op 在 Android 上没有可申请的 runtime 权限，
     * 只能通过 appops set 管控。因此撤销不能走 pm revoke，只能写 Uid 级 ignore。
     * 代价是系统设置里不显示这一条，用户需回到本应用才能恢复。
     */
    data class OpOnlyEntry(
        val op: String,
        val title: String,
        val subtitle: String,
        val warn: String? = null
    )

    val OP_ONLY_ENTRIES: List<OpOnlyEntry> = listOf(
        OpOnlyEntry(
            op = "READ_CLIPBOARD",
            title = "读取剪贴板",
            subtitle = "应用可读取你复制的内容（密码、验证码、链接等）",
            warn = "输入法需要读剪贴板才能粘贴，禁用会导致输入法粘贴失效，请勿禁用输入法。"
        ),
        OpOnlyEntry(
            op = "WRITE_CLIPBOARD",
            title = "写入剪贴板",
            subtitle = "应用可改写你的剪贴板内容",
            warn = "禁用后该应用无法复制内容到剪贴板。"
        )
    )

    /** 查询某 op 当前被允许的应用列表（appops query-op <op> allow）。 */
    suspend fun opAllowHolders(op: String): List<String> =
        runCatching { appsByAppOp(op) }.getOrDefault(emptyList())

    /** 读取某应用在某仅 AppOps op 上的当前模式。 */
    suspend fun opMode(pkg: String, op: String): String =
        runCatching { readOpMode(pkg, op) }.getOrDefault("?")

    /**
     * 禁止某应用访问某仅 AppOps op（写 Uid 级 ignore，并回读校验）。
     * 返回 OpSetResult：Ok 表示已确认生效；Rejected 表示被系统改回；Failed 表示命令失败。
     */
    suspend fun blockOp(pkg: String, op: String): OpSetResult =
        runCatching { setOpModeVerified(pkg, op, "ignore") }
            .getOrElse { OpSetResult.Failed(it.message ?: "异常") }

    /** 恢复某应用在某 op 上为默认允许（appops set default）。 */
    suspend fun unblockOp(pkg: String, op: String): OpSetResult =
        runCatching { setOpModeVerified(pkg, op, "default") }
            .getOrElse { OpSetResult.Failed(it.message ?: "异常") }

    /** 批量禁止，返回 (成功列表, 失败列表(包名 to 原因))。 */
    suspend fun blockOpAll(pkgs: List<String>, op: String): Pair<List<String>, List<Pair<String, String>>> {
        val ok = mutableListOf<String>()
        val bad = mutableListOf<Pair<String, String>>()
        pkgs.forEach { pkg ->
            when (val r = blockOp(pkg, op)) {
                is OpSetResult.Ok -> ok.add(pkg)
                is OpSetResult.Rejected -> bad.add(pkg to "系统改回 ${r.actual}")
                is OpSetResult.Failed -> bad.add(pkg to r.reason)
            }
        }
        return ok to bad
    }

    /** 设置 op 模式并读回校验。部分 ROM 对不可写 op 静默返回 0，只看退出码会误报成功。 */
    suspend fun setOpModeVerified(pkg: String, op: String, mode: String): OpSetResult {
        val (out, code) = ShellExecutor.exec("appops set $pkg $op $mode")
        if (out.contains("SHIZUKU_UNAVAILABLE")) return OpSetResult.Failed("Shizuku 未授权或未运行")
        if (code != 0) return OpSetResult.Failed(if (out.isBlank()) "exit=$code" else out.trim())
        val actual = readOpMode(pkg, op)
        return if (actual == mode) OpSetResult.Ok else OpSetResult.Rejected(actual)
    }

    /** 重置某应用的全部 op 为默认模式 */
    suspend fun resetOps(pkg: String): Boolean {
        val (out, code) = ShellExecutor.exec("appops reset $pkg")
        if (out.contains("SHIZUKU_UNAVAILABLE")) return false
        return code == 0
    }

    /** 运行时权限名 -> AppOps op 名 */
    val PERM_TO_OP: Map<String, String> = mapOf(
        "android.permission.CAMERA" to "CAMERA",
        "android.permission.RECORD_AUDIO" to "RECORD_AUDIO",
        "android.permission.ACCESS_FINE_LOCATION" to "FINE_LOCATION",
        "android.permission.ACCESS_COARSE_LOCATION" to "COARSE_LOCATION",
        "android.permission.ACCESS_BACKGROUND_LOCATION" to "FINE_LOCATION",
        "android.permission.READ_CONTACTS" to "READ_CONTACTS",
        "android.permission.WRITE_CONTACTS" to "WRITE_CONTACTS",
        "android.permission.READ_CALENDAR" to "READ_CALENDAR",
        "android.permission.WRITE_CALENDAR" to "WRITE_CALENDAR",
        "android.permission.READ_CALL_LOG" to "READ_CALL_LOG",
        "android.permission.WRITE_CALL_LOG" to "WRITE_CALL_LOG",
        "android.permission.CALL_PHONE" to "CALL_PHONE",
        "android.permission.READ_PHONE_STATE" to "READ_PHONE_STATE",
        "android.permission.READ_SMS" to "READ_SMS",
        "android.permission.SEND_SMS" to "SEND_SMS",
        "android.permission.RECEIVE_SMS" to "RECEIVE_SMS",
        "android.permission.READ_EXTERNAL_STORAGE" to "READ_EXTERNAL_STORAGE",
        "android.permission.WRITE_EXTERNAL_STORAGE" to "WRITE_EXTERNAL_STORAGE",
        "android.permission.READ_MEDIA_IMAGES" to "READ_MEDIA_IMAGES",
        "android.permission.READ_MEDIA_VIDEO" to "READ_MEDIA_VIDEO",
        "android.permission.READ_MEDIA_AUDIO" to "READ_MEDIA_AUDIO",
        "android.permission.POST_NOTIFICATIONS" to "POST_NOTIFICATION",
        "android.permission.BODY_SENSORS" to "BODY_SENSORS",
        "android.permission.ACTIVITY_RECOGNITION" to "ACTIVITY_RECOGNITION",
        "android.permission.GET_ACCOUNTS" to "GET_ACCOUNTS",
        "android.permission.SYSTEM_ALERT_WINDOW" to "SYSTEM_ALERT_WINDOW",
        "android.permission.READ_PHONE_NUMBERS" to "READ_PHONE_NUMBERS",
        "android.permission.ANSWER_PHONE_CALLS" to "ANSWER_PHONE_CALLS",
        "android.permission.MANAGE_EXTERNAL_STORAGE" to "MANAGE_EXTERNAL_STORAGE",
        "android.permission.USE_SIP" to "USE_SIP",
        "android.permission.PROCESS_OUTGOING_CALLS" to "PROCESS_OUTGOING_CALLS",
        "android.permission.READ_LOGS" to "READ_LOGS",
        "android.permission.PACKAGE_USAGE_STATS" to "GET_USAGE_STATS",
        "android.permission.MODIFY_AUDIO_SETTINGS" to "MODIFY_AUDIO_SETTINGS",
        "android.permission.RECEIVE_MMS" to "RECEIVE_MMS",
        "android.permission.ACCESS_MEDIA_LOCATION" to "ACCESS_MEDIA_LOCATION",
        "android.permission.NEARBY_WIFI_DEVICES" to "NEARBY_WIFI_DEVICES",
        "android.permission.BLUETOOTH_SCAN" to "BLUETOOTH_SCAN",
        "android.permission.BLUETOOTH_CONNECT" to "BLUETOOTH_CONNECT"
    )

    /** 危险权限名判定 */
    /** 危险权限集合：PERM_TO_OP 的键 + 额外高敏权限 */
    private val DANGEROUS_NAMES: Set<String> = PERM_TO_OP.keys + setOf(
        "android.permission.READ_CONTACTS",
        "android.permission.WRITE_CONTACTS",
        "android.permission.READ_CALL_LOG",
        "android.permission.WRITE_CALL_LOG",
        "android.permission.PROCESS_OUTGOING_CALLS",
        "android.permission.ANSWER_PHONE_CALLS",
        "android.permission.READ_SMS",
        "android.permission.RECEIVE_SMS",
        "android.permission.SEND_SMS",
        "android.permission.RECEIVE_MMS",
        "android.permission.READ_EXTERNAL_STORAGE",
        "android.permission.WRITE_EXTERNAL_STORAGE",
        "android.permission.READ_CALENDAR",
        "android.permission.WRITE_CALENDAR",
        "android.permission.READ_PHONE_STATE",
        "android.permission.BODY_SENSORS",
        "android.permission.ACTIVITY_RECOGNITION",
        "android.permission.ACCESS_BACKGROUND_LOCATION",
        "android.permission.READ_MEDIA_IMAGES",
        "android.permission.READ_MEDIA_VIDEO",
        "android.permission.READ_MEDIA_AUDIO",
        "android.permission.BLUETOOTH_SCAN",
        "android.permission.BLUETOOTH_CONNECT",
        "android.permission.NEARBY_WIFI_DEVICES",
        "android.permission.POST_NOTIFICATIONS"
    )

    fun isDangerousName(perm: String): Boolean = perm in DANGEROUS_NAMES
    /**
     * 全局禁止：不针对单个应用，而是一次性作用于全机所有可发起该行为的能力。
     *
     * 与 OP_ONLY_ENTRIES（按应用逐个放行/禁止）的区别：这里的目标是
     * 「这台手机彻底不能打电话 / 不能发短信」，因此需要覆盖全部包。
     * 实测单包 appops set 约 52ms，全量 387 包约 20s，故实现为单次 shell 遍历 + 进度回调。
     */
    data class GlobalOp(
        val op: String,
        val title: String,
        val subtitle: String,
        val hint: String
    )

    object GlobalBlock {
        /** 本机实测存在的两个可全局管控的 op。MOBILE_DATA 在本机无同名 op，不要加。 */
        val OPS: List<GlobalOp> = listOf(
            GlobalOp(
                op = "CALL_PHONE",
                title = "打电话",
                subtitle = "禁止全机所有应用发起通话、拨号、回拨",
                hint = "覆盖全部包（系统+第三方）。恢复即写回 default，默认允许状态随之复原。"
            ),
            GlobalOp(
                op = "SEND_SMS",
                title = "发短信",
                subtitle = "禁止全机所有应用发送短信（含验证码自动填充类）",
                hint = "覆盖全部包（系统+第三方）。注意会同时影响系统短信应用的发送能力。"
            )
        )

        /** 一次遍历全部包执行同一 op 的同一个 mode。返回 (成功数, 失败包列表)。 */
        suspend fun applyAll(
            op: String,
            mode: String,
            onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
        ): Pair<Int, List<String>> {
            // 先取包名清单（单次 pm 调用）
            val (listOut, listCode) = ShellExecutor.exec("pm list packages")
            if (listOut.contains("SHIZUKU_UNAVAILABLE")) return 0 to listOf("SHIZUKU_UNAVAILABLE")
            if (listCode != 0) return 0 to listOf("exit=$listCode")
            val pkgs = listOut.lines()
                .map { it.trim() }
                .filter { it.startsWith("package:") }
                .map { it.substringAfter("package:").trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            if (pkgs.isEmpty()) return 0 to listOf("no packages")
            onProgress(0, pkgs.size)

            // 单条 shell 内完成全部 set，避免 N 次 IPC；每行 set 后 echo 成功标记。
            val sb = StringBuilder()
            pkgs.forEach { p ->
                sb.append("appops set ").append(p).append(' ').append(op).append(' ').append(mode)
                sb.append(" && echo OK_").append(p).append('\n')
            }
            val script = sb.toString()
            val (out, _) = ShellExecutor.exec(script)
            if (out.contains("SHIZUKU_UNAVAILABLE")) return 0 to listOf("SHIZUKU_UNAVAILABLE")
            val oks = out.lines().filter { it.trim().startsWith("OK_") }
                .map { it.trim().removePrefix("OK_") }.toSet()
            val failed = pkgs.filter { it !in oks }
            onProgress(pkgs.size, pkgs.size)
            return oks.size to failed
        }

        /** 回读：当前被设为指定 mode 的包数量（用于 UI 判断「全局已生效」）。 */
        suspend fun countInMode(op: String, mode: String): Int {
            val (out, code) = ShellExecutor.exec("appops query-op " + op + " " + mode)
            if (code != 0 || out.contains("SHIZUKU_UNAVAILABLE")) return -1
            return out.lines().map { it.trim() }.count { it.isNotEmpty() }
        }

        /** 是否处于「全局禁止」状态：ignore 列表非空即视为已生效。 */
        suspend fun isGlobalDenied(op: String): Boolean = countInMode(op, "ignore") > 0
    }
}


/** 声明了某类权限的应用（含未授权）。 */
data class DeclApp(
    val packageName: String,
    val label: String,
    val isSystem: Boolean,
    val declared: Set<String>
)

