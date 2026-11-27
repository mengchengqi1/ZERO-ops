package com.twilight.permmanager

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MonitorHeart
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Schedule
// ShowChart 在 material-icons 中已被标记弃用（方向敏感图标统一迁到 AutoMirrored），
// 直接引 AutoMirrored 版本，避免每次构建都刷一条弃用警告淹没真正的错误。
import androidx.compose.material.icons.automirrored.filled.ShowChart
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Work
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.twilight.permmanager.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 总览页（底部第一页）。
 *
 * 结构自上而下：
 *  1. 首屏 Hero（大圆角渐变主卡：圆形 Logo + 标题 + 副标题 + 胶囊信息行）
 *  2. 概览统计卡（权限总数 / 应用数 / 今日变动）
 *  3. 大尺寸趋势折线图（按住左右滑动看每日增减）
 *  4. 快捷功能网格
 */
@Composable
internal fun OverviewScreen(act: MainActivity, visible: Boolean = true, refreshTick: Int = 0) {
    val c = LocalEggColors.current
    val scope = rememberCoroutineScope()

    // 历史数据按天聚合，用于折线图与统计摘要。
    var history by remember { mutableStateOf<List<HistoryItem>>(emptyList()) }
    var latest by remember { mutableStateOf(0L) }
    // 建立快照的进行中状态与结果提示。
    var snapping by remember { mutableStateOf(false) }
    var snapInfo by remember { mutableStateOf("") }

    // 页面常驻组合树（AppRoot 用 zIndex/alpha 控制可见性），LaunchedEffect(Unit) 只会跑一次，
    // 因此这里必须以「变为可见」为触发点重读历史，否则在别的页面扫描出变更后回到总览仍看到空图。
    // refreshTick 作为全局刷新广播：用户点「刷新数据」时递增，即使本页已可见也要重跑。
    LaunchedEffect(visible, refreshTick) {
        if (visible) history = withContext(Dispatchers.IO) { Store.readHistory(act) }
    }
    // latest 仍作为手动刷新触发器：快照成功等场景可以递增它强制重读。
    LaunchedEffect(latest) {
        if (latest > 0L) history = withContext(Dispatchers.IO) { Store.readHistory(act) }
    }

    val points = remember(history) { aggregateHistory(history, 14) }
    val today = points.lastOrNull()
    val todayGranted = today?.granted ?: 0
    val todayRevoked = today?.revoked ?: 0
    val totalGranted = history.count { it.type == ChangeType.GRANTED }
    val totalRevoked = history.count { it.type == ChangeType.REVOKED }

    // Hero 区块的两项环境信息：版本号与通道状态。
    // 通道状态不抽成常驻 State 而是随可见性重算——用户可能在设置页刚授予 Shizuku，
    // 回到总览必须立刻反映出来，否则会误导成没授权成功。
    val verName = remember {
        runCatching { act.packageManager.getPackageInfo(act.packageName, 0).versionName }
            .getOrNull() ?: "?"
    }
    var shizukuReady by remember { mutableStateOf(false) }
    LaunchedEffect(visible, refreshTick) {
        if (visible) {
            shizukuReady = runCatching {
                // 三通道语义：Root 设备上 Shizuku 永远不 granted，但命令照样能跑。
                ShellExecutor.canExec()
            }.getOrDefault(false)
        }
    }

    LazyColumn(Modifier.fillMaxWidth()) {
        // ---------- 首屏 Hero ----------
        // 参考「暮光工具箱」首屏：圆形主色 Logo + 大标题 + 副标题 + 胶囊信息行，
        // 下面接一张大圆角主卡，主卡里放三格统计与大号渐变胶囊按钮。
        item {
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(24.dp))
                        .background(
                            Brush.verticalGradient(
                                listOf(
                                    c.accent.copy(alpha = 0.20f),
                                    c.card.copy(alpha = 0.92f)
                                )
                            )
                        )
                        .padding(horizontal = 18.dp, vertical = 20.dp)
                ) {
                    Box(
                        Modifier
                            .size(56.dp)
                            .clip(RoundedCornerShape(50))
                            .background(
                                Brush.linearGradient(
                                    listOf(c.accent, c.accent.copy(alpha = 0.55f))
                                )
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.Filled.Lock,
                            contentDescription = null,
                            tint = Color(0xFF2A211C),
                            modifier = Modifier.size(26.dp)
                        )
                    }
                    Spacer(Modifier.height(14.dp))
                    Text(
                        stringResource(R.string.app_name),
                        fontSize = 26.sp,
                        fontWeight = FontWeight.Bold,
                        color = c.fg
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "权限与联网管理工具箱",
                        fontSize = 12.sp,
                        color = c.dim
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        HeroPill("v$verName")
                        HeroPill(if (shizukuReady) "通道就绪" else "待授权", shizukuReady)
                        HeroPill("今日 +$todayGranted / -$todayRevoked")
                    }
                }
            }
        }

        // ---------- 统计摘要 ----------
        item {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                StatCard("今日新增", "$todayGranted", c.accent, Modifier.weight(1f))
                StatCard("今日减少", "$todayRevoked", c.orange, Modifier.weight(1f))
                StatCard("累计变动", "${totalGranted + totalRevoked}", c.green, Modifier.weight(1f))
            }
        }

        // ---------- 趋势图 ----------
        item {
            EggCard(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "权限趋势",
                    fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = c.fg
                        )
                        Text(
                            "最近 14 天新增 / 减少",
                    fontSize = 11.sp,
                            color = c.dim
                        )
                    }
                    Text(
                        "累计 +$totalGranted / -$totalRevoked",
                    fontSize = 11.sp,
                        color = c.dim
                    )
                }
                Spacer(Modifier.height(10.dp))
                // 空数据显示引导文案：历史为空时折线图只是贴底的零线，容易被误认为渲染失败。
                if (totalGranted == 0 && totalRevoked == 0) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(240.dp)
                            .background(c.bg.copy(alpha = 0.55f), RoundedCornerShape(16.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(
                                Icons.AutoMirrored.Filled.ShowChart,
                                contentDescription = null,
                                tint = c.dim.copy(alpha = 0.55f),
                                modifier = Modifier.size(30.dp)
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "还没有权限变更记录",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = c.dim
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "首次扫描只建立基线快照，\n之后权限有增减才会画出趋势",
                                fontSize = 10.sp,
                                color = c.dim.copy(alpha = 0.75f),
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                } else {
                    TrendChart(points = points, height = 240.dp)
                }
                Spacer(Modifier.height(12.dp))
                // 建立快照：把当前所有应用的权限集合存为基线，之后 detectChanges 才能对比出增减。
                // 首次使用时历史必然为空，这个按钮就是让趋势图开始有数据的入口。
                // 用整体大胶囊渐变按钮承载这个「主操作」，与参考图的中心按钮一致。
                EggGradientButton(
                    text = if (snapping) "正在建立基线…" else "建立快照",
                    enabled = !snapping,
                    icon = Icons.Filled.Save,
                    onClick = {
                        scope.launch {
                            snapping = true
                            val r = runCatching {
                                val apps = withContext(Dispatchers.IO) {
                                    PermRepo.loadApps(act, includeSystem = false, forceRefresh = true)
                                }
                                val bulk = withContext(Dispatchers.IO) {
                                    PermRepo.grantedPermsAll(forceRefresh = true)
                                }
                                withContext(Dispatchers.IO) {
                                    apps.forEach { app ->
                                        Store.saveSnapshot(
                                            act,
                                            app.packageName,
                                            bulk[app.packageName] ?: emptySet()
                                        )
                                    }
                                }
                                apps.size
                            }
                            snapping = false
                            r.onSuccess { n ->
                                snapInfo = "已为 $n 个应用建立基线，之后改动权限再扫描即可看到趋势"
                                act.toast("快照已建立：$n 个应用")
                            }.onFailure { e ->
                                act.toast("建立快照失败：${e.message ?: "未知原因"}")
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                if (snapInfo.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        snapInfo,
                        fontSize = 10.sp,
                        color = c.dim.copy(alpha = 0.85f)
                    )
                }
            }
        }

        // ---------- 快捷功能 ----------
        item { SectionTitle("快捷功能") }
        item {
            val actions = listOf(
                // 共 7 项，直接对应底层已实现的能力，不做「占位」按钮。
                QuickAction("分时段授权", "到点自动改权限", Icons.Filled.Schedule, c.accent) {
                    act.openOverlay(Overlay.TIME_RULE)
                },
                QuickAction("危险权限", "高危授权一览", Icons.Filled.Warning, c.orange) {
                    act.switchTab(Tab.RISK)
                },
                QuickAction("游戏模式", "开麦开相机、关定位", Icons.Filled.SportsEsports, c.green) {
                    act.openOverlay(Overlay.GAME)
                },
                QuickAction("隐私模式", "敏感权限一并限制", Icons.Filled.VisibilityOff, c.red) {
                    act.openOverlay(Overlay.PRIVACY)
                },
                QuickAction("工作模式", "放开通讯录与日历", Icons.Filled.Work, c.accent) {
                    act.openOverlay(Overlay.WORK)
                },
                QuickAction("极客玩法", "脚本自动执行", Icons.Filled.Terminal, c.green) {
                    act.openOverlay(Overlay.SCRIPT)
                },
                QuickAction("向作者提意见", "邮件反馈问题", Icons.Filled.Email, c.orange) {
                    act.sendFeedback()
                }
            )
            // 三列网格：用 Row 分组避免引入 LazyVerticalGrid 在 LazyColumn 内的嵌套高度问题。
            Column(Modifier.padding(horizontal = 12.dp)) {
                actions.chunked(3).forEach { rowItems ->
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        rowItems.forEach { a ->
                            QuickActionTile(a, Modifier.weight(1f))
                        }
                        // 补齐空位，保持等宽对齐。
                        repeat(3 - rowItems.size) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }

        item { Spacer(Modifier.height(20.dp)) }
    }
}

/** Hero 信息胶囊：一行只放短文本，超出交给系统省略。 */
@Composable
private fun HeroPill(text: String, ok: Boolean = false) {
    val c = LocalEggColors.current
    val tint = if (ok) c.green else c.dim
    Box(
        Modifier
            .clip(RoundedCornerShape(50))
            .background(tint.copy(alpha = 0.16f))
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(
            text,
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium,
            color = tint,
            maxLines = 1
        )
    }
}

/** 顶部统计小卡。 */
@Composable
private fun StatCard(
    label: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    val c = LocalEggColors.current
    Column(
        modifier
            .clip(RoundedCornerShape(14.dp))
            .background(c.card)
            .padding(vertical = 12.dp, horizontal = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            value,
                    fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
            color = accent
        )
        Spacer(Modifier.height(2.dp))
        Text(label, fontSize = 10.sp, color = c.dim)
    }
}

/** 快捷功能数据。 */
private data class QuickAction(
    val title: String,
    val sub: String,
    val icon: ImageVector,
    val tint: Color,
    val onClick: () -> Unit
)

/** 单个快捷功能方块。 */
@Composable
private fun QuickActionTile(a: QuickAction, modifier: Modifier = Modifier) {
    val c = LocalEggColors.current
    Surface(
        onClick = a.onClick,
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        color = c.card
    ) {
        Column(
            Modifier.padding(vertical = 12.dp, horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .background(a.tint.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    a.icon,
                    contentDescription = a.title,
                    tint = a.tint,
                    modifier = Modifier.size(18.dp)
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                a.title,
                    fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = c.fg,
                maxLines = 1
            )
            Text(
                a.sub,
                    fontSize = 9.sp,
                color = c.dim,
                maxLines = 1
            )
        }
    }
}
