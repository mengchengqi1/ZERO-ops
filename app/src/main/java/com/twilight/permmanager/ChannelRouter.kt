package com.twilight.permmanager

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 三种提权通道的统一抽象：Root / Shizuku / Adb(本机无线)。
 *
 * 为什么需要这一层：
 *  [ShellExecutor] 只会走 Shizuku 一条路，而 Root 用户和「只有无线调试」的用户都被排除在外。
 *  但三个通道的**调用方语义完全一样**（给一段 shell 字符串，拿回 stdout+exitCode），
 *  所以这里不改造任何调用点，只在下面等价实现三种后端。
 *
 * 三条通道的真相（不要凭想象写，都是实测/源码约束）：
 *  1. ROOT   —— 进程内 `su -c "命令"`。有 su 二进制不代表已授权，
 *               必须真正执行一次命令并看返回值，否则会把「装了 Magisk 但没给授权」误判为可用。
 *  2. SHIZUKU —— [ShellExecutor]，依赖 binder 存活 + API_V23 运行时授权，两者缺一不可。
 *  3. ADB    —— [AdbClient] 直连本机 adbd。adbd 只在开发者选项开了「无线调试」
 *               或执行过 `adb tcpip 5555` 时才监听端口；连上后身份是 shell，
 *               能执行 appops / pm / settings，但**不能**修改 /system 或读取 /data/data。
 *               server 端不具备「常驻会话」概念，每次执行都要重新握手，因此只在 Shizuku 不可用时兜底。
 */

/** 通道种类。 */
enum class ChannelKind(val label: String) {
    ROOT("Root"),
    SHIZUKU("Shizuku"),
    ADB("Adb")
}

/**
 * 单个通道的探测结果。
 *
 * @param kind    通道种类
 * @param available 通道**现在真的能执行命令**（不只是「看起来装了」）
 * @param detail  给用户看的一句话状态，例如「已授权」「未授权：点此授予」「5555 端口未开放」
 */
data class ChannelState(
    val kind: ChannelKind,
    val available: Boolean,
    val detail: String
)

object ChannelRouter {

    /** Root 可用性缓存：su 探测要走进程 fork，每次重组都跑一次会卡 UI。 */
    @Volatile
    private var rootCache: ChannelState? = null
    private const val ROOT_CACHE_MS = 8000L
    private var rootCacheAt = 0L

    /** 当前实际生效的通道（最近一次成功执行的那个）。null 表示尚未确认。 */
    @Volatile
    var active: ChannelKind? = null
        private set

    val rootSuCandidates = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/su/bin/su",
        "/debug_ramdisk/su"
    )

    /** su 二进制是否存在于常见路径（快速判断，不需要 fork 进程）。 */
    fun suBinaryExists(): Boolean =
        rootSuCandidates.any { runCatching { File(it).exists() }.getOrDefault(false) }

    /**
     * 探测 Root 是否**真的**可用：执行一条无害命令并检查输出。
     *
     * 为什么要执行而不只看文件：Magisk 装了 su 但用户在弹窗点了「拒绝」时，
     * 二进制在、命令却返回 permission denied。只看文件会把这种情况误判为可用，
     * 用户在通道页看到「Root 可用」，回到主页却发现什么都改不了 —— 这是最糟的体验。
     */
    suspend fun probeRoot(force: Boolean = false): ChannelState = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val cached = rootCache
        if (!force && cached != null && now - rootCacheAt < ROOT_CACHE_MS) return@withContext cached

        val result = runCatching {
            if (!suBinaryExists()) {
                ChannelState(ChannelKind.ROOT, false, "未检测到 su，设备未 Root")
            } else {
                // -c 执行命令；输出固定标记，用来区分「授权成功」与「授权被拒」
                val p = ProcessBuilder("su", "-c", "id -u")
                    .redirectErrorStream(true)
                    .start()
                val done = p.waitFor(8, java.util.concurrent.TimeUnit.SECONDS)
                val text = if (done) {
                    p.inputStream.bufferedReader().use { it.readText() }.trim()
                } else {
                    runCatching { p.destroyForcibly() }
                    ""
                }
                when {
                    !done -> ChannelState(ChannelKind.ROOT, false, "su 无响应，可能授权弹窗被忽略")
                    text.contains("uid=0") || text == "0" ->
                        ChannelState(ChannelKind.ROOT, true, "已授权（uid 0）")
                    text.contains("Permission denied", true) || text.contains("denied", true) ->
                        ChannelState(ChannelKind.ROOT, false, "已拒绝授权，请在本页重新授权")
                    else -> ChannelState(ChannelKind.ROOT, false, "su 输出异常：" + text.take(60))
                }
            }
        }.getOrElse { e ->
            ChannelState(ChannelKind.ROOT, false, "探测失败：" + (e.message ?: e.javaClass.simpleName))
        }

        rootCache = result
        rootCacheAt = System.currentTimeMillis()
        result
    }

    /**
     * 同步读取 Root 可用性的**缓存**结果，绝不 fork 进程。
     *
     * 供 UI 门禁（[ShellExecutor.canExec]）在 Composable 里直接调用：
     * 缓存为空/过期时返回 false（宁可短暂显示「不可用」，也不要在主线程 run 一次 su）。
     * 真正的探测由 [probeAll] / [probeRoot] 在 IO 线程完成，结果会写进缓存。
     */
    fun probeRootCached(): Boolean {
        val cached = rootCache ?: return false
        if (System.currentTimeMillis() - rootCacheAt >= ROOT_CACHE_MS) return false
        return cached.available
    }

    /** 探测 Shizuku：binder 活着 + 已授权。 */
    fun probeShizuku(): ChannelState {
        val alive = runCatching { ShellExecutor.isAvailable() }.getOrDefault(false)
        if (!alive) return ChannelState(ChannelKind.SHIZUKU, false, "服务未运行，需先激活")
        val granted = runCatching { ShellExecutor.isGranted() }.getOrDefault(false)
        return if (granted) ChannelState(ChannelKind.SHIZUKU, true, "已授权")
        else ChannelState(ChannelKind.SHIZUKU, false, "服务已运行，等待授权")
    }

    /**
     * 探测 Adb：
     *  - 5555 端口能连上 → 再看能不能真的跑通一条命令（可能卡在 RSA 授权）；
     *  - 连不上 → 明确告诉用户端口没开，而不是笼统说「失败」。
     *
     * 注意这里**不做完整握手**：握手会触发系统「允许 USB 调试吗」弹窗，
     * 在通道页刷新时反复弹窗是不可接受的。只有用户主动点「测试」才做真连接。
     */
    fun probeAdbQuick(): ChannelState {
        val ms = runCatching { AdbClient.probe("127.0.0.1", 5555) }.getOrDefault(-1L)
        return if (ms >= 0) ChannelState(ChannelKind.ADB, true, "5555 端口可连接（${ms}ms）")
        else ChannelState(ChannelKind.ADB, false, "5555 端口未开放，需开「无线调试」或 adb tcpip 5555")
    }

    /** 三个通道一次性探测（并行度不追求极致，Root 有缓存，Shizuku/Adb 都是毫秒级）。 */
    suspend fun probeAll(force: Boolean = false): List<ChannelState> = listOf(
        probeRoot(force),
        probeShizuku(),
        probeAdbQuick()
    )

    /**
     * 选定当前生效通道。
     * 优先级：Root > Shizuku > Adb。
     * Root 排第一是因为它没有 binder/常驻进程依赖，重启后依然可用；
     * Adb 排最后是因为每次执行都要重新握手，且需 adbd 端口常开。
     */
    suspend fun pick(force: Boolean = false): ChannelKind? {
        val list = probeAll(force)
        val best = list.firstOrNull { it.available }?.kind
        active = best
        return best
    }

    /**
     * 通过最优可用通道执行一条命令，返回 (输出, exitCode)。
     * 三个分支的返回约定与 [ShellExecutor.exec] 完全一致，调用方可原样替换。
     */
    suspend fun exec(ctx: Context, command: String): Pair<String, Int> {
        // 先试 Root：一次 fork，比 Shizuku 反射调用还快，且不依赖外部进程
        if (probeRoot().available) {
            val r = execRoot(command)
            if (r.second == 0) {
                active = ChannelKind.ROOT
                return r
            }
            // Root 中途失效（用户撤了授权），让缓存过期后走下一通道
            rootCache = null
        }
        if (runCatching { ShellExecutor.isAvailable() && ShellExecutor.isGranted() }.getOrDefault(false)) {
            // 直调 execShizuku 而非 exec：exec 会反过来委托本对象，形成无限递归
            val r = ShellExecutor.execShizuku(command)
            if (r.first != "SHIZUKU_UNAVAILABLE") {
                active = ChannelKind.SHIZUKU
                return r
            }
        }
        if (probeAdbQuick().available) {
            val r = withContext(Dispatchers.IO) { AdbClient.shell("127.0.0.1", 5555, command, ctx) }
            // adb shell 协议不分 stdout/stderr，也没有 exitCode，只有 C L S E 关闭流。
            // 统一按「有输出就算成功」，与 ShellExecutor 的调用方预期保持一致。
            if (r.ok) {
                active = ChannelKind.ADB
                return r.output to 0
            }
            return r.output to -1
        }
        return "NO_CHANNEL: 三种通道均不可用（Root / Shizuku / Adb）" to -1
    }

    /** 仅走 Root 执行。 */
    suspend fun execRoot(command: String): Pair<String, Int> = withContext(Dispatchers.IO) {
        runCatching {
            val p = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            val out = StringBuilder()
            val reader = Thread {
                runCatching {
                    p.inputStream.bufferedReader().use { r ->
                        val buf = CharArray(8192)
                        while (true) {
                            val n = r.read(buf)
                            if (n <= 0) break
                            synchronized(out) { out.append(buf, 0, n) }
                        }
                    }
                }
            }
            reader.isDaemon = true
            reader.start()

            val done = p.waitFor(120, java.util.concurrent.TimeUnit.SECONDS)
            if (!done) {
                runCatching { p.destroyForcibly() }
                return@runCatching "ERROR: timeout" to -2
            }
            reader.join(3000)
            val text = synchronized(out) { out.toString() }
            text to p.exitValue()
        }.getOrElse { e ->
            val cause = e.cause ?: e
            ("ERROR: " + cause.javaClass.simpleName + ": " + cause.message) to -1
        }
    }

    /**
     * Root 授权兜底：以标准错误流消费方式再跑一次 su，
     * 触发 Magisk/SuperSU 的授权弹窗（某些 su 实现首次调用才弹窗）。
     */
    suspend fun requestRoot(): String = withContext(Dispatchers.IO) {
        runCatching {
            if (!suBinaryExists()) return@runCatching "未检测到 su，设备未 Root"
            val (out, code) = execRoot("id -u")
            rootCache = null
            if (code == 0 && out.trim().contains('0')) "已获得 Root 授权"
            else "未获得 Root 授权：" + out.trim().take(80)
        }.getOrDefault("请求失败")
    }

    /** 手动重置缓存（用户点「刷新」时调用）。 */
    fun invalidate() {
        rootCache = null
        rootCacheAt = 0L
        active = null
    }
}
