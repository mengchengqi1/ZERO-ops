package com.twilight.permmanager

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 内嵌 Shizuku 通道的本地端支持。
 *
 * 背景：assets/shizuku_server.dex 是基于 rikka.shizuku.server 源码改造的定制 server，
 * 入口类 rikka.shizuku.server.ShizukuService，必须由 shell(uid=2000) 通过 app_process 拉起。
 * App 自身是普通 uid(10592)，无法 fork 出 shell 子进程，因此首次激活必须借助 adb 执行一次命令。
 *
 * 本类只做三件事：
 *  1. 把 assets 里的 dex 解压到私有目录，供激活命令引用；
 *  2. 探测当前通道状态（是否可用 / 用的是哪个 server / 实际 uid）；
 *  3. 生成一条可一键复制的 adb 激活命令。
 */
object ShizukuLauncher {

    private const val DEX_ASSET = "shizuku_server.dex"
    private const val DEX_NAME = "egg_server.dex"
    private const val SERVER_NAME = "egg_self"
    private const val ENTRY_CLASS = "rikka.shizuku.server.ShizukuService"

    /** 解压后的 dex 路径（私有目录，无需外部存储权限）。 */
    fun dexFile(ctx: Context): File = File(File(ctx.filesDir, "shizuku"), DEX_NAME)

    /**
     * 确保 dex 已解压且内容完整。返回解压后的文件；失败返回 null。
     * 用文件长度做粗略校验，避免重复解压 4.9MB。
     */
    fun ensureDex(ctx: Context): File? {
        val target = dexFile(ctx)
        return runCatching {
            val expected = ctx.assets.open(DEX_ASSET).use { it.available() }
            if (target.exists() && target.length() > 0L &&
                (expected <= 0 || target.length() == expected.toLong())
            ) {
                return@runCatching target
            }
            target.parentFile?.mkdirs()
            ctx.assets.open(DEX_ASSET).use { input ->
                target.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
            }
            target
        }.getOrNull()
    }

    /** 通道是否已就绪（shizuku pingBinder 通）。 */
    fun isReady(): Boolean = runCatching { ShellExecutor.isAvailable() }.getOrDefault(false)

    /** 当前自研 server 进程列表，格式 pid|name|uid。 */
    suspend fun runningServers(): List<String> {
        // 用 pidof 按进程名精确匹配：grep/pkill 的 -f 会把本命令自身也匹配上
        val (out, code) = runCatching {
            ShellExecutor.exec("pidof $SERVER_NAME 2>/dev/null")
        }.getOrDefault("" to -1)
        if (code != 0 || out.isBlank()) return emptyList()
        return out.split(Regex("\\s+")).map { it.trim() }.filter { it.isNotEmpty() }
    }

    /**
     * 生成激活命令。用户需在电脑上执行：adb shell "<命令>"
     *
     * 说明：
     *  - dex 必须落在 shell 可读的位置。App 私有目录(/data/data/...)shell 读不到，
     *    所以这里让命令自己先 cp 一份到 /data/local/tmp/。
     *  - 用 nohup + & 脱离 adb 会话，adb 断开后 server 存活。
     *  - --nice-name 固定，便于状态探测与去重。
     */
    fun buildActivateCommand(ctx: Context): String {
        val pkg = ctx.packageName
        val dir = "/data/local/tmp/egg_self"
        val out = "$dir/server.out"

        return buildString {
            append("PKG=").append(pkg).append("; ")
            append("D=$dir; ")
            append("mkdir -p \$D; ")
            // 从已安装 APK 中直接解压 assets 里的 dex，避免依赖 App 私有目录
            append("APK=\$(pm path \$PKG | head -1 | sed 's/package://'); ")
            append("unzip -o -q \"\$APK\" assets/" + DEX_ASSET + " -d \$D; ")
            append("mv -f \$D/assets/" + DEX_ASSET + " \$D/server.dex; ")
            append("rmdir \$D/assets 2>/dev/null; ")
            // 去重：用 pidof 精确匹配进程名，避免 pkill -f 把当前 shell 自己也匹配掉
            // （pkill -f 会扫描完整命令行，而这条命令行本身就含 'nice-name=egg_self'，
            //   导致 shell 自杀、adb 侧收到 exit 143 而误判失败）
            append("for p in \$(pidof $SERVER_NAME); do [ \"\$p\" != \"\$\$\" ] && kill \$p 2>/dev/null; done; ")
            append("cd \$D && nohup app_process ")
            append("-Djava.class.path=\$D/server.dex ")
            append("/system/bin --nice-name=$SERVER_NAME $ENTRY_CLASS ")
            append("> $out 2>&1 < /dev/null & ")
            append("sleep 2; pidof $SERVER_NAME >/dev/null && echo LAUNCH_OK || echo LAUNCH_FAILED")
        }
    }

    /**
     * 通过内置 adb 客户端在本机直连 5555 完成激活。
     *
     * 关键点：
     *  - adbd 以 shell 身份在 5555 监听（`service.adb.tcp.port=5555`），
     *    App 只要有 INTERNET 权限就能用 TCP 连本机回环/局域网地址；
     *  - 首次连接 adbd 会要求 RSA 公钥认证，手机屏幕弹出「允许调试吗」，
     *    用户点一次允许后密钥被记住，以后静默通过；
     *  - 认证成功后就在 shell 通道里执行与电脑 adb 完全相同的激活命令。
     *
     * 这是「无线调试」的真正落点：不需要电脑、不需要 USB、不需要配对码。
     * 限制：`service.adb.tcp.port` 是运行时属性，重启手机后需要重新开启
     * （开发者选项里打开「无线调试」，或用 USB 执行一次 `adb tcpip 5555`）。
     */
    suspend fun activateOverWifi(
        ctx: Context,
        host: String = "127.0.0.1",
        port: Int = 5555,
        onNeedAuth: (() -> Unit)? = null
    ): String {
        // 先探端口，把「端口没开」和「认证失败」区分开，便于用户定位问题
        val probeMs = withContext(Dispatchers.IO) { AdbClient.probe(host, port) }
        if (probeMs < 0) {
            return "端口 $host:$port 不可达。\n" +
                "请先在 开发者选项 → 无线调试 中打开（或 USB 执行 adb tcpip 5555）。"
        }

        // 命令里不能用 $$：那是执行它的 shell 的 pid，换成按进程名去重已处理
        val cmd = buildActivateCommand(ctx)
        val r = withContext(Dispatchers.IO) {
            AdbClient.shell(host, port, cmd, ctx, onNeedAuth)
        }
        return if (r.ok) {
            val body = r.output.trim()
            if (body.contains("LAUNCH_OK")) "无线激活成功。\n$body"
            else "adbd 已连接，但激活脚本未报告成功：\n$body"
        } else {
            "无线激活失败：${r.output}"
        }
    }

    /** 供 UI 显示的一行状态摘要。 */
    suspend fun statusText(): String = when {
        isReady() && runningServers().isNotEmpty() -> "已连接"
        isReady() -> "已连接（外部进程）"
        else -> "未激活"
    }
}
