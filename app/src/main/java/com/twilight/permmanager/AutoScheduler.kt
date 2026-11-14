package com.twilight.permmanager

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.Calendar

/**
 * 分时段授权的调度器。
 *
 * 为什么不用 WorkManager：项目没引依赖，且分时段要求「到点准时」（±1 分钟），
 * WorkManager 最小间隔 15 分钟且会被批次对齐，不适合 23:59 这种边界。
 * 这里用 AlarmManager.setExactAndAllowWhileIdle + 一个静态广播接收器，零新依赖。
 *
 * 已知限制（不隐藏，如实说明）：
 *  - setExactAndAllowWhileIdle 在免打扰/深度省电下仍可能被延后数分钟，且无法唤醒已冻结的进程；
 *    因此 [reconcileAll] 在每次 App 启动/回到前台时补跑一次，把「错过的时间点」追平。
 *  - 补跑必须是幂等的：同一规则同一状态下重复下发不会产生错误结果（appops set 本就是赋值语义），
 *    但会写日志刷屏，所以用 [lastState] 记录每条规则上次处于 entered/left，状态未变就静默跳过。
 */
object AutoScheduler {

    const val ACTION = "com.twilight.permmanager.AUTO_TICK"
    private const val PREF = "auto_sched"
    private const val KEY_PREFIX = "state_"      // 每条规则上次的状态
    private const val REQ_BASE = 1200             // PendingIntent requestCode 基数
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun sp(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    // ---------------- 闹钟排程 ----------------

    /** 重新排所有规则的闹钟；规则被增删改后必须调用。 */
    fun rescheduleAll(ctx: Context) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val rules = AutoRuleStore.loadRules(ctx)
        // 先撤掉所有可能的旧闹钟（多撤几个，防止残留）
        for (i in 0 until 32) {
            am.cancel(pendingFor(ctx, i))
        }
        rules.forEachIndexed { idx, rule ->
            if (!rule.enabled) return@forEachIndexed
            // 两个时间点：进入时刻、离开时刻。离开时刻要 +1 分钟，避免边界重复触发。
            setAt(ctx, am, idx * 2, rule.startMin, rule.name)
            setAt(ctx, am, idx * 2 + 1, rule.endMin, rule.name)
        }
    }

    private fun setAt(ctx: Context, am: AlarmManager, code: Int, minute: Int, label: String) {
        val when0 = nextTrigger(minute)
        val pi = pendingFor(ctx, code)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when0, pi)
            } else {
                am.setExact(AlarmManager.RTC_WAKEUP, when0, pi)
            }
        }.onFailure {
            // 没拿到精确闹钟权限时降级为非精确，仍然会触发，只是可能晚几分钟
            runCatching { am.set(AlarmManager.RTC_WAKEUP, when0, pi) }
        }
    }

    private fun pendingFor(ctx: Context, code: Int): PendingIntent {
        val i = Intent(ctx, AutoTickReceiver::class.java).setAction(ACTION)
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags = flags or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(ctx, REQ_BASE + code, i, flags)
    }

    /** 下一次到达 minute（当天分钟数）的绝对毫秒；已过则算明天。 */
    private fun nextTrigger(minute: Int): Long {
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, minute / 60)
            set(Calendar.MINUTE, minute % 60)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (cal.timeInMillis <= System.currentTimeMillis()) cal.add(Calendar.DAY_OF_YEAR, 1)
        return cal.timeInMillis
    }

    // ---------------- 对账（核心） ----------------

    /**
     * 按「当前时刻是否落在时段内」把每条规则推到正确的状态。
     *
     * enter 判定：covers(now) == true  → 下发 allow/ignore，并记 state=1
     * leave 判定：covers(now) == false → 下发 default（若 restoreOnEnd），记 state=0
     *
     * @param force true 时忽略状态缓存强制下发（用户手动点「立即执行」用）
     */
    suspend fun reconcileAll(ctx: Context, force: Boolean = false): List<Pair<String, String>> {
        val rules = AutoRuleStore.loadRules(ctx)
        if (rules.isEmpty()) {
            // 没有规则也要重排一次：用户可能是刚删光了规则，
            // 此时必须把残留闹钟撤掉，否则到点还会收到一次空跑的 AUTO_TICK。
            rescheduleAll(ctx)
            return emptyList()
        }
        val now = AutoRunner.nowMinute()
        val p = sp(ctx)
        val report = mutableListOf<Pair<String, String>>()

        for (rule in rules) {
            val shouldEnter = AutoRunner.isActive(rule, now)
            val last = p.getInt(KEY_PREFIX + rule.id, -1)   // -1 = 从没跑过
            val want = if (shouldEnter) 1 else 0
            if (!force && last == want) continue          // 状态没变，静默跳过，避免日志刷屏

            val res = if (shouldEnter) {
                AutoRunner.enterRule(ctx, rule)
            } else {
                // 只有「之前确实进入过」才需要恢复，否则会把用户手动设的模式改掉
                if (last == 1) AutoRunner.leaveRule(ctx, rule)
                else AutoRunner.Result(0, 0, 0, 0, emptyList())
            }
            p.edit().putInt(KEY_PREFIX + rule.id, want).apply()
            if (res.total > 0) {
                report += (rule.name to res.summary())
            }
        }

        rescheduleAll(ctx)
        return report
    }

    /**
     * 给 UI 用的异步入口：不阻塞主线程，完成后回调。
     *
     * 回调必须无条件触发，哪怕结果为空。
     * 早先的写法是 `if (r.isNotEmpty()) onDone(r)`，看起来更省，但调用方
     * （TimeRuleScreen 的「立即执行」）是靠 onDone 里置 busy=false 复位的——
     * 一旦当前时段没有规则，回调不触发，按钮就永久停在「执行中…」并保持 disabled，
     * 用户只能杀进程。空结果恰恰是最需要给出提示的场景，不能吞掉。
     */
    fun reconcileAsync(
        ctx: Context,
        force: Boolean = false,
        onDone: (List<Pair<String, String>>) -> Unit = {}
    ) {
        val app = ctx.applicationContext
        scope.launch {
            // 用 Result 承载，而不是 getOrDefault(emptyList())：
            // 后者会把「执行失败」和「没有规则要执行」压成同一个空列表，
            // UI 就会把一次失败报成「当前时段无规则」，属于误报。
            val r = runCatching { reconcileAll(app, force) }
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                r.onSuccess { onDone(it) }
                    .onFailure { e ->
                        toastSafe(app, "执行失败：${e.message ?: e::class.java.simpleName}")
                        onDone(emptyList())
                    }
            }
        }
    }

    /** 协程里没有 Activity 上下文，直接走主线程 Toast。 */
    private fun toastSafe(ctx: Context, msg: String) {
        runCatching {
            android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    /** 删除规则时清掉它的状态记录与闹钟。 */
    fun forget(ctx: Context, ruleId: String) {
        sp(ctx).edit().remove(KEY_PREFIX + ruleId).apply()
        rescheduleAll(ctx)
    }

    /** 当前生效中的规则名，给界面显示用。 */
    fun activeRuleNames(ctx: Context): List<String> {
        val now = AutoRunner.nowMinute()
        return AutoRuleStore.loadRules(ctx)
            .filter { AutoRunner.isActive(it, now) }
            .map { it.name }
    }
}

/**
 * 闹钟到点接收器。
 * 静态注册，且在 onReceive 里用 goAsync 保证协程能跑完（appops 调用是慢 IO）。
 */
class AutoTickReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent?) {
        if (intent?.action != AutoScheduler.ACTION) return
        val pending = goAsync()
        val app = ctx.applicationContext
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch {
            runCatching { AutoScheduler.reconcileAll(app) }
            runCatching { pending.finish() }
        }
    }
}
