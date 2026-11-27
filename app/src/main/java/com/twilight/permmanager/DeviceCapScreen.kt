package com.twilight.permmanager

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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * 「设备」页：Root 专属的全局硬件开关 + 分区说明。
 *
 * ================== 设计取舍（重要） ==================
 *
 * 1) 无 Root 时不隐藏整页，而是：
 *    顶部一条说明条 + 所有开关禁用（不可点）+ 每项后面写「需 Root」。
 *    理由：直接藏掉会让用户彻底不知道有这个能力；显示但不解释会让人以为 app 坏了。
 *    「看得见、摸不着、并且明确告诉你为什么」是三者里体验最好的。
 *
 * 2) 每个开关旁边必须显示「影响 N 个应用」。
 *    这不是装饰。全局关摄像头是个危险操作，用户点完三天后在微信里扫不了码，
 *    只会骂这个 app。把影响面摊在明面上，是把风险交还给用户。
 *
 * 3) 开关操作是「乐观更新 + 失败回滚」：
 *    点击立刻翻转 UI（否则要等一两秒命令返回，点击像没反应），
 *    命令真失败时再翻回去并弹出原因。这是移动端开关类交互的通行做法。
 */
@Composable
internal fun DeviceCapScreen(act: MainActivity, refreshTick: Int = 0) {
    val c = LocalEggColors.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var rootOk by remember { mutableStateOf(RootOps.canRootCached()) }
    var loading by remember { mutableStateOf(true) }
    // 每个能力的当前状态：true = 已被限制（关闭）
    val denied = remember { mutableStateMapOf<RootOps.HwCap, Boolean>() }
    // 每个能力影响的应用数
    val affected = remember { mutableStateMapOf<RootOps.HwCap, Int>() }
    // 正在操作中的能力，防连点
    val busy = remember { mutableStateMapOf<RootOps.HwCap, Boolean>() }
    var toast by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(refreshTick) {
        loading = true
        // force：用户可能刚在 Magisk 里点了授权
        rootOk = RootOps.canRoot(force = refreshTick > 0)
        // svc 类能力（Wi-Fi / 移动数据 / 蓝牙）走 Shizuku 即可，不用等 Root，故不整体门禁。
        RootOps.HwCap.entries.forEach { cap ->
            if (RootOps.isCapUsable(cap, rootOk)) {
                denied[cap] = RootOps.isHwCapDenied(cap)
            } else {
                denied[cap] = false
            }
            affected[cap] = RootOps.affectedAppCount(ctx, cap)
        }
        loading = false
    }

    // toast 两秒后自动消失
    LaunchedEffect(toast) {
        if (toast != null) {
            kotlinx.coroutines.delay(2200)
            toast = null
        }
    }

    Column(Modifier.fillMaxSize()) {
        SectionTitle("设备级硬件开关")

        // ---- 无 Root 时的说明条 ----
        if (!rootOk) {
            Box(
                Modifier.fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
                    .background(c.orange.copy(alpha = 0.10f), RoundedCornerShape(12.dp))
                    .padding(14.dp)
            ) {
                Column {
                    Text(
                        "当前设备未 Root，仅部分开关可用",
                        color = c.orange,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "标有「需 Root」的开关要直接改系统级 AppOps 与 settings，Shizuku 与无线调试都没这个权限。\n" +
                            "而 Wi-Fi、移动数据、蓝牙走 svc 命令，只要 Shizuku 在线即可生效；标有「需 Shizuku」的开关现在就能用。\n" +
                            "若已 Root，请到「通道」页点一次「重新探测」，并允许 Root 授权弹窗。",
                        color = c.dim,
                        fontSize = 11.sp,
                        lineHeight = 16.sp
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
        }
        if (loading) {
            Loading("正在探测 Root 与设备能力…")
            return@Column
        }

        LazyColumn(Modifier.fillMaxSize()) {
            items(RootOps.HwCap.entries) { cap ->
                val isDenied = denied[cap] == true
                val cnt = affected[cap] ?: 0
                val isBusy = busy[cap] == true
                RowBox {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(cap.label, color = c.fg, fontSize = 14.sp)
                                val usable = RootOps.isCapUsable(cap, rootOk)
                                if (!usable) {
                                    Spacer(Modifier.width(6.dp))
                                    if (cap.channel == RootOps.CapChannel.ROOT) {
                                        Badge("需 Root", c.orange)
                                    } else {
                                        Badge("需 Shizuku", c.orange)
                                    }
                                }
                                if (isDenied) {
                                    Spacer(Modifier.width(6.dp))
                                    Badge("已关闭", c.red)
                                }
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(cap.hint, color = c.dim, fontSize = 11.sp, lineHeight = 15.sp)
                            Spacer(Modifier.height(4.dp))
                            Text(
                                if (cnt > 0) "影响 $cnt 个声明了此权限的应用" else "未统计到受影响应用",
                                color = if (cnt > 0) c.orange.copy(alpha = 0.85f) else c.dim.copy(alpha = 0.7f),
                                fontSize = 10.sp
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        // Switch: checked = 硬件可用（即 !isDenied）
                        Switch(
                            checked = !isDenied,
                            enabled = RootOps.isCapUsable(cap, rootOk) && !isBusy,
                            onCheckedChange = { wantAvailable ->
                                val wantDeny = !wantAvailable
                                // 乐观更新
                                denied[cap] = wantDeny
                                busy[cap] = true
                                scope.launch {
                                    val (ok, msg) = RootOps.setHwCap(cap, wantDeny)
                                    busy[cap] = false
                                    if (!ok) {
                                        // 回滚
                                        denied[cap] = !wantDeny
                                        toast = "$msg"
                                    } else {
                                        // v2.0.6：乐观更新只是让 UI 即时反馈，真实状态要以回读为准，
                                        // 避免「按钮翻过去了但实际没生效」的假成功。
                                        denied[cap] = RootOps.isHwCapDenied(cap)
                                        toast = msg
                                        // 写一条变更历史，保证可追溯
                                        RootOps.recordChange(
                                            ctx,
                                            pkg = "device",
                                            appLabel = "设备",
                                            itemLabel = "${if (wantDeny) "全局关闭" else "全局恢复"}${cap.label}"
                                        )
                                    }
                                }
                            },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = c.accent,
                                uncheckedThumbColor = c.dim
                            )
                        )
                    }
                }
            }

            // ---- 底部风险提示 ----
            item {
                Spacer(Modifier.height(8.dp))
                Box(
                    Modifier.fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                        .background(c.card, RoundedCornerShape(12.dp))
                        .padding(14.dp)
                ) {
                    Column {
                        Text("使用提醒", color = c.dim, fontSize = 11.sp)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "• 这些开关是「全局」的，会同时作用到此类别下所有应用；\n" +
                                "• 关闭后系统设置里的对应入口通常也会变灰，属正常现象；\n" +
                                "• 建议只在需要时临时关闭，用完恢复，避免自己几天后忘了原因；\n" +
                                "• 每次开关都会写入「权限变更历史」，可随时回查是谁、何时关的。",
                            color = c.dim,
                            fontSize = 11.sp,
                            lineHeight = 17.sp
                        )
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    // 操作结果轻提示
    toast?.let { msg ->
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            Box(
                Modifier.padding(bottom = 90.dp)
                    .clip(RoundedCornerShape(50))
                    .background(c.card.copy(alpha = 0.96f))
                    .padding(horizontal = 18.dp, vertical = 10.dp)
            ) {
                Text(msg, color = c.fg, fontSize = 12.sp)
            }
        }
    }
}

/**
 * 应用冻结区块：给「应用详情弹窗」调用的一个可复用小组件。
 *
 * 为什么单独抽出来而不是塞进 DeviceCapScreen：
 * 冻结是「针对某个应用」的操作，用户的决策场景永远是「我正在看这个应用，我要按住它」，
 * 所以入口必须长在应用详情里，而不是要求用户先去设备页再从 105 个应用里找一遍。
 */
@Composable
internal fun FreezeAppRow(
    pkg: String,
    appLabel: String,
    execOk: Boolean
) {
    val c = LocalEggColors.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var suspended by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var hint by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(pkg) {
        if (execOk) suspended = RootOps.isSuspended(pkg)
    }

    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("冻结此应用", color = c.fg, fontSize = 13.sp)
                    if (!execOk) {
                        Spacer(Modifier.width(6.dp))
                        Badge("需通道", c.orange)
                    }
                    if (suspended) {
                        Spacer(Modifier.width(6.dp))
                        Badge("已冻结", Color(0xFF7C8CF8))
                    }
                }
                Spacer(Modifier.height(3.dp))
                Text(
                    if (execOk) "暂停后图标保留、数据保留，但打不开、不后台、不弹通知"
                    else "未连接可用通道（Shizuku / Adb / Root 任一即可）",
                    color = c.dim,
                    fontSize = 10.sp,
                    lineHeight = 14.sp
                )
            }
            Spacer(Modifier.width(10.dp))
            Box(
                Modifier
                    .clip(RoundedCornerShape(50))
                    .background(
                        when {
                            !execOk -> c.card
                            suspended -> c.accent.copy(alpha = 0.18f)
                            else -> c.card
                        }
                    )
                    .clickable(enabled = execOk && !busy) {
                        busy = true
                        scope.launch {
                            val want = !suspended
                            val (ok, msg) = RootOps.setSuspended(pkg, want)
                            busy = false
                            if (ok) {
                                suspended = want
                                hint = msg
                                RootOps.recordChange(
                                    ctx,
                                    pkg = pkg,
                                    appLabel = appLabel,
                                    itemLabel = if (want) "冻结应用" else "解冻应用"
                                )
                            } else {
                                hint = msg
                            }
                        }
                    }
                    .padding(horizontal = 14.dp, vertical = 7.dp)
            ) {
                Text(
                    if (busy) "…" else if (suspended) "解冻" else "冻结",
                    color = if (execOk) c.accent else c.dim,
                    fontSize = 12.sp
                )
            }
        }
        hint?.let {
            Spacer(Modifier.height(4.dp))
            Text(it, color = c.dim, fontSize = 10.sp)
        }
    }
}