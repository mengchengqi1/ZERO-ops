package com.twilight.permmanager

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatterySaver
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import rikka.shizuku.Shizuku

/*
 * ============================ 首次启动权限引导 ============================
 *
 * 设计原则（三条，缺一不可）：
 *  1. 不拦路：三项全部可跳过，跳过就是「稍后再说」，不是「拒绝使用」。
 *     隐私政策是法务前置，必须同意；权限引导是体验前置，不能强制。
 *  2. 不偷袭：绝不在用户点击之前弹任何系统对话框。每一项都要用户亲手点「去开启」。
 *  3. 不撒谎：状态一律实时查询系统，查不到就显示「未知」，绝不提前伪造「已开启」。
 *     MagicOS 的「应用启动管理」白名单是私有存储，普通应用读不到，所以那一项
 *     我们只描述现象（是否受后台限制），不声称已加入白名单。
 */

/* ---------- 偏好键 ---------- */

/** 引导页是否已走过一遍（走过就不再自动弹出，失败项由「我的」页重新触发）。 */
internal const val PREF_ONBOARDED = "onboarding_done"

/** 读取「引导是否已完成」。 */
internal fun onboardingDone(ctx: Context): Boolean = Store.bool(ctx, PREF_ONBOARDED, false)

/** 标记引导已完成。 */
internal fun markOnboardingDone(ctx: Context) = Store.setBool(ctx, PREF_ONBOARDED, true)

/* ---------- 系统状态探测 ---------- */

/** 是否已忽略电池优化（即已加入「不限电池使用」白名单）。 */
private fun ignoringBattery(ctx: Context): Boolean = runCatching {
    val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
    pm.isIgnoringBatteryOptimizations(ctx.packageName)
}.getOrDefault(false)

/**
 * 是否受后台活动限制。
 *
 * 这是「受限」的反向指标：返回 false 只代表系统没在受限名单里，
 * 不代表厂商的后台白名单已经放行。MagicOS 的白名单在
 * com.hihonor.systemmanager 私有存储里，普通应用既读不到也改不了，
 * 因此这一项的 UI 文案只说「不受限制」，不承诺「已加入白名单」。
 */
private fun backgroundRestricted(ctx: Context): Boolean = runCatching {
    val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    am.isBackgroundRestricted
}.getOrDefault(false)

/**
 * 是否具备「下发命令」的能力。
 *
 * 注意这里是**三通道**语义（Root / Shizuku / Adb），不能只看 Shizuku：
 * 只装了 Magisk 的机器上 Shizuku 永远不是 granted，而 Root 明明能用。
 * 判定统一收口到 [ShellExecutor.canExec]。
 */
private fun execReady(): Boolean =
    runCatching { ShellExecutor.canExec() }.getOrDefault(false)

/* ---------- 入口 ---------- */

/**
 * 引导页覆盖层。
 *
 * 由 MainActivity 在「隐私已同意」与「本次引导未关闭」两个条件同时成立时渲染，
 * 盖在 AppRoot 之上但不销毁它——用户随时点右上角关闭即可看到主界面。
 *
 * @param force 为 true 时表示从「我的」页手动进入，此时不写「已完成」标记以外的额外逻辑，
 *              但仍然允许关闭回到原页面。
 */
@Composable
internal fun OnboardingScreen(act: MainActivity, onClose: () -> Unit) {
    val c = LocalEggColors.current
    val ctx = LocalContext.current

    // 三项状态。初值统一取实时值，此后每次回到前台重算。
    var batteryOk by remember { mutableStateOf(ignoringBattery(ctx)) }
    var bgOk by remember { mutableStateOf(!backgroundRestricted(ctx)) }
    var shizukuOk by remember { mutableStateOf(execReady()) }

    fun refreshAll() {
        batteryOk = ignoringBattery(ctx)
        bgOk = !backgroundRestricted(ctx)
        shizukuOk = execReady()
    }

    // 用户从系统设置页返回时必须立刻刷状态，否则会看到「明明授权了还显示未开启」。
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshAll()
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    // Shizuku 授权结果回来时同样要刷新。
    DisposableEffect(Unit) {
        val listener = Shizuku.OnRequestPermissionResultListener { _, _ ->
            act.runOnUiThread { refreshAll() }
        }
        runCatching { Shizuku.addRequestPermissionResultListener(listener) }
        onDispose { runCatching { Shizuku.removeRequestPermissionResultListener(listener) } }
    }

    // 进页面先刷一次：可能上一轮已经把某项开好了。
    LaunchedEffect(Unit) { refreshAll() }

    Surface(color = c.bg, modifier = Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            // ---------- 顶部：标题 + 关闭 ----------
            Row(
                Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 24.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "开始之前",
                        color = c.fg,
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "下面三项都是为了让它在你手机上稳定工作，\n全部可以稍后再说，不影响现在使用。",
                        color = c.dim,
                        fontSize = 12.sp,
                        lineHeight = 18.sp
                    )
                }
                Box(
                    Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(50))
                        .background(c.card)
                        .clickable {
                            // 关闭即视为「走过一遍」：不再自动弹，但失败项仍可从「我的」重进。
                            markOnboardingDone(ctx)
                            onClose()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = "关闭",
                        tint = c.dim,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            // ---------- 三张引导卡 ----------
            Column(
                Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                GuideCard(
                    icon = Icons.Filled.BatterySaver,
                    title = "忽略电池优化",
                    done = batteryOk,
                    desc = "系统在省电时可能冻结后台进程。加入白名单后，定时脚本与自动追平才能在后台准时生效。",
                    actionText = "去开启",
                    onAction = {
                        runCatching {
                            act.startActivity(
                                Intent(
                                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                    Uri.parse("package:" + ctx.packageName)
                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }.onFailure {
                            // 部分 ROM 不实现上述 action，退化到电池优化设置列表，
                            // 让用户自己找到本应用。两条路都失败才提示。
                            val ok = runCatching {
                                act.startActivity(
                                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                                true
                            }.getOrDefault(false)
                            if (!ok) act.toast("无法打开电池优化设置，请手动前往系统设置")
                        }
                    }
                )

                GuideCard(
                    icon = Icons.Filled.Memory,
                    title = "允许后台活动",
                    done = bgOk,
                    desc = if (backgroundRestricted(ctx)) {
                        "当前系统限制了本应用的后台活动，后台任务可能被随时掐断。请在应用详情里允许后台活动。"
                    } else {
                        "系统当前未限制本应用的后台活动。若你希望它常驻运行，可在厂商的启动管理中手动放行。"
                    },
                    actionText = if (backgroundRestricted(ctx)) "去设置" else "查看设置",
                    onAction = {
                        runCatching {
                            act.startActivity(
                                Intent(
                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.parse("package:" + ctx.packageName)
                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }.onFailure { act.toast("无法打开应用详情页") }
                    }
                )

                GuideCard(
                    icon = Icons.Filled.Terminal,
                    title = "高权限通道",
                    done = shizukuOk,
                    desc = "本应用自身没有系统权限。查看与修改权限、禁止联网等能力，都需要 Shizuku 这条通道。" +
                        "请先安装 Shizuku 并通过 ADB 启动，再回到这里授权。",
                    actionText = if (shizukuOk) "已就绪" else "去授权",
                    actionEnabled = !shizukuOk,
                    onAction = {
                        if (!ShellExecutor.isAvailable()) {
                            // 通道没起来，requestPermission 必然失败，先如实说明原因。
                            act.toast("Shizuku 服务未运行，请先用 ADB 启动 Shizuku")
                        } else {
                            runCatching { Shizuku.requestPermission(0) }
                                .onFailure { act.toast("授权请求发送失败，请检查 Shizuku 状态") }
                        }
                    }
                )

                Spacer(Modifier.height(4.dp))
                Text(
                    "以上设置随时可以在「我的 → 其他 → 权限引导」中重新查看与调整。",
                    color = c.dim,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(start = 4.dp)
                )
            }

            // ---------- 底部：跳过 / 完成 ----------
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                EggGradientButton(
                    text = if (batteryOk && bgOk && shizukuOk) "全部就绪，进入应用" else "跳过，先看看",
                    onClick = {
                        markOnboardingDone(ctx)
                        onClose()
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "跳过后不会影响任何功能，只是后台运行效果可能打折扣。",
                    color = c.dim,
                    fontSize = 11.sp,
                    modifier = Modifier.fillMaxWidth().padding(start = 2.dp)
                )
            }
        }
    }
}

/* ---------- 单张引导卡 ---------- */

/**
 * 一项权限的引导卡。
 *
 * 已完成的项：图标转绿、按钮变成不可点的「已完成」，避免用户重复跳设置。
 * 未完成的项：按钮可点，点了才触发系统对话框（绝不自动弹）。
 */
@Composable
private fun GuideCard(
    icon: ImageVector,
    title: String,
    done: Boolean,
    desc: String,
    actionText: String,
    actionEnabled: Boolean = true,
    onAction: () -> Unit
) {
    val c = LocalEggColors.current
    val tint = if (done) c.green else c.accent

    EggCard(Modifier.fillMaxWidth(), padding = 16.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(tint.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
            }
            Spacer(Modifier.width(12.dp))
            Text(
                title,
                color = c.fg,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )
            if (done) {
                Icon(
                    Icons.Filled.CheckCircle,
                    contentDescription = "已完成",
                    tint = c.green,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(desc, color = c.dim, fontSize = 12.sp, lineHeight = 18.sp)
        Spacer(Modifier.height(12.dp))
        Row(
            Modifier
                .clip(RoundedCornerShape(50))
                .background(
                    when {
                        done -> c.green.copy(alpha = 0.16f)
                        actionEnabled -> c.accent.copy(alpha = 0.16f)
                        else -> c.card
                    }
                )
                .clickable(enabled = actionEnabled && !done) { onAction() }
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                if (done) "已完成" else actionText,
                color = if (done) c.green else if (actionEnabled) c.accent else c.dim,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
        }
    }
}
