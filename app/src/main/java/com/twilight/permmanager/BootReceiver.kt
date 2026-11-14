package com.twilight.permmanager

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 开机 / 应用更新后重排分时段闹钟。
 *
 * 为什么必须要有：AlarmManager 的闹钟在重启后会被系统全部清空，
 * 如果不在这里重排，用户的规则会表现为「重开机后彻底失效」。
 * MY_PACKAGE_REPLACED 也一并监听，覆盖升级安装的场景。
 *
 * 这里只重排、不立即下发：开机瞬间 Shizuku 往往还没起来，
 * 强行下发会全军覆没并写一堆假的失败日志。实际的状态追平交给
 * 用户下次打开 App 时的 [AutoScheduler.reconcileAll]。
 *
 * 极客脚本不一样：PERSIST_BOOT 的语义就是「重启后依然生效」，
 * 所以必须在这里把常驻服务拉起来。等待通道就绪由 [ScriptService]
 * 内部的 awaitShizuku 负责，不在广播接收器里阻塞（广播只有 10 秒时限）。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                val pending = goAsync()
                val app = ctx.applicationContext
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                scope.launch {
                    runCatching { AutoScheduler.rescheduleAll(app) }
                    // 有常驻 / 定时脚本才起服务，避免白占一个前台通知位。
                    runCatching { ScriptService.syncState(app) }
                    runCatching { pending.finish() }
                }
            }
        }
    }
}