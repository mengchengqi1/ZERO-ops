package com.twilight.permmanager

import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.lang.reflect.Method

/**
 * 通过 Shizuku 执行 shell 命令。
 * Shizuku.newProcess 在 13.x 中是 private（@RestrictTo），这里用反射调用。
 */
object ShellExecutor {

    private val newProcessMethod: Method? by lazy {
        runCatching {
            Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            ).apply { isAccessible = true }
        }.getOrNull()
    }

    fun isGranted(): Boolean =
        runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }
            .getOrDefault(false)

    fun isAvailable(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    /**
     * 「现在能不能真的下发一条命令」——各处 UI 门禁应统一改用这个，而不是
     * `isAvailable() && isGranted()`。
     *
     * 原因：前者只描述 Shizuku 的状态。开多通道后，Root 用户 Shizuku 永远不可用，
     * 若门禁仍只看 Shizuku，Overview/Script/Onboarding 会一直显示「不可用」，
     * 把一个完全能正常工作的设备拦在门外。
     *
     * 判据（任一条成立即可）：
     *  - Shizuku binder 存活且已授权；
     *  - Root 探测结果为可用（走 [ChannelRouter.probeRootCached]，同步读缓存，不 fork 进程，
     *    可以在 Composable 里安全调用）。
     */
    fun canExec(): Boolean {
        if (isAvailable() && isGranted()) return true
        return delegateEnabled && appContext != null && ChannelRouter.probeRootCached()
    }

    /**
     * 是否启用「多通道委托」：开启后 [exec] 会先尝试 [ChannelRouter]（Root / Adb），
     * 都不可用时才回落到本文件的 Shizuku 实现。
     *
     * 为什么用开关而不是直接把 27 处调用点改成 ChannelRouter.exec：
     *  1) 调用点散落在 PermRepo / NetGuard / ScriptRunner 等对象里，大多拿不到 Context，
     *     逐个改成 ChannelRouter.exec(ctx, cmd) 需要把 Context 层层透传，改动面大、回归风险高；
     *  2) 本文件是**所有**命令的唯一出口，在这里收口一次即可覆盖全部调用点；
     *  3) 留一个开关便于线上排查——出问题把 enabled 置 false 就退回原 Shizuku 行为。
     */
    @Volatile
    var delegateEnabled: Boolean = false

    /** 委托所需 Context（applicationContext，不会泄漏 Activity）。 */
    @Volatile
    var appContext: android.content.Context? = null

    /**
     * 执行命令，返回 (stdout+stderr, exitCode)。
     *
     * 开启 [delegateEnabled] 时先走多通道：Root 可用就用 Root，其次 Shizuku，最后 Adb。
     * 注意 Root 分支在 [ChannelRouter.exec] 内部已包含 Shizuku 回落，
     * 所以这里只在「Root 与 Shizuku 都不可用」时才需要再补一次 Adb 兜底。
     */
    suspend fun exec(command: String): Pair<String, Int> = withContext(Dispatchers.IO) {
        val ctx = appContext
        if (delegateEnabled && ctx != null) {
            val routed = runCatching { ChannelRouter.exec(ctx, command) }.getOrNull()
            if (routed != null && !routed.first.startsWith("NO_CHANNEL")) return@withContext routed
        }
        execShizuku(command)
    }

    /** 原始 Shizuku 实现（保持不变，供 [exec] 回落与 [ChannelRouter] 直调）。 */
    suspend fun execShizuku(command: String): Pair<String, Int> = withContext(Dispatchers.IO) {
        if (!isAvailable() || !isGranted()) {
            return@withContext "SHIZUKU_UNAVAILABLE" to -1
        }
        runCatching {
            val m = newProcessMethod ?: return@runCatching "ERROR: newProcess 不可用" to -1
            val process = m.invoke(
                null,
                arrayOf("sh", "-c", command),
                null as Array<String>?,
                null as String?
            ) as Process
            val outBuf = StringBuilder()
            val errBuf = StringBuilder()
            val tOut = Thread {
                runCatching {
                    process.inputStream.bufferedReader().use { r ->
                        val c = CharArray(8192)
                        while (true) {
                            val n = r.read(c)
                            if (n <= 0) break
                            synchronized(outBuf) { outBuf.append(c, 0, n) }
                        }
                    }
                }
            }
            val tErr = Thread {
                runCatching {
                    process.errorStream.bufferedReader().use { r ->
                        val c = CharArray(8192)
                        while (true) {
                            val n = r.read(c)
                            if (n <= 0) break
                            synchronized(errBuf) { errBuf.append(c, 0, n) }
                        }
                    }
                }
            }
            tOut.start(); tErr.start()
            // 旧实现用 Thread.sleep(50) 轮询 exitValue()，最长要转 3600 圈，
            // 每次还要额外探一次 isAlive，纯属空转烧 CPU，在低端机上会直接拖慢 UI 线程调度。
            // 改为在独立线程上阻塞 waitFor，用 CompletableFuture 带超时等待：
            // 进程一退出立即返回，不产生任何轮询开销。
            val waiter = java.util.concurrent.CompletableFuture<Int>()
            val waitThread = Thread {
                runCatching { waiter.complete(process.waitFor()) }
                    .onFailure { waiter.complete(-1) }
            }
            waitThread.isDaemon = true
            waitThread.start()
            val exitCode = runCatching { waiter.get(180, java.util.concurrent.TimeUnit.SECONDS) }
                .getOrElse {
                    runCatching { process.destroyForcibly() }
                    waitThread.interrupt()
                    return@runCatching "ERROR: timeout" to -2
                }
            tOut.join(5000); tErr.join(5000)
            val out: String
            val err: String
            synchronized(outBuf) { out = outBuf.toString() }
            synchronized(errBuf) { err = errBuf.toString() }
            (out + (if (err.isBlank()) "" else "\n[stderr]\n$err")) to exitCode
        }.getOrElse { e ->
            val cause = e.cause ?: e
            ("ERROR: ${cause.javaClass.simpleName}: ${cause.message}") to -1
        }
    }

    suspend fun execOrThrow(command: String): String {
        val (out, code) = exec(command)
        if (code != 0) throw IllegalStateException("cmd failed($code): $out")
        return out
    }
}
