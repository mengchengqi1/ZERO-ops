package com.twilight.permmanager

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * 极客脚本的执行引擎。
 *
 * 执行通道直接复用 [ShellExecutor.exec]：它已经能把任意 shell 字符串交给
 * Shizuku 起 `sh -c`、并把 stdout/stderr/退出码带回来，所以不需要像
 * NetGuard 那样另外维护一个 `app_process` 的 Java 入口（原计划的 ExecMain 已废弃）。
 *
 * 本类只负责「跑」和「跑完记账」，不负责定时、不管生命周期，
 * 那些交给 [ScriptService] 与 UI 各自处理，避免职责纠缠。
 */
object ScriptRunner {

    /** 单个脚本的最长执行时间，超过就强制 destroy（与 ShellExecutor 内部一致）。 */
    private const val EXEC_TIMEOUT_GUARD_MS = 180_000L

    /**
     * 等待 Shizuku binder 就绪。
     *
     * 这是 PERSIST_BOOT 模式绕不开的硬问题：开机广播到达时，
     * 自研 server / 外部 Shizuku 的 binder 通常还没注册好，
     * 此刻直接调 exec 会稳定返回 SHIZUKU_UNAVAILABLE。
     * 所以开机链路必须「先等再跑」，而不是「跑失败就算了」。
     *
     * @param timeoutMs 最长等待时长，超时返回 false
     * @param intervalMs 轮询间隔
     */
    suspend fun awaitShizuku(
        timeoutMs: Long = 90_000L,
        intervalMs: Long = 2_000L
    ): Boolean = withContext(Dispatchers.IO) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            // isGranted 也要查：binder 活着但用户撤权时，exec 一样会失败。
            if (ShellExecutor.isAvailable() && ShellExecutor.isGranted()) return@withContext true
            delay(intervalMs)
        }
        false
    }

    /**
     * 执行一条脚本，并把结果写回存储。
     *
     * 无论成功失败都会 recordRun 落盘，这样用户下次打开界面能看到
     * 「上次跑了什么、退出码多少、最后几行输出」，而不是一片空白。
     *
     * @return 执行结果的包装，UI 可直接展示
     */
    suspend fun run(ctx: Context, script: GeekScript): RunResult {
        val app = ctx.applicationContext

        // 跳过禁用项：定时/开机批量触发时不该跑用户已关掉的脚本。
        if (!script.enabled) {
            val r = RunResult(script.id, script.name, false, -3, "脚本已禁用，跳过执行")
            return r
        }

        val body = script.body.trim()
        if (body.isEmpty()) {
            val msg = "脚本内容为空"
            ScriptStore.recordRun(app, script.id, -3, msg)
            return RunResult(script.id, script.name, false, -3, msg)
        }

        // 通道未就绪时不当作「脚本失败」，明确区分开：
        // 前者是环境问题，后者是脚本自身写错了，用户处理方式完全不同。
        // 判定用 canExec()：Root 设备上 Shizuku 恒不 granted，但脚本能跑。
        if (!ShellExecutor.canExec()) {
            val msg = "无可用提权通道（Root / Shizuku / Adb 均不可用），本次未执行"
            ScriptStore.recordRun(app, script.id, -1, msg)
            return RunResult(script.id, script.name, false, -1, msg)
        }

        val (out, code) = ShellExecutor.exec(body)
        val ok = code == 0
        ScriptStore.recordRun(app, script.id, code, out)

        return RunResult(
            id = script.id,
            name = script.name,
            ok = ok,
            exitCode = code,
            output = out,
            // 超时单独标记，方便服务层决定要不要强杀残留进程
            timedOut = code == -2
        )
    }

    /**
     * 回收「改完全局状态但没能自己改回来」的脚本。
     *
     * 场景：用户写了一条 `appops set xxx 2`（禁止联网）的永久脚本，
     * 同时在保存时登记了 restoreAt（到点自动恢复）+ restoreBody（恢复命令）。
     * 如果进程在 restoreAt 之后才被杀、或者被系统冻结错过了时间点，
     * 这个恢复动作就永远不会发生，用户会莫名其妙一直断网。
     *
     * 所以每次服务启动 / App 回前台都要扫一遍过期未回收项并强制执行。
     * 这是「宁可多恢复一次，也不能留下永久副作用」的取舍。
     */
    suspend fun reclaimExpiredRestores(ctx: Context): Int {
        val app = ctx.applicationContext
        val due = ScriptStore.dueRestores(app)
        if (due.isEmpty()) return 0

        var done = 0
        for (s in due) {
            val rb = s.restoreBody?.trim().orEmpty()
            if (rb.isNotEmpty() && ShellExecutor.canExec()) {
                runCatching { ShellExecutor.exec(rb) }
            }
            // 无论恢复命令是否成功都清标记，否则会因为一条写错的恢复命令
            // 而被反复重试，每次都往日志里灌一遍失败。
            ScriptStore.clearRestore(app, s.id)
            done++
        }
        return done
    }
}

/** 一次脚本执行的结果。 */
data class RunResult(
    val id: String,
    val name: String,
    val ok: Boolean,
    val exitCode: Int,
    val output: String,
    val timedOut: Boolean = false
) {
    /** 给 Toast / 通知用的一行摘要。 */
    fun summary(): String {
        val head = if (ok) "「${name}」执行成功" else "「${name}」执行失败"
        return when (exitCode) {
            -1 -> "$head：通道不可用"
            -2 -> "$head：执行超时"
            -3 -> "$head：已禁用或内容为空"
            else -> "$head（退出码 $exitCode）"
        }
    }
}
