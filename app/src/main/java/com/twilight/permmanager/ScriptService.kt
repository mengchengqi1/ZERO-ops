package com.twilight.permmanager

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Calendar

/**
 * 极客脚本的常驻服务。
 *
 * 存在的唯一理由：PERSIST_BOOT（永久生效）与 SCHEDULED（定时生效）都需要
 * 「应用不在前台时也要能跑」，而进程一旦被回收，协程、计时器全部失效，
 * 只能靠前台服务把自己钉住。
 *
 * 诚实的边界说明（不夸大）：
 *  - 前台服务能显著降低被杀概率，但不是免死金牌。国产 ROM 的省电策略
 *    仍可能在极端情况下强杀，本服务只做到「系统规则允许的上限」。
 *  - 被杀后依赖 START_STICKY 由系统择机重建；重建时 Shizuku 未必就绪，
 *    所以进入服务的第一件事是 awaitShizuku，而不是立刻跑脚本。
 *  - 通知是不可滑除的低优先级常驻通知，这是前台服务的硬性要求，
 *    不是我们想多要一个通知位。没有脚本在跑时会立即 stopSelf。
 */
class ScriptService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())

    /** 定时档的轮询心跳。60 秒一次，按「到期才跑」判断，避免精确闹钟权限依赖。 */
    private val tick = object : Runnable {
        override fun run() {
            scope.launch { runDueScheduled() }
            main.postDelayed(this, TICK_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()

        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            else -> boot()
        }

        // START_STICKY：被系统杀掉后允许系统重建。重建时 intent 为 null，
        // 上面的 else 分支会重新走一遍 boot()，靠存储里的脚本配置自我恢复。
        return START_STICKY
    }

    private fun boot() {
        val app = applicationContext
        scope.launch {
            // 开机/重建时 binder 通常还没好，先等（最多 90s），等到再继续。
            ScriptRunner.awaitShizuku()

            // 自愈优先于执行：先把上次没来得及恢复的全局状态放掉，
            // 否则可能出现「刚开机就一直断网」这种用户完全无法理解的现象。
            runCatching { ScriptRunner.reclaimExpiredRestores(app) }

            // 永久生效脚本：通道就绪后统一跑一遍（用户意图是「一直保持」，
            // 重启后重新下发是符合语义的，不是重复执行）。
            val boots = ScriptStore.bootScripts(app)
            for (s in boots) {
                val r = ScriptRunner.run(app, s)
                if (!r.ok) notifyFail(r)
            }

            // 没有常驻需求就立刻退出，不留一个空跑的前台服务占资源。
            if (boots.isEmpty() && ScriptStore.load(app).none { it.enabled && it.mode == ScriptMode.SCHEDULED }) {
                stopSelf()
                return@launch
            }

            main.removeCallbacks(tick)
            main.post(tick)
        }
    }

    /** 遍历定时脚本，按 intervalMinutes / dailyAt 判断本次是否到期。 */
    private suspend fun runDueScheduled() {
        val app = applicationContext
        // 三通道门禁：Root / Shizuku / Adb 任一可用即可跑脚本。
        if (!ShellExecutor.canExec()) return

        val now = System.currentTimeMillis()
        for (s in ScriptStore.load(app)) {
            if (!s.enabled || s.mode != ScriptMode.SCHEDULED) continue
            if (!isDue(s, now)) continue
            val r = ScriptRunner.run(app, s)
            if (!r.ok) notifyFail(r)
        }
        // 定时执行后也顺手清一次过期恢复项，保持状态干净。
        runCatching { ScriptRunner.reclaimExpiredRestores(app) }
    }

    /**
     * 是否到期。两条判定，任一命中即执行：
     *  1. 间隔档：距上次执行（无记录则按 0 算）已超过 intervalMinutes；
     *  2. 每日档：当前小时分钟 == dailyAt，且今天还没在这个分钟点跑过。
     *
     * 用 lastRunAt 而不是内存计数器，保证进程重启后不会因为「刚起来」就狂跑。
     */
    private fun isDue(s: GeekScript, now: Long): Boolean {
        val last = s.lastRunAt

        if (s.intervalMinutes > 0) {
            val gap = s.intervalMinutes * 60_000L
            if (last <= 0L || now - last >= gap) return true
        }

        val daily = s.dailyAt
        if (!daily.isNullOrBlank()) {
            val parts = daily.split(":")
            val h = parts.getOrNull(0)?.toIntOrNull()
            val m = parts.getOrNull(1)?.toIntOrNull()
            if (h != null && m != null) {
                val cal = Calendar.getInstance()
                if (cal.get(Calendar.HOUR_OF_DAY) == h && cal.get(Calendar.MINUTE) == m) {
                    // 同一分钟内只跑一次：lastRunAt 落在当前分钟内就跳过。
                    if (now - last >= 60_000L) return true
                }
            }
        }
        return false
    }

    // ---------------- 通知 ----------------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CH_RUN) != null) return

        // IMPORTANCE_LOW：常驻通知不该响铃/弹横幅，用户知道它在就行。
        val ch = NotificationChannel(CH_RUN, "极客脚本", NotificationManager.IMPORTANCE_LOW).apply {
            description = "永久生效与定时脚本的后台运行状态"
            setShowBadge(false)
            enableVibration(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun startForegroundCompat() {
        val n = buildNotification(
            title = "极客脚本运行中",
            text = "正在维持常驻脚本与定时任务"
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Android 14 起必须显式声明类型，Manifest 里已写 specialUse。
            startForeground(NOTIFY_ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFY_ID, n)
        }
    }

    private fun buildNotification(title: String, text: String): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)

        // 点通知回到应用主界面，比让它只做展示更有用。
        val open = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val pi = PendingIntent.getActivity(this, 0, open, flags)

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CH_RUN)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    /** 失败时的提示。只在有权限时发，没权限就静默（不因通知失败影响脚本执行）。 */
    private fun notifyFail(r: RunResult) {
        runCatching {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
            ) return

            val n = buildNotification("脚本执行失败", r.summary())
                .let { b ->
                    // 失败通知要能划走，避免堆积。
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        @Suppress("DEPRECATION")
                        Notification.Builder(this, CH_RUN)
                            .setContentTitle("脚本执行失败")
                            .setContentText(r.summary())
                            .setSmallIcon(android.R.drawable.stat_notify_error)
                            .setAutoCancel(true)
                            .build()
                    } else b
                }
            nm.notify(NOTIFY_ID_FAIL_BASE + (r.id.hashCode() and 0xFFFF), n)
        }
    }

    override fun onDestroy() {
        main.removeCallbacks(tick)
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CH_RUN = "geek_script_run"
        private const val NOTIFY_ID = 0x7E01
        private const val NOTIFY_ID_FAIL_BASE = 0x7F00
        private const val TICK_MS = 60_000L

        const val ACTION_STOP = "com.twilight.permmanager.SCRIPT_STOP"

        /** 启动服务。调用方负责先判断有没有需要常驻的脚本。 */
        fun start(ctx: Context) {
            val i = Intent(ctx, ScriptService::class.java)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(i)
                } else {
                    ctx.startService(i)
                }
            }
        }

        fun stop(ctx: Context) {
            runCatching {
                ctx.startService(Intent(ctx, ScriptService::class.java).setAction(ACTION_STOP))
            }
        }

        /** 是否需要常驻：存在启用中的 PERSIST_BOOT 或 SCHEDULED 脚本。 */
        fun needed(ctx: Context): Boolean =
            ScriptStore.load(ctx).any {
                it.enabled && (it.mode == ScriptMode.PERSIST_BOOT || it.mode == ScriptMode.SCHEDULED)
            }

        /** 按需拉起 / 按需关闭，脚本增删改后调一次即可。 */
        fun syncState(ctx: Context) {
            if (needed(ctx)) start(ctx) else stop(ctx)
        }
    }
}