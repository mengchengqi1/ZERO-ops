package com.twilight.permmanager

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.compose.foundation.Image
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalContext
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.text.style.TextAlign

/* ============================ 隐私政策拦截页 ============================ */

/**
 * 首次启动的隐私政策页。
 *
 * 由 MainActivity.setContent 在尚未同意时独占渲染，用户同意前无法进入主界面，
 * 因此不存在「从某个入口绕过」的可能。
 */
@Composable
fun PrivacyGate(onAccept: () -> Unit) {
    val c = LocalEggColors.current
    // 滚动到底部后才允许同意，确保条款被真正看到。
    val scroll = rememberScrollState()
    val reachedBottom by remember {
        derivedStateOf {
            val max = scroll.maxValue
            max == 0 || scroll.value >= max - 8
        }
    }
    Surface(color = c.bg, modifier = Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().systemBarsPadding()) {
            Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 28.dp, bottom = 8.dp)) {
                Icon(
                    Icons.Filled.Shield,
                    contentDescription = null,
                    tint = c.accent,
                    modifier = Modifier.size(36.dp)
                )
                Spacer(Modifier.height(12.dp))
                Text("隐私政策", color = c.fg, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(4.dp))
                Text(
                    "开始使用 ZERO-ops 之前，请阅读并同意以下条款",
                    color = c.dim,
                    fontSize = 12.sp
                )
            }
            HorizontalDivider(color = c.divider)
            Column(
                Modifier.weight(1f).verticalScroll(scroll).padding(horizontal = 20.dp, vertical = 16.dp)
            ) {
                PolicySection(
                    "一、我们是什么",
                    "ZERO-ops 是一款运行在您手机本地的权限管理工具，用于查看与调整应用的权限授予状态、" +
                        "导出权限报告、以及查询通过 ADB 授权的高权限通道状态。"
                )
                PolicySection(
                    "二、没有服务器，数据不出本机",
                    "本应用为纯本地应用，不含任何云端服务器，也不包含任何联网上报、统计或广告 SDK。" +
                        "您的账户 ID、点数、经验、签到记录、使用历史、备份文件全部只保存在本机应用私有目录中，" +
                        "卸载应用即随系统一并删除。"
                )
                PolicySection(
                    "三、高权限从何而来",
                    "本应用自身不具备系统权限。所有需要高权限的操作（如读取应用列表、修改 AppOps 状态），" +
                        "都必须由您本人通过 ADB（或 Shizuku 等同类通道）主动授权后才会启用。" +
                        "是否授权、何时撤销，完全由您自行决定，应用不会、也无法自行提权。"
                )
                PolicySection(
                    "四、我们读取哪些信息",
                    "为实现功能，应用会读取：已安装应用的包名与应用名、权限与 AppOps 的当前状态、" +
                        "以及您主动触发的权限变更历史。上述信息仅在本机内存与本地存储中处理，" +
                        "仅在您点击「导出报告」或「备份」时，由您自行选择保存位置或分享对象。"
                )
                PolicySection(
                    "五、不会记录的内容",
                    "按最小必要原则，应用不记录您的通讯录、短信、通话记录、位置信息、相册内容、" +
                        "输入法内容或任何账号密码，也不会记录权限修改以外的敏感操作。"
                )
                PolicySection(
                    "六、备份加密",
                    "备份文件使用您自行设置的口令加密：口令经 PBKDF2-HMAC-SHA256（12 万次迭代 + 随机盐）派生 AES-256 密钥，" +
                        "再用 AES-GCM 加密数据并附带完整性校验标签。密钥不保存在任何地方，不上传任何服务器，" +
                        "仅在导出与导入时在本机内存中短暂存在。因此备份可以在重装应用、更换设备后用同一口令恢复；" +
                        "反之，没有口令的人（包括我们）无法解开您的备份。请妥善保管口令，遗忘后备份将无法恢复。"
                )
                PolicySection(
                    "七、您的权利",
                    "您可以随时在「我的 - 使用历史」中清空本地使用记录，在「我的 - 设置」中清空权限变更历史，" +
                        "或直接卸载应用以删除全部本地数据。以上操作均无需联网、无需申请。"
                )
                Spacer(Modifier.height(24.dp))
            }
            HorizontalDivider(color = c.divider)
            Column(Modifier.padding(16.dp)) {
                Button(
                    onClick = onAccept,
                    enabled = reachedBottom,
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = c.accent,
                        contentColor = c.bg,
                        disabledContainerColor = c.card,
                        disabledContentColor = c.dim
                    )
                ) {
                    Text(
                        if (reachedBottom) "同意并继续" else "请向下滑动阅读完整条款",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "不同意将无法使用本应用，您可以直接退出并卸载。",
                    color = c.dim,
                    fontSize = 11.sp,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

@Composable
private fun PolicySection(title: String, body: String) {
    val c = LocalEggColors.current
    Column(Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
        Text(title, color = c.fg, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
        Text(body, color = c.dim, fontSize = 12.sp, lineHeight = 19.sp)
    }
}

/* ============================ 「我的」主页面 ============================ */

/**
 * 「我的」页。
 *
 * 结构（自上而下）：
 *   1. 用户卡片：账户 ID、等级、经验条、点数
 *   2. 每日签到（置顶）：签到按钮 + 连续/累计天数 + 本周日历
 *   3. 第一行入口：设置
 *   4. 工具区：体检报告、权限变更历史（均已无条件开放）
 *   5. 数据区：备份、恢复
 *   6. 使用历史 / 关于 / 退出
 *
 * 积分解锁门槛已取消：工具区两行始终可点击，点击直接跳转到对应页面。
 */
@Composable
fun MineScreen(act: MainActivity, scope: kotlinx.coroutines.CoroutineScope) {
    val c = LocalEggColors.current

    // 账户与签到相关的可见状态，签到时整体刷新。
    var points by remember { mutableIntStateOf(Account.points(act)) }
    var exp by remember { mutableIntStateOf(Account.exp(act)) }
    var streak by remember { mutableIntStateOf(Account.signStreak(act)) }
    var total by remember { mutableIntStateOf(Account.signTotal(act)) }
    var signedToday by remember { mutableStateOf(Account.signedToday(act)) }
    var weekSigned by remember { mutableStateOf(Account.weekSigned(act)) }
    val weekDates = remember { Account.weekDates() }
    val accountId = remember { Account.displayId(act) }
    val level = exp / 100 + 1
    val expInLevel = exp % 100

    // 子页面切换（设置 / 使用历史），保持单层状态，避免引入导航库。
    var subPage by remember { mutableStateOf<String?>(null) }
    var showAbout by remember { mutableStateOf(false) }
    var showReport by remember { mutableStateOf(false) }
    // 使用历史列表，进入子页或写历史后刷新。
    var usage by remember { mutableStateOf<List<Account.UsageEvent>>(emptyList()) }
    // 备份/恢复口令输入框：null=关闭，否则表示当前要做的动作。
    var passDialog by remember { mutableStateOf<PassMode?>(null) }

    fun refreshAccount() {
        points = Account.points(act)
        exp = Account.exp(act)
        streak = Account.signStreak(act)
        total = Account.signTotal(act)
        signedToday = Account.signedToday(act)
        weekSigned = Account.weekSigned(act)
    }

    fun refreshUsage() {
        usage = Account.readUsage(act)
    }

    LaunchedEffect(Unit) { refreshUsage() }

    // 设置页与使用历史页作为覆盖层，保留「我的」的滚动位置。
    when (subPage) {
        "settings" -> {
            Column(Modifier.fillMaxSize()) {
                SubPageBar("设置") { subPage = null }
                SettingsScreen(act)
            }
            return
        }
        "usage" -> {
            Column(Modifier.fillMaxSize()) {
                SubPageBar("使用历史") { subPage = null }
                UsageList(
                    act = act,
                    list = usage,
                    onClear = {
                        scope.launch {
                            withContext(Dispatchers.IO) { Account.clearUsage(act) }
                            Account.addUsage(act, "设置", "清空本地使用历史")
                            refreshUsage()
                            act.toast("使用历史已清空")
                        }
                    }
                )
            }
            return
        }
        "onboarding" -> {
            // 引导页全屏覆盖，关闭后回到「我的」原滚动位置。
            OnboardingScreen(act = act) {
                markOnboardingDone(act)
                subPage = null
            }
            return
        }
    }

    LazyColumn(Modifier.fillMaxSize()) {

        /* ---------- 1. 用户卡片 ---------- */
        item {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp)
                    .background(c.card, RoundedCornerShape(16.dp))
                    .padding(16.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(c.accent.copy(alpha = 0.18f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.Filled.Egg,
                            contentDescription = null,
                            tint = c.accent,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            accountId,
                            color = c.fg,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "Lv.$level · 本机账户，无云端同步",
                            color = c.dim,
                            fontSize = 11.sp
                        )
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text("$points", color = c.accent, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                        Text("点数", color = c.dim, fontSize = 10.sp)
                    }
                }
                Spacer(Modifier.height(14.dp))
                // 经验条
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(c.divider)
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth((expInLevel / 100f).coerceIn(0f, 1f))
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(3.dp))
                            .background(c.accent)
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "经验 $expInLevel / 100 · 距下一级还差 ${100 - expInLevel}",
                    color = c.dim,
                    fontSize = 11.sp
                )
            }
        }

        /* ---------- 2. 每日签到（置顶） ---------- */
        item {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
                    .background(c.card, RoundedCornerShape(16.dp))
                    .padding(16.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("每日签到", color = c.fg, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "连续 $streak 天 · 累计 $total 天",
                            color = c.dim,
                            fontSize = 11.sp
                        )
                    }
                    Button(
                        onClick = {
                            val r = Account.signIn(act)
                            if (r.ok) {
                                refreshAccount()
                                refreshUsage()
                                act.toast("签到成功 +${Account.SIGN_REWARD_POINTS} 点数 +${Account.SIGN_REWARD_EXP} 经验")
                            } else {
                                refreshAccount()
                                act.toast(r.reason)
                            }
                        },
                        enabled = !signedToday,
                        shape = RoundedCornerShape(20.dp),
                        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = c.accent,
                            contentColor = c.bg,
                            disabledContainerColor = c.accent.copy(alpha = 0.15f),
                            disabledContentColor = c.accent
                        )
                    ) {
                        Icon(
                            if (signedToday) Icons.Filled.CheckCircle else Icons.Filled.CalendarMonth,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(if (signedToday) "已签到" else "签到", fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "每日 +${Account.SIGN_REWARD_POINTS} 点数、+${Account.SIGN_REWARD_EXP} 经验，断签后连续天数从 1 重新计算",
                    color = c.dim,
                    fontSize = 10.sp
                )
                Spacer(Modifier.height(14.dp))
                // 本周日历
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    val labels = listOf("一", "二", "三", "四", "五", "六", "日")
                    for (i in 0 until 7) {
                        val done = weekSigned.getOrElse(i) { false }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(labels[i], color = c.dim, fontSize = 10.sp)
                            Spacer(Modifier.height(6.dp))
                            Box(
                                Modifier
                                    .size(30.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(
                                        if (done) c.accent.copy(alpha = 0.20f) else c.bg
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                if (done) {
                                    Icon(
                                        Icons.Filled.Check,
                                        contentDescription = "已签到",
                                        tint = c.accent,
                                        modifier = Modifier.size(15.dp)
                                    )
                                } else {
                                    Text(
                                        weekDates.getOrElse(i) { 0 }.toString(),
                                        color = c.dim,
                                        fontSize = 11.sp
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        /* ---------- 3. 第一行：设置 ---------- */
        item { SectionTitle("账户") }
        item {
            RowBox(Modifier.clickable { subPage = "settings" }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Settings, contentDescription = null, tint = c.accent, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("设置", color = c.fg, fontSize = 14.sp)
                        Text("主题、强调色、语言、数据清理", color = c.dim, fontSize = 11.sp)
                    }
                    Icon(Icons.Filled.ChevronRight, contentDescription = null, tint = c.dim, modifier = Modifier.size(18.dp))
                }
            }
        }

        /* ---------- 4. 工具区（已取消积分门槛，全部开放） ---------- */
        item { SectionTitle("工具") }
        item {
            LockableRow(
                icon = Icons.Filled.HealthAndSafety,
                title = "体检报告",
                subtitle = "检查各应用的权限占用情况"
            ) { act.switchTab(Tab.HEALTH) }
        }
        item {
            LockableRow(
                icon = Icons.Filled.History,
                title = "权限变更历史",
                subtitle = "查看本机权限变更记录"
            ) { act.switchTab(Tab.HISTORY) }
        }

        /* ---------- 5. 数据区：备份 / 恢复 ---------- */
        item { SectionTitle("数据") }
        item {
            RowBox(Modifier.clickable { passDialog = PassMode.CREATE }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Backup, contentDescription = null, tint = c.accent, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("备份", color = c.fg, fontSize = 14.sp)
                        Text("用口令加密后保存到您选择的位置", color = c.dim, fontSize = 11.sp)
                    }
                    Icon(Icons.Filled.ChevronRight, contentDescription = null, tint = c.dim, modifier = Modifier.size(18.dp))
                }
            }
        }
        item {
            RowBox(Modifier.clickable { passDialog = PassMode.RESTORE }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Restore, contentDescription = null, tint = c.accent, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("恢复", color = c.fg, fontSize = 14.sp)
                        Text("用口令解密并还原备份数据", color = c.dim, fontSize = 11.sp)
                    }
                    Icon(Icons.Filled.ChevronRight, contentDescription = null, tint = c.dim, modifier = Modifier.size(18.dp))
                }
            }
        }

        /* ---------- 6. 使用历史 / 关于 ---------- */
        item { SectionTitle("其他") }
        item {
            RowBox(Modifier.clickable {
                refreshUsage()
                subPage = "usage"
            }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.ReceiptLong, contentDescription = null, tint = c.accent, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("使用历史", color = c.fg, fontSize = 14.sp)
                        Text("签到、设置、体检、备份等本地记录", color = c.dim, fontSize = 11.sp)
                    }
                    Icon(Icons.Filled.ChevronRight, contentDescription = null, tint = c.dim, modifier = Modifier.size(18.dp))
                }
            }
        }
        item {
            RowBox(Modifier.clickable { showAbout = true }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Info, contentDescription = null, tint = c.accent, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("关于", color = c.fg, fontSize = 14.sp)
                        Text("版本与隐私说明", color = c.dim, fontSize = 11.sp)
                    }
                    Icon(Icons.Filled.ChevronRight, contentDescription = null, tint = c.dim, modifier = Modifier.size(18.dp))
                }
            }
        }
        item {
            RowBox(Modifier.clickable {
                // 引导页可随时重看：清掉完成标记后弹出覆盖层，看完再落盘。
                subPage = "onboarding"
            }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Power, contentDescription = null, tint = c.accent, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("权限引导", color = c.fg, fontSize = 14.sp)
                        Text("电池优化 / 后台活动 / 通道授权的分步说明", color = c.dim, fontSize = 11.sp)
                    }
                    Icon(Icons.Filled.ChevronRight, contentDescription = null, tint = c.dim, modifier = Modifier.size(18.dp))
                }
            }
        }
        item { DonateSection() }
        item { AuthorSection(onReport = { showReport = true }) }
        item { Spacer(Modifier.height(20.dp)) }
    }

    if (showAbout) {
        AlertDialog(
            onDismissRequest = { showAbout = false },
            confirmButton = {
                TextButton(onClick = { showAbout = false }) { Text("关闭") }
            },
            containerColor = c.card,
            title = { Text("ZERO-ops", color = c.fg) },
            text = {
                Column {
                    Text("包名 " + act.packageName, color = c.dim, fontSize = 13.sp)
                    Spacer(Modifier.height(6.dp))
                    Text("账户 " + accountId, color = c.dim, fontSize = 13.sp)
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "本应用为纯本地权限管理工具，无云端服务器；高权限操作均需您自行通过 ADB 授权后启用。",
                        color = c.dim,
                        fontSize = 12.sp
                    )
                }
            }
        )
    }
    if (showReport) {
        ReportDialog(onDismiss = { showReport = false })
    }

    // 备份/恢复口令输入：先收口令，再拉起系统文件选择器。
    passDialog?.let { mode ->
        BackupPassDialog(
            mode = mode,
            onDismiss = { passDialog = null },
            onConfirm = { pass ->
                passDialog = null
                when (mode) {
                    PassMode.CREATE -> act.requestBackupCreate(pass)
                    PassMode.RESTORE -> act.requestBackupOpen(pass)
                }
            }
        )
    }
}

/* ============================ 备份 / 恢复口令弹窗 ============================ */

/** 口令输入框的用途。 */
enum class PassMode { CREATE, RESTORE }

/**
 * 备份/恢复口令输入弹窗。
 *
 * 为什么在应用内收口令，而不是用系统弹窗：口令要在拉起 SAF 之前就确定，
 * 而 SAF 是另一个 Activity，回调时机不可控；若在 onActivityResult 里再弹，
 * 用户切回来会看到界面卡住。这里先用 Compose 弹窗收齐口令，再一次性拉起选择器。
 */
@Composable
private fun BackupPassDialog(
    mode: PassMode,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    val c = LocalEggColors.current
    var pass by remember { mutableStateOf("") }
    var pass2 by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    val isCreate = mode == PassMode.CREATE
    val tooShort = pass.length < Backup.MIN_PASS_LEN
    val mismatch = isCreate && pass2 != pass
    val ok = !tooShort && !mismatch

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isCreate) "设置备份口令" else "输入备份口令", color = c.fg) },
        text = {
            Column {
                Text(
                    if (isCreate)
                        "口令用于加密备份文件。请牢记：忘记口令后，备份将无法恢复，我们也无法帮你找回。"
                    else
                        "请输入该备份文件加密时使用的口令。若是旧版备份，口令留空直接确认即可。",
                    color = c.dim, fontSize = 12.sp
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = pass,
                    onValueChange = { pass = it },
                    label = { Text("口令") },
                    singleLine = true,
                    visualTransformation = if (visible)
                        androidx.compose.ui.text.input.VisualTransformation.None
                    else androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    trailingIcon = {
                        TextButton(onClick = { visible = !visible }) {
                            Text(if (visible) "隐藏" else "显示", fontSize = 11.sp)
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                if (isCreate) {
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = pass2,
                        onValueChange = { pass2 = it },
                        label = { Text("再输一次") },
                        singleLine = true,
                        isError = mismatch,
                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (mismatch) {
                        Text("两次输入不一致", color = c.red, fontSize = 11.sp)
                    }
                    if (tooShort && pass.isNotEmpty()) {
                        Text("口令至少 ${Backup.MIN_PASS_LEN} 位", color = c.red, fontSize = 11.sp)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = ok,
                onClick = { onConfirm(pass) }
            ) { Text(if (isCreate) "下一步：选择保存位置" else "下一步：选择备份文件") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

/* ============================ 「我的」页内部组件 ============================ */

/** 子页面顶部返回栏。 */
@Composable
private fun SubPageBar(title: String, onBack: () -> Unit) {
    val c = LocalEggColors.current
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onBack) {
            Icon(Icons.Filled.ArrowBack, contentDescription = "返回", tint = c.accent)
        }
        Text(title, color = c.fg, fontSize = 16.sp, fontWeight = FontWeight.Bold)
    }
}

/**
 * 功能入口行（原「可加锁的功能行」）。
 *
 * 积分解锁门槛已取消，本组件的 locked 参数与锁定态渲染一并移除，
 * 仅保留与其它设置行一致的图标 + 标题 + 副标题 + 右箭头样式。
 */
@Composable
private fun LockableRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    val c = LocalEggColors.current
    RowBox(Modifier.clickable { onClick() }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                icon,
                contentDescription = null,
                tint = c.accent,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, color = c.fg, fontSize = 14.sp)
                Text(subtitle, color = c.dim, fontSize = 11.sp)
            }
            Icon(
                Icons.Filled.ChevronRight,
                contentDescription = null,
                tint = c.dim,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

/** 使用历史列表。 */
@Composable
private fun UsageList(
    act: MainActivity,
    list: List<Account.UsageEvent>,
    onClear: () -> Unit
) {
    val c = LocalEggColors.current
    val fmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.CHINA) }
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                if (list.isEmpty()) "暂无记录" else "共 ${list.size} 条",
                color = c.dim,
                fontSize = 11.sp,
                modifier = Modifier.weight(1f)
            )
            if (list.isNotEmpty()) {
                TextButton(onClick = onClear) {
                    Text("清空", color = c.dim, fontSize = 12.sp)
                }
            }
        }
        if (list.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("签到、调整设置、备份等操作会记录在这里", color = c.dim, fontSize = 12.sp)
            }
        } else {
            LazyColumn(Modifier.fillMaxSize()) {
                items(list) { e ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp)
                            .background(c.card, RoundedCornerShape(12.dp))
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(c.accent.copy(alpha = 0.16f))
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text(e.category, color = c.accent, fontSize = 10.sp)
                        }
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(e.detail, color = c.fg, fontSize = 13.sp)
                            Spacer(Modifier.height(2.dp))
                            Text(
                                fmt.format(Date(e.timeMillis)),
                                color = c.dim,
                                fontSize = 10.sp
                            )
                        }
                    }
                }
                item { Spacer(Modifier.height(20.dp)) }
            }
        }
    }
}

/* ============================ 捐赠区块（含收款码） ============================ */

/**
 * 捐赠区块。点击任一渠道先展示收款二维码，全屏可读，避免误触直接跳转。
 * 二维码资源来自 res/drawable：qr_wechat.png（微信）/ qr_alipay.jpg（支付宝）
 */
@Composable
private fun DonateSection() {
    val c = LocalEggColors.current
    var showWhich by remember { mutableStateOf(0) }
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .background(c.card, RoundedCornerShape(16.dp))
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Icons.Filled.Favorite,
                contentDescription = null,
                tint = c.red,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                "捐赠支持",
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = c.fg
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            "如果这个应用帮到了你，可以请开发者喝一杯咖啡。",
            fontSize = 12.sp,
            color = c.dim,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(12.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            DonatePill(
                title = "微信支付",
                hint = "点击查看收款码",
                brand = Color(0xFF07C160),
                mark = "微",
                modifier = Modifier.weight(1f),
                onClick = { showWhich = 1 }
            )
            DonatePill(
                title = "支付宝",
                hint = "点击查看收款码",
                brand = Color(0xFF1677FF),
                mark = "支",
                modifier = Modifier.weight(1f),
                onClick = { showWhich = 2 }
            )
        }
        Spacer(Modifier.height(12.dp))
        Text(
            "所有捐赠的钱款将用于该软件的维护以及新软件的开发",
            fontSize = 10.sp,
            color = c.dim.copy(alpha = 0.8f),
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
        )
    }
    if (showWhich != 0) {
        DonateQrDialog(
            which = showWhich,
            onDismiss = { showWhich = 0 }
        )
    }
}

/** 单个捐赠渠道按钮。 */
@Composable
private fun DonatePill(
    title: String,
    hint: String,
    brand: Color,
    mark: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val c = LocalEggColors.current
    Column(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .background(brand.copy(alpha = 0.10f))
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            Modifier
                .size(38.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(brand),
            contentAlignment = Alignment.Center
        ) {
            Text(mark, fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Color.White)
        }
        Spacer(Modifier.height(6.dp))
        Text(title, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = c.fg)
        Text(hint, fontSize = 9.sp, color = c.dim)
    }
}

/** 收款码弹窗。which：1=微信  2=支付宝。 */
@Composable
private fun DonateQrDialog(which: Int, onDismiss: () -> Unit) {
    val c = LocalEggColors.current
    val isWechat = which == 1
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
        title = {
            Text(
                if (isWechat) "微信收款码" else "支付宝收款码",
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = c.fg
            )
        },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Image(
                    painter = painterResource(
                        if (isWechat) R.drawable.qr_wechat else R.drawable.qr_alipay
                    ),
                    contentDescription = if (isWechat) "微信收款码" else "支付宝收款码",
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 380.dp)
                        .clip(RoundedCornerShape(12.dp)),
                    contentScale = ContentScale.Fit
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    if (isWechat) "打开微信 → 扫一扫 → 从相册选择" else "打开支付宝 → 扫一扫 → 从相册选择",
                    fontSize = 11.sp,
                    color = c.dim,
                    textAlign = TextAlign.Center
                )
            }
        }
    )
}

/* ============================ 作者与防伪声明 ============================ */

/** 作者 B 站空间。使用 v2 空间地址，即使未安装 B 站也能用浏览器打开。 */
private const val AUTHOR_BILI_URL = "https://space.bilibili.com/3537109757462941"

/** 举报电话号码。集中一处定义，便于后续变更。 */
private const val REPORT_PHONE = "15719248609"
/** 举报邮箱。与「向作者提意见」用同一个地址，故直接复用 FEEDBACK_MAIL，不另存一份。 */
private val REPORT_MAIL: String get() = FEEDBACK_MAIL

/**
 * 「我的」页最下方的作者与防伪区块。
 *
 * 目的：把作者身份与举报通道固定在界面最底部，让使用者能确认手上的
 * 安装包来自原作者；同时给盗版、换皮、二次打包留一条可追溯的举报路径。
 */
@Composable
private fun AuthorSection(onReport: () -> Unit) {
    val c = LocalEggColors.current
    val ctx = LocalContext.current
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .background(c.card, RoundedCornerShape(16.dp))
            .padding(16.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Icons.Filled.VerifiedUser,
                contentDescription = null,
                tint = c.accent,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                "正版标识",
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = c.fg
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(
            "本应用由南常岭独立开发并维护，未授权任何第三方转载或二次分发。",
            fontSize = 11.sp,
            color = c.dim
        )
        Spacer(Modifier.height(12.dp))
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(c.accent.copy(alpha = 0.08f))
                .clickable {
                    // 优先唤起 B 站，未安装则退回浏览器
                    val ok = runCatching {
                        ctx.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse(AUTHOR_BILI_URL))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }.isSuccess
                    if (!ok) {
                        runCatching {
                            ctx.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(AUTHOR_BILI_URL))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                    }
                }
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFFFB7299)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    "南",
                    color = Color.White,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text("作者 · 南常岭", color = c.fg, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                Text("B 站主页 · 点击查看", color = c.dim, fontSize = 11.sp)
            }
            Icon(
                Icons.Filled.ChevronRight,
                contentDescription = null,
                tint = c.dim,
                modifier = Modifier.size(18.dp)
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(c.red.copy(alpha = 0.08f))
                .clickable(onClick = onReport)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Filled.Report,
                contentDescription = null,
                tint = c.red,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text("举报盗版 / 山寨", color = c.fg, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                Text("换皮包可电话或邮件举报", color = c.dim, fontSize = 11.sp)
            }
            Icon(
                Icons.Filled.ChevronRight,
                contentDescription = null,
                tint = c.dim,
                modifier = Modifier.size(18.dp)
            )
        }
        Spacer(Modifier.height(10.dp))
        Text(
            "唯一发布渠道：B 站 南常岭。除此之外的任何来源均非正版。",
            fontSize = 10.sp,
            color = c.dim.copy(alpha = 0.8f),
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

/**
 * 举报详情弹窗。
 *
 * 只放一个举报电话，避免人多渠道走不通；号码可复制、可直接拨号。
 */
@Composable
private fun ReportDialog(onDismiss: () -> Unit) {
    val c = LocalEggColors.current
    val ctx = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = c.card,
        title = { Text("举报盗版 / 山寨", color = c.fg) },
        text = {
            Column {
                Text(
                    "若您在其他渠道看到本应用的换皮版、二次打包版或收费版，欢迎举报。",
                    color = c.dim,
                    fontSize = 12.sp
                )
                Spacer(Modifier.height(12.dp))
                Text("举报电话", color = c.fg, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(4.dp))
                Text(
                    REPORT_PHONE,
                    color = c.accent,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(10.dp))
                Spacer(Modifier.height(14.dp))
                Text("举报邮箱", color = c.fg, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(4.dp))
                Text(
                    REPORT_MAIL,
                    color = c.accent,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    "请尽量附上来源链接、截图与安装包信息，便于核实处理。本应用完全免费，任何以本应用名义收费的行为均非官方。",
                    color = c.dim,
                    fontSize = 11.sp
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                runCatching {
                    ctx.startActivity(
                        Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + REPORT_PHONE))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
                onDismiss()
            }) { Text("拨打电话") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = {
                    val m = Uri.Builder()
                        .scheme("mailto")
                        .opaquePart(REPORT_MAIL)
                        .appendQueryParameter("subject", "ZERO-ops 盗版举报")
                        .build()
                    runCatching {
                        ctx.startActivity(
                            Intent(Intent.ACTION_SENDTO, m)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                    onDismiss()
                }) { Text("发邮件") }
                TextButton(onClick = {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    runCatching { cm?.setPrimaryClip(ClipData.newPlainText("举报邮箱", REPORT_MAIL)) }
                    onDismiss()
                }) { Text("复制邮箱") }
            }
        }
    )
}
