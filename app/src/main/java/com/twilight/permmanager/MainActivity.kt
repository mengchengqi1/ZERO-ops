package com.twilight.permmanager

import android.app.AlertDialog
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.zIndex
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {

    private var shizukuRequested = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 开启多通道委托：此后 ShellExecutor.exec 会优先用 Root / Adb，都不可用才走 Shizuku。
        // 必须在任何命令下发之前设置，否则启动早期的探测仍会走旧的单通道逻辑。
        ShellExecutor.appContext = applicationContext
        ShellExecutor.delegateEnabled = true
        setupShizuku()
        setContent {
            // 主题/强调色在启动时从 SharedPreferences 读取。
            // 配色通过 LocalEggColors 下发，全界面（含硬编码色）统一换肤。
            val accent = currentAccent(this@MainActivity)
            val themeMode = readPrefInt(this@MainActivity, KEY_THEME, THEME_DARK)
            val dark = when (themeMode) {
                THEME_LIGHT -> false
                THEME_DARK -> true
                else -> isSystemInDarkTheme()
            }
            val eggColors = if (dark) darkEggColors(accent) else lightEggColors(accent)
            // Material You：Android 12+ 可取系统壁纸动态色，但需用户显式开启，
            // 否则「自选强调色」会被系统色覆盖而无从生效。
            val dynamic = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                readPrefInt(this@MainActivity, KEY_DYNAMIC, 0) == 1
            val scheme = when {
                dynamic && dark -> dynamicDarkColorScheme(this@MainActivity)
                dynamic && !dark -> dynamicLightColorScheme(this@MainActivity)
                dark -> darkColorScheme(
                    primary = accent,
                    background = eggColors.bg,
                    surface = eggColors.card,
                    onBackground = eggColors.fg,
                    onSurface = eggColors.fg,
                    onSurfaceVariant = eggColors.dim,
                    outlineVariant = eggColors.divider
                )
                else -> lightColorScheme(
                    primary = accent,
                    background = eggColors.bg,
                    surface = eggColors.card,
                    onBackground = eggColors.fg,
                    onSurface = eggColors.fg,
                    onSurfaceVariant = eggColors.dim,
                    outlineVariant = eggColors.divider
                )
            }
            // 动态色生效时，让自绘组件（LocalEggColors）也跟随 Material 主色，
            // 避免出现「系统动态色 + 手工强调色」两套配色打架。
            val applied = if (dynamic) {
                val base = eggColors
                EggColors(
                    bg = if (dark) base.bg else scheme.background,
                    card = if (dark) base.card else scheme.surface,
                    fg = scheme.onBackground,
                    dim = scheme.onSurfaceVariant,
                    divider = scheme.outlineVariant,
                    accent = scheme.primary,
                    orange = base.orange,
                    green = base.green,
                    red = base.red
                )
            } else eggColors
            CompositionLocalProvider(LocalEggColors provides applied) {
                MaterialTheme(colorScheme = scheme) {
                    // 首次启动必须先同意隐私政策，未同意则只渲染政策弹窗，
                    // 不进入 AppRoot，从根上避免绕过。
                    var agreed by remember { mutableStateOf(Account.privacyAccepted(this@MainActivity)) }
                    if (agreed) {
                        // 主界面与覆盖层平级叠放：主界面始终在组合树里（页面状态不丢），
                        // 覆盖层只在被打开时组合，关闭即离开组合树，下次进入是干净状态。
                        Box(Modifier.fillMaxSize()) {
                            AppRoot(this@MainActivity)
                            OverlayHost(this@MainActivity)
                            // 首次启动引导：与主界面平级叠放，关闭即离开组合树，
                            // 完成标记落盘后不再自动弹出（可从「我的」页重进）。
                            var showOnboarding by remember {
                                mutableStateOf(!onboardingDone(this@MainActivity))
                            }
                            if (showOnboarding) {
                                OnboardingScreen(act = this@MainActivity) {
                                    markOnboardingDone(this@MainActivity)
                                    showOnboarding = false
                                }
                            }
                        }
                    } else {
                        PrivacyGate {
                            // 必须落盘，否则每次冷启动都会因读到 false 而重复弹出。
                            // 使用历史由 AppRoot 的 first_entry_logged 逻辑登记，此处不重复写。
                            Account.acceptPrivacy(this@MainActivity)
                            agreed = true
                        }
                    }
                }
            }
        }
    }

    private fun setupShizuku() {
        android.util.Log.d("EGGDBG", "ping=" + runCatching { Shizuku.pingBinder().toString() }.getOrElse { "exc:" + it })
        android.util.Log.d("EGGDBG", "ver=" + runCatching { Shizuku.getVersion().toString() }.getOrElse { "exc:" + it })
        android.util.Log.d("EGGDBG", "pre11=" + runCatching { Shizuku.isPreV11().toString() }.getOrElse { "exc:" + it })
        android.util.Log.d("EGGDBG", "uid=" + android.os.Process.myUid())
        runCatching {
            if (Shizuku.isPreV11() || Shizuku.checkSelfPermission() == 0) return
            Shizuku.addRequestPermissionResultListener { _, grant ->
                runOnUiThread {
                    Toast.makeText(
                        this,
                        if (grant == 0) "Shizuku 权限已授权" else "Shizuku 权限被拒绝",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            if (!shizukuRequested) {
                shizukuRequested = true
                runCatching { Shizuku.requestPermission(0) }
            }
        }
    }

    fun openAppInfo(pkg: String) {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.onFailure { toast("无法打开应用详情") }
    }

    fun openUsageAccess() {
        runCatching {
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { toast("无法打开使用情况访问设置") }
    }

    // ==================== 「我的」页交互 ====================

    /** 全局挂起的一次性回调，供 SAF 返回时使用。口令随回调一起保存，避免跨 Activity 丢失。 */
    private var pendingCreate: ((Uri) -> Unit)? = null
    private var pendingOpen: ((Uri) -> Unit)? = null
    /** 本次备份/恢复用的口令（在拉起系统文件选择器之前收集）。 */
    private var pendingPass: String = ""

    /** 请求码，避免与其它 startActivityForResult 冲突。 */
    private val REQ_BACKUP_CREATE = 0x6B01
    private val REQ_BACKUP_OPEN = 0x6B02

    /** 跨页面切换 tab 的通道（供「我的 → 工具」入口跳转到对应页面）。 */
    private var tabSwitcher: ((Tab) -> Unit)? = null

    internal fun switchTab(t: Tab) {
        tabSwitcher?.invoke(t)
    }
    /**
     * 全屏覆盖层（快捷功能打开的二级页面）。
     *
     * 为什么不做成 Tab 枚举项：底部栏只有 4 个位置、侧边菜单只放权限类页面，
     * 而游戏/隐私/工作模板、极客脚本、分时段授权都属于「用完即走」的深链路，
     * 塞进 Tab 会让导航语义变乱。这里用覆盖层，返回即关闭，副标题栏自带关闭按钮。
     *
     * 用 mutableStateOf 而不是普通 var：普通字段的写入不会触发重组，
     * openOverlay 之后界面不会有任何反应——这正是「点了没反应」的典型成因。
     */
    internal val overlayState = mutableStateOf<Overlay?>(null)
    /** 打开覆盖层。 */
    internal fun openOverlay(o: Overlay) {
        overlayState.value = o
    }
    /** 关闭覆盖层。 */
    internal fun closeOverlay() {
        overlayState.value = null
    }

    /**
     * 「向作者提意见」：拉起邮件客户端，预填收件人、主题与设备信息。
     *
     * 必须用 ACTION_SENDTO + mailto:，而不是 ACTION_SEND + text/plain：
     * 后者会弹出一堆「分享到」目标（微信、QQ、记事本），用户选了也不会真的发邮件。
     * ACTION_SENDTO 只会命中真正声明了 mailto scheme 的邮件应用。
     *
     * 仍要兜底：ROM 里可能一个邮件客户端都没有（很多国产 ROM 默认不带），
     * 此时 resolveActivity 返回 null，改成把反馈地址复制到剪贴板并提示用户，
     * 否则点了没反应，用户只会以为按钮坏了。
     */
    internal fun sendFeedback() {
        val version = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull() ?: "unknown"
        val body = buildString {
            appendLine()
            appendLine()
            appendLine("——————————————")
            appendLine("以下信息由应用自动补充，有助于定位问题：")
            appendLine("应用版本：$version")
            appendLine("系统版本：Android ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})")
            appendLine("设备型号：${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
            appendLine("ROM：${android.os.Build.DISPLAY}")
            appendLine("高权限通道：${shizukuStatus()}")
        }
        val uri = android.net.Uri.Builder()
            .scheme("mailto")
            .opaquePart(FEEDBACK_MAIL)
            .appendQueryParameter("subject", "ZERO-ops 反馈 (v$version)")
            .appendQueryParameter("body", body)
            .build()
        val i = Intent(Intent.ACTION_SENDTO, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val resolved = i.resolveActivity(packageManager)
        if (resolved == null) {
            // 没有邮件客户端：把地址放进剪贴板，用户还能自己找渠道发。
            runCatching {
                val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("反馈邮箱", FEEDBACK_MAIL))
            }
            toast("未找到邮件应用，已复制反馈邮箱：$FEEDBACK_MAIL")
            return
        }
        runCatching { startActivity(i) }.onFailure { toast("无法打开邮件应用") }
    }
    internal fun bindTabSwitcher(setter: ((Tab) -> Unit)?) {
        tabSwitcher = setter
    }

    fun trace(tag: String) {
        runCatching {
            val d = getExternalFilesDir(null) ?: filesDir
            java.io.File(d, "trace.txt").appendText(java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date()) + " " + tag + "\n")
        }
    }
    /** 拉起系统「创建文件」页面，默认文件名由 Backup 生成。口令用于加密导出。 */
    fun requestBackupCreate(pass: String) {
        if (pass.length < Backup.MIN_PASS_LEN) { toast("口令至少 ${Backup.MIN_PASS_LEN} 位"); return }
        pendingPass = pass
        runCatching {
            trace("entered requestBackupCreate")
            val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/octet-stream"
                putExtra(Intent.EXTRA_TITLE, Backup.suggestFileName(this@MainActivity))
                // 不添加 FLAG_ACTIVITY_NEW_TASK：带该 flag 时 startActivityForResult 在部分
                // ROM（含 MagicOS）会走 startActivity 路径，回调被直接丢弃，形成静默无结果。
            }
            trace("issuing CREATE_DOCUMENT")
            android.util.Log.d("EGGBK", "requestBackupCreate issued")
            pendingCreate = { uri -> performBackup(uri) }
            startActivityForResult(i, REQ_BACKUP_CREATE)
        }.onFailure { toast("无法打开文件保存页面：" + (it.message ?: it.javaClass.simpleName)) }
    }

    /** 拉起系统「选取文件」页面，用于恢复。口令用于解密；旧格式可留空。 */
    fun requestBackupOpen(pass: String) {
        pendingPass = pass
        runCatching {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                // 同上：避免 NEW_TASK 打断 for-result 任务栈。
            }
            pendingOpen = { uri -> performRestore(uri) }
            startActivityForResult(i, REQ_BACKUP_OPEN)
        }.onFailure { toast("无法打开文件选取页面：" + (it.message ?: it.javaClass.simpleName)) }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        trace("onActivityResult req=" + requestCode + " res=" + resultCode + " uri=" + uri)
        when (requestCode) {
            REQ_BACKUP_CREATE -> {
                val cb = pendingCreate
                pendingCreate = null
                // 逐项校验并明确告知，不再静默丢弃结果。
                if (resultCode != RESULT_OK) {
                    android.util.Log.d("EGGBK", "backup cancelled resultCode=" + resultCode)
                    return
                }
                if (uri == null) {
                    toast("未获取到保存位置，请重试")
                    return
                }
                if (cb == null) {
                    toast("备份回调已失效，请重试")
                    return
                }
                cb(uri)
            }
            REQ_BACKUP_OPEN -> {
                val cb = pendingOpen
                pendingOpen = null
                if (resultCode != RESULT_OK) {
                    android.util.Log.d("EGGBK", "restore cancelled resultCode=" + resultCode)
                    return
                }
                if (uri == null) {
                    toast("未获取到备份文件，请重试")
                    return
                }
                if (cb == null) {
                    toast("恢复回调已失效，请重试")
                    return
                }
                cb(uri)
            }
        }
    }

    /** 真正执行备份：先写临时文件，再拷进用户选中的 Uri。 */
    private fun performBackup(uri: Uri) {
        android.util.Log.d("EGGBK", "performBackup enter uri=" + uri)
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val tmp = java.io.File(cacheDir, "egg_backup_tmp.bin")
                    android.util.Log.d("EGGBK", "performBackup cacheDir=" + cacheDir.absolutePath)
                    try {
                    val res = Backup.writeTo(this@MainActivity, tmp, pendingPass)
                    android.util.Log.d("EGGBK", "writeTo returned ok=" + res.ok + " msg=" + res.message)
                    if (!res.ok) return@runCatching res
                    val tmpLen = tmp.length()
                    android.util.Log.d("EGGBK", "performBackup tmp=" + tmpLen + "B uri=" + uri)
                    val os = contentResolver.openOutputStream(uri)
                        ?: return@runCatching Backup.Result(false, "无法写入所选位置（openOutputStream 为 null）")
                    os.use { out -> tmp.inputStream().use { it.copyTo(out) }; out.flush() }
                    // 写完后回读验证，防止得到 0B 空文件却当成功。
                    var written = -1L
                    runCatching {
                        contentResolver.openInputStream(uri)?.use { ins ->
                            val buf = ByteArray(8192); var n = 0L
                            while (true) { val r = ins.read(buf); if (r < 0) break; n += r }
                            written = n
                        }
                    }
                    android.util.Log.d("EGGBK", "performBackup written=" + written + "B expect=" + tmpLen + "B")
                    if (written > 0 && written != tmpLen) {
                        return@runCatching Backup.Result(false, "写入不完整：" + written + "/" + tmpLen + " 字节")
                    }
                    if (written == 0L && tmpLen > 0) {
                        return@runCatching Backup.Result(false, "目标文件仍为空，写入失败")
                    }
                    val name = Backup.suggestFileName(this@MainActivity)
                    Backup.noteBackup(this@MainActivity, name)
                    Backup.Result(true, "备份已保存")
                    } finally {
                        runCatching { tmp.delete() }
                    }
                }.getOrElse { e ->
                    android.util.Log.e("EGGBK", "performBackup failed", e)
                    Backup.Result(false, "备份失败：" + (e.message ?: e.javaClass.simpleName))
                }
            }
            toast(r.message)
        }
    }

    /** 真正执行恢复：把 Uri 拷到临时文件后交给 Backup 解密还原。 */
    private fun performRestore(uri: Uri) {
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val tmp = java.io.File(cacheDir, "egg_restore_tmp.bin")
                    contentResolver.openInputStream(uri)?.use { ins ->
                        tmp.outputStream().use { ins.copyTo(it) }
                    } ?: return@runCatching Backup.Result(false, "无法读取所选文件")
                    val fmt = Backup.detectFormat(tmp)
                    val res = when (fmt) {
                        2 -> Backup.restoreFrom(this@MainActivity, tmp, pendingPass)
                        1 -> Backup.restoreFromV1(this@MainActivity, tmp)
                        else -> Backup.Result(false, "无法识别的备份文件（不是 ZERO-ops 备份）")
                    }
                    tmp.delete()
                    if (res.ok) {
                        Account.addUsage(this@MainActivity, "恢复", "从备份文件导入账号与设置")
                    }
                    res
                }.getOrElse { e -> Backup.Result(false, "恢复失败：${e.message}") }
            }
            toast(r.message)
        }
    }

    fun toast(msg: String) = runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }

    /** v2.0.5 全局开关：遍历全部已安装包，把所有包的 op 批量置为 ignore/default。
     *  运行在 IO 线程，不阻塞 UI；通过 onProgress 回报进度，onDone 回报收尾结果。
     *  @param deny true=全局禁止(false→ignore)，false=恢复允许(true→default)
     */
    fun runBlockingGlobalToggle(
        g: PermRepo.GlobalOp,
        deny: Boolean,
        onProgress: (Int, Int) -> Unit,
        onDone: (Boolean, Int, List<String>) -> Unit
    ) {
        lifecycleScope.launch {
            val mode = if (deny) "ignore" else "default"
            val res: Pair<Int, List<String>> = withContext(Dispatchers.IO) {
                PermRepo.GlobalBlock.applyAll(g.op, mode) { d, t ->
                    runOnUiThread { onProgress(d, t) }
                }
            }
            // applyAll 返回 Pair<成功数, 失败包列表>
            onDone(res.second.isEmpty(), res.first, res.second)
        }
    }
    fun shareFile(content: String, fileName: String, subject: String) {
        runCatching {
            val dir = java.io.File(filesDir, "reports")
            if (!dir.exists()) dir.mkdirs()
            val f = java.io.File(dir, fileName)
            f.writeText(content, Charsets.UTF_8)
            val uri = androidx.core.content.FileProvider.getUriForFile(
                this, "$packageName.fileprovider", f
            )
            val i = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_SUBJECT, subject)
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(i, subject).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { t -> toast("分享失败: " + (t.message ?: t.javaClass.simpleName)) }
    }

    fun shareText(text: String, subject: String) {
        // 小文本降级路径；超过 Binder 上限的内容请使用 shareFile
        runCatching {
            if (text.length > 200_000) {
                shareFile(text, "perm_report.json", subject)
                return
            }
            val i = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, subject)
                putExtra(Intent.EXTRA_TEXT, text)
            }
            startActivity(Intent.createChooser(i, "导出报告").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { toast("分享失败") }
    }
}

/* ============================ 根容器 ============================ */

internal enum class Tab(val title: String, val inBottomBar: Boolean = false) {
    OVERVIEW("总览", true),
    PERMS("权限视图"),
    APPS("应用", true),
    NETCTL("联网管理"),
    GEEK("极客"),
    CHANNEL("通道", true),
    HEALTH("权限体检"),
    DEVICE("设备能力"),
    RISK("重要权限"),
    HISTORY("权限变更历史"),
    SETTINGS("设置"),
    MINE("我的", true)
}
/** 底部栏展示的 Tab；顺序即视觉顺序。 */
private val BOTTOM_TABS = listOf(Tab.OVERVIEW, Tab.APPS, Tab.CHANNEL, Tab.MINE)

/**
 * 右上角菜单展示的 Tab。
 * 「权限视图」原本是底部第一项，现按需求移入菜单；
 * SETTINGS 已迁入「我的」页第一行，此处移除，避免双入口。
 */
private val MENU_TABS = listOf(Tab.PERMS, Tab.NETCTL, Tab.GEEK, Tab.HEALTH, Tab.DEVICE, Tab.RISK, Tab.HISTORY)

@Composable
private fun AppRoot(act: MainActivity) {
    val c = LocalEggColors.current  // 当前主题配色
    var tab by remember { mutableStateOf(Tab.OVERVIEW) }
    // 已访问过的 Tab 集合。只增不减：首次切到某页时才让它进组合，
    // 之后永久保留，从而兼得「启动不引爆全部加载」与「切回来状态不丢」。
    var visited by remember { mutableStateOf(setOf(Tab.OVERVIEW)) }
    // tab 变化时把新 tab 并入 visited。放在 SideEffect 之前用派生写回更安全：
    // 直接在下面遍历里读 visited 会让首次组合读到旧值，等于白改。
    if (tab !in visited) visited = visited + tab
    // 全局刷新信号。头部菜单「刷新状态」递增它，所有已组合页面据此重载数据。
    // 之所以不用 tab/visible 做触发点：页面是常驻组合树，全局刷新必须有一个
    // 与页面无关的递增信号，才能把「用户点了刷新」这件事广播到每一页。
    var refreshTick by remember { mutableStateOf(0) }
    // 全局刷新中的提示条文案（空串表示不显示），给用户一个「确实动了」的反馈。
    var refreshInfo by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    // 把切换 tab 的能力注册给 Activity，使「我的 → 工具」入口能直接跳页。
    DisposableEffect(Unit) {
        act.bindTabSwitcher { t -> tab = t }
        onDispose { act.bindTabSwitcher(null) }
    }
    // 隐私政策刚同意后首次进入，记录一条使用历史。
    LaunchedEffect(Unit) {
        val fresh = act.getSharedPreferences("egg_account", Activity.MODE_PRIVATE)
            .getBoolean("first_entry_logged", false)
        if (!fresh) {
            Account.addUsage(act, "设置", "同意隐私政策，首次进入应用")
            act.getSharedPreferences("egg_account", Activity.MODE_PRIVATE).edit()
                .putBoolean("first_entry_logged", true).apply()
        }
    }
    // 分时段授权：每次进入 App 时追平错过的时段。
    // 该调用内部会先判状态缓存，没变化就静默返回，不产生任何执行日志与 IO 开销。
    // 必须放在启动后（而不是 Application.onCreate），因为下发依赖 Shizuku 已连上。
    LaunchedEffect(Unit) {
        AutoScheduler.reconcileAsync(act)
    }
    Scaffold(
        containerColor = c.bg,
        bottomBar = {
            NavigationBar(containerColor = c.card) {
                BOTTOM_TABS.forEach { t ->
                    NavigationBarItem(
                        selected = tab == t,
                        onClick = { tab = t },
                        icon = {
                            Icon(
                                when (t) {
                                    Tab.OVERVIEW -> Icons.Filled.Dashboard
                                    Tab.PERMS -> Icons.Filled.Lock
                                    Tab.APPS -> Icons.Filled.Apps
                                    Tab.GEEK -> Icons.Filled.Terminal
                                    Tab.NETCTL -> Icons.Filled.WifiOff
                                    Tab.CHANNEL -> Icons.Filled.Cable
                                    Tab.HEALTH -> Icons.Filled.MonitorHeart
                                    Tab.DEVICE -> Icons.Filled.PhoneAndroid
                                    Tab.RISK -> Icons.Filled.Warning
                                    Tab.HISTORY -> Icons.Filled.History
                                    Tab.SETTINGS -> Icons.Filled.Settings
                                    Tab.MINE -> Icons.Filled.Person
                                },
                                contentDescription = t.title
                            )
                        },
                        label = { Text(t.title, fontSize = 11.sp) }
                    )
                }
            }
        }
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            Header(
                act = act,
                tab = tab,
                scope = scope,
                onSelectTab = { tab = it },
                onRefresh = {
                    // 全局刷新：清掉 PermRepo 全部进程级缓存 → 重探通道状态 → 广播给所有页面。
                    // 三条都必须做，缺任何一条用户都会觉得「点了没反应」：
                    //   1) 不清缓存：页面重载时仍然走 TTL 短路，拿回的还是旧数据
                    //   2) 不重探状态：胶囊标签仍显示旧的「已授权/未授权」
                    //   3) 不递增 tick：常驻页面的 LaunchedEffect 不会重跑
                    PermRepo.invalidateAllCaches()
                    refreshTick += 1
                    refreshInfo = "已刷新"
                },
                refreshInfo = refreshInfo,
                onRefreshInfoConsumed = { refreshInfo = "" }
            )
            // 关键改动：不再用 when (tab) 销毁重建页面。
            // 旧写法切页时当前 Composable 直接离开组合，切回来所有 remember 归零、
            // 所有 LaunchedEffect 重跑（loadPermissionTypes / loadApps / healthCheck 全是重活）。
            // 现在五个页面一次性全部进组合并常驻，只用 zIndex + alpha 控制谁可见：
            //   - 页面不销毁 => remember 状态（搜索词、筛选、展开集合、选中项）全部保留
            //   - LaunchedEffect(Unit) 只在首次组合时跑一次 => 切回来不再重新加载
            Box(Modifier.weight(1f)) {
                // 关键改动（性能）：不再一次性组合全部 7 个页面。
                // 旧写法虽然保住了 remember 状态，但每个页面的 LaunchedEffect(Unit) 会在
                // 启动瞬间同时触发——loadPermissionTypes 里要跑 dumpsys package、
                // loadApps 要扫描全部已安装包、healthCheck 要逐个应用查询权限占用，
                // 三个重活全挤在同一条 Shizuku binder 通道上互相排队，首屏因此长时间卡顿。
                // 现在只在页面首次被访问时组合，之后常驻（never 移除），
                // 既拿到「切回来不重载」的收益，又不会在启动瞬间引爆全部加载。
                Tab.entries.forEach { t ->
                    if (t !in visited) return@forEach
                    val visible = tab == t
                    Box(
                        Modifier
                            .fillMaxSize()
                            // 可见页在上层；不可见页 alpha=0 且通过 zIndex 下沉
                            .zIndex(if (visible) 1f else 0f)
                            .graphicsLayer {
                                alpha = if (visible) 1f else 0f
                            }
                    ) {
                        TabPage(t, act, scope, visible, refreshTick)
                    }
                }
            }
        }
    }
}

/**
 * 单个页面的内容分发。
 *
 * 与旧的 `when (tab)` 的区别：这里被 AppRoot 对五个 Tab 各调用一次，
 * 页面实体因此常驻组合树，切页只改变父容器的 zIndex/alpha，不会触发重建。
 */
@Composable
private fun TabPage(
    t: Tab,
    act: MainActivity,
    scope: kotlinx.coroutines.CoroutineScope,
    visible: Boolean = true,
    refreshTick: Int = 0
) {
    val c = LocalEggColors.current  // 当前主题配色
    when (t) {
        Tab.OVERVIEW -> OverviewScreen(act, visible, refreshTick)
        Tab.PERMS -> PermsScreen(act, refreshTick)
        Tab.APPS -> AppsScreen(act, refreshTick)
        Tab.NETCTL -> NetCtlScreen(act, refreshTick)
        Tab.GEEK -> ScriptScreen(act)
        Tab.HEALTH -> HealthScreen(act, refreshTick)
        Tab.DEVICE -> DeviceCapScreen(act, refreshTick)
        Tab.RISK -> RiskScreen(act, refreshTick)
        Tab.HISTORY -> HistoryScreen(act, scope, refreshTick)
        Tab.CHANNEL -> ChannelScreen(act)
        Tab.SETTINGS -> SettingsScreen(act)
        Tab.MINE -> MineScreen(act, scope)
    }
}

@Composable
private fun Header(
    act: MainActivity,
    tab: Tab,
    scope: kotlinx.coroutines.CoroutineScope,
    onSelectTab: (Tab) -> Unit,
    onRefresh: () -> Unit = {},
    refreshTick: Int = 0,
    refreshInfo: String = "",
    onRefreshInfoConsumed: () -> Unit = {}
) {
    val c = LocalEggColors.current  // 当前主题配色
    // 通道状态必须跟着全局刷新信号重算。
    // 旧写法是 `remember { mutableStateOf(shizukuStatus()) }` —— 只在首次组合时求值一次，
    // 之后无论怎么点刷新都只是个字符串赋值，标签颜色与文案永远停在启动那一刻，
    // 这就是用户反馈「刷新按钮是个摆设」的直接原因之一。
    // 现在把 refreshTick 作为 remember 的 key：每次全局刷新都会重新求值 shizukuStatus()。
    var status by remember(refreshTick) { mutableStateOf(shizukuStatus()) }
    var menuOpen by remember { mutableStateOf(false) }
    // 「已刷新」提示显示 1.6 秒后自动消失，避免常驻占位。
    LaunchedEffect(refreshInfo) {
        if (refreshInfo.isNotEmpty()) {
            kotlinx.coroutines.delay(1600)
            onRefreshInfoConsumed()
        }
    }
    // 全局刷新生效后（refreshTick 变化会从上层重算组合）同步一次标签。
    // 这里用 act 的生命周期兜底：下次任何重组都会走到 shizukuStatus()。
    val ok = status.contains("已授权")
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            // 标题随页面变化；字号加大到 24sp 形成 Hero 层次，与下方留白一起撑住首屏。
            Text(tab.title, fontSize = 24.sp, fontWeight = FontWeight.Bold, color = c.fg)
            Spacer(Modifier.height(6.dp))
            // 通道状态做成胶囊标签，取代原先的纯文字一行，视觉上更接近卡片式工具箱。
            Row(
                Modifier
                    .clip(RoundedCornerShape(50))
                    .background(if (ok) c.green.copy(alpha = 0.14f) else c.orange.copy(alpha = 0.16f))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier
                        .size(6.dp)
                        .clip(RoundedCornerShape(50))
                        .background(if (ok) c.green else c.orange)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    status,
                    fontSize = 11.sp,
                    color = if (ok) c.green else c.orange
                )
            }
        }
        if (tab == Tab.HISTORY) {
            TextButton(onClick = {
                scope.launch {
                    withContext(Dispatchers.IO) { Store.clearHistory(act) }
                    act.toast("历史已清空")
                }
            }) { Text("清空", color = c.dim, fontSize = 12.sp) }
        }
        Box {
            // 圆形柔色底 + 主色图标，对应参考图右上角的圆形功能钮。
            IconButton(
                onClick = { menuOpen = true },
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(50))
                    .background(c.accent.copy(alpha = 0.16f))
            ) {
                Icon(Icons.Filled.Menu, contentDescription = "菜单", tint = c.accent, modifier = Modifier.size(20.dp))
            }
            DropdownMenu(
                expanded = menuOpen,
                onDismissRequest = { menuOpen = false }
            ) {
                MENU_TABS.forEach { t ->
                    val selected = tab == t
                    DropdownMenuItem(
                        text = {
                            Text(
                                t.title,
                                fontSize = 14.sp,
                                color = if (selected) c.accent else c.fg
                            )
                        },
                        leadingIcon = {
                            Icon(
                                menuIcon(t),
                                contentDescription = t.title,
                                tint = if (selected) c.accent else c.dim
                            )
                        },
                        onClick = {
                            menuOpen = false
                            onSelectTab(t)
                        }
                    )
                }
                HorizontalDivider(color = c.dim.copy(alpha = 0.25f))
                DropdownMenuItem(
                    text = {
                        Text(
                            if (refreshInfo.isNotEmpty()) refreshInfo else "刷新数据",
                            fontSize = 14.sp,
                            color = if (refreshInfo.isNotEmpty()) c.green else c.fg
                        )
                    },
                    leadingIcon = {
                        Icon(
                            Icons.Filled.Refresh,
                            contentDescription = "刷新",
                            tint = if (refreshInfo.isNotEmpty()) c.green else c.dim
                        )
                    },
                    onClick = {
                        menuOpen = false
                        // 真正的全局刷新：清缓存 + 递增 tick 让所有常驻页面重载。
                        // 旧实现只有 `status = shizukuStatus()`，既不碰 PermRepo 缓存，
                        // 也不会让任何页面重建 —— 点了等于什么都没发生，正是「摆设」的来源。
                        onRefresh()
                        status = shizukuStatus()
                    }
                )
            }
        }
    }
}

/** 菜单项图标。 */
private fun menuIcon(t: Tab) = when (t) {
    Tab.OVERVIEW -> Icons.Filled.Dashboard
    Tab.PERMS -> Icons.Filled.Lock
    Tab.APPS -> Icons.Filled.Apps
    Tab.GEEK -> Icons.Filled.Terminal
    Tab.NETCTL -> Icons.Filled.WifiOff
    Tab.CHANNEL -> Icons.Filled.Cable
    Tab.HEALTH -> Icons.Filled.MonitorHeart
    Tab.DEVICE -> Icons.Filled.PhoneAndroid
    Tab.RISK -> Icons.Filled.Warning
    Tab.HISTORY -> Icons.Filled.History
    Tab.SETTINGS -> Icons.Filled.Settings
    Tab.MINE -> Icons.Filled.Person
}

private fun shizukuStatus(): String = when {
    !ShellExecutor.isAvailable() -> "Shizuku 未运行，请先启动 Shizuku"
    !ShellExecutor.isGranted() -> "Shizuku 已运行，等待授权"
    else -> "Shizuku 已授权"
}

/* ============================ 通用组件 ============================ */

@Composable
internal fun Loading(text: String = "读取中…") {
    val c = LocalEggColors.current  // 当前主题配色
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator(color = c.accent, strokeWidth = 2.dp)
            Spacer(Modifier.height(12.dp))
            Text(text, color = c.dim, fontSize = 13.sp)
        }
    }
}

@Composable
internal fun Empty(text: String) {
    val c = LocalEggColors.current  // 当前主题配色
    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Text(text, color = c.dim, fontSize = 13.sp)
    }
}

@Composable
internal fun SectionTitle(t: String) {
    val c = LocalEggColors.current  // 当前主题配色
    Text(
        t,
        color = c.dim,
        fontSize = 11.sp,
        modifier = Modifier.padding(start = 16.dp, top = 14.dp, bottom = 6.dp)
    )
}

/**
 * 渐变胶囊主按钮（参考图「下载最新版」那一颗）。
 *
 * 与 Material3 Button 的取舍：这里用 Brush 横向渐变 + 全圆角，
 * 文字取深色以在浅色高亮渐变上保持可读；禁用态整体降透明度，
 * 避免出现「按钮还在但点了没反应」的误判。
 */
@Composable
internal fun EggGradientButton(
    text: String,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val c = LocalEggColors.current
    // 渐变两端：起点用主色，终点混白提亮，形成参考图那种由实到虚的光感。
    val brush = Brush.horizontalGradient(
        listOf(
            c.accent.copy(alpha = if (enabled) 1f else 0.35f),
            c.accent.copy(alpha = if (enabled) 0.62f else 0.22f),
            Color.White.copy(alpha = if (enabled) 0.72f else 0.20f)
        )
    )
    Row(
        modifier
            .fillMaxWidth()
            .height(52.dp)
            .clip(RoundedCornerShape(50))
            .background(brush)
            .clickable(enabled = enabled) { onClick() },
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        val fg = if (enabled) Color(0xFF2A211C) else c.dim
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(text, color = fg, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}

/**
 * 大圆角信息卡：统一 22dp 圆角 + 卡片底色，避免各页面圆角混乱（12/14/16 混用）。
 */
@Composable
internal fun EggCard(
    modifier: Modifier = Modifier,
    padding: androidx.compose.ui.unit.Dp = 16.dp,
    content: @Composable ColumnScope.() -> Unit
) {
    val c = LocalEggColors.current
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(c.card)
            .padding(padding),
        content = content
    )
}

/**
 * 应用图标：36dp 圆角，加载失败时回落为名称首字的色块占位。
 * 调用方保证 icon 可能为 null（系统限制/资源损坏）。
 */
@Composable
internal fun AppIcon(icon: androidx.compose.ui.graphics.ImageBitmap?, fallbackText: String) {
    val c = LocalEggColors.current  // 当前主题配色
    if (icon != null) {
        // 性能：实测 graphicsLayer{shape,clip} 反而让 DrawStart->FrameCompleted
        // 从 5.08ms 升到 6~12ms（每帧要重建离屏层并裁剪）。36dp 小图标用
        // Modifier.clip() 的代价远小于离屏层，已回退。
        Image(
            bitmap = icon,
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(9.dp))
        )
    } else {
        Box(
            Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(c.accent.copy(alpha = 0.20f)),
            contentAlignment = Alignment.Center
        ) {
            Text(
                fallbackText.take(1).uppercase(),
                color = c.fg,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold
            )
        }
    }
}
@Composable
internal fun RowBox(mod: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val c = LocalEggColors.current  // 当前主题配色
    Column(
        mod.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
            .background(c.card, RoundedCornerShape(12.dp)).padding(14.dp),
        content = content
    )
}

@Composable
private fun levelColor(l: RiskLevel): Color {
    val c = LocalEggColors.current
    return when (l) {
        RiskLevel.HIGH -> c.red
        RiskLevel.MEDIUM -> c.orange
        RiskLevel.LOW -> c.green
    }
}

@Composable
internal fun Badge(text: String, color: Color) {
    val c = LocalEggColors.current  // 当前主题配色
    Box(
        Modifier.background(color.copy(alpha = 0.16f), RoundedCornerShape(6.dp))
            .padding(horizontal = 7.dp, vertical = 2.dp)
    ) { Text(text, color = color, fontSize = 10.sp) }
}

/* ============================ 一、权限列表 ============================ */

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun PermsScreen(act: MainActivity, refreshTick: Int = 0) {
    val c = LocalEggColors.current  // 当前主题配色
    var loading by remember { mutableStateOf(true) }
    var perms by remember { mutableStateOf<List<PermType>>(emptyList()) }
    var query by remember { mutableStateOf("") }
    var onlyDangerous by remember { mutableStateOf(false) }
    // 折叠状态：默认全部收起，点击大类标题展开细支
    var expanded by remember { mutableStateOf(setOf<String>()) }
    var detail by remember { mutableStateOf<PermType?>(null) }
    var category by remember { mutableStateOf<String?>(null) }
    var opDetail by remember { mutableStateOf<PermRepo.OpOnlyEntry?>(null) }
    var clipExpanded by remember { mutableStateOf(true) }
    // 全局保护分区（v2.0.5）：一键禁止全机打电话/发短信
    var globalExpanded by remember { mutableStateOf(true) }
    var globalBusy by remember { mutableStateOf<String?>(null) }
    var globalDenied by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    var globalProg by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var globalMsg by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(refreshTick) {
        // refreshTick > 0 表示用户主动点了「刷新数据」，此时必须绕开 TTL 缓存。
        // tick == 0 是首次进入，走缓存以保持启动速度。
        if (refreshTick > 0) loading = true
        perms = PermRepo.loadPermissionTypes(act, forceRefresh = refreshTick > 0)
        loading = false
    }
    if (loading) { Loading("由于手机内部权限过多，正在努力加载…"); return }

    val filtered = remember(perms, onlyDangerous, query) {
        perms.filter {
            (!onlyDangerous || it.isDangerous) &&
                (query.isBlank() || it.label.contains(query, true) || it.name.contains(query, true))
        }
    }
    // 性能：groupBy + 排序 + orderIndex 建表，原本每次重组都全量重跑
    // （3309 项重新分组、重新建 Map）。这里按 perms 变化缓存。
    val grouped = remember(filtered) { filtered.groupBy { it.group } }
    val groups = remember(grouped) {
        val orderIndex = PermGroups.ORDER.withIndex().associate { (i, n) -> n to i }
        grouped.keys.sortedWith(compareBy({ orderIndex[it] ?: 999 }, { it }))
    }
    // 性能：每个大类的危险项计数原本在 for 循环里对 GroupHeader 即时计算
    // list.count { it.isDangerous }，滚动触发的任何重组都会重算。这里预先算好。
    val dangerCounts = remember(grouped) {
        grouped.mapValues { (_, list) -> list.count { it.isDangerous } }
    }
    // 搜索时自动展开命中的大类，方便直接看到结果
    val searching = query.isNotBlank()

    Column {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            placeholder = { Text("搜索权限名称", fontSize = 13.sp) },
            singleLine = true,
            leadingIcon = { Icon(Icons.Filled.Search, null, tint = c.dim) }
        )
        Row(
            Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilterChip(
                selected = onlyDangerous,
                onClick = { onlyDangerous = !onlyDangerous },
                label = { Text("只看危险权限", fontSize = 11.sp) }
            )
            Spacer(Modifier.width(12.dp))
            Text("${groups.size} 个大类 / ${filtered.size} 项", color = c.dim, fontSize = 11.sp)
            Spacer(Modifier.weight(1f))
            TextButton(
                onClick = {
                    expanded = if (expanded.size == groups.size) emptySet() else groups.toSet()
                },
                contentPadding = PaddingValues(horizontal = 8.dp)
            ) {
                Text(
                    if (expanded.size == groups.size) "全部收起" else "全部展开",
                    color = c.accent, fontSize = 11.sp
                )
            }
        }

        LazyColumn(Modifier.fillMaxSize()) {
            // ---- 全局保护（v2.0.5）：不针对单个应用，一键禁止全机打电话/发短信 ----
            if (!searching) {
                stickyHeader(key = "h_global") {
                    GroupHeader(
                        title = "全局保护",
                        count = PermRepo.GlobalBlock.OPS.size,
                        dangerCount = PermRepo.GlobalBlock.OPS.count { globalDenied[it.op] == true },
                        expanded = globalExpanded,
                        onToggle = { globalExpanded = !globalExpanded },
                        onManage = {}
                    )
                }
                if (globalExpanded) {
                    items(PermRepo.GlobalBlock.OPS, key = { "g_" + it.op }, contentType = { "glob" }) { g ->
                        GlobalRow(
                            act = act,
                            g = g,
                            denied = globalDenied[g.op] == true,
                            busy = globalBusy == g.op,
                            onToggle = {
                                val target = globalDenied[g.op] != true
                                globalBusy = g.op
                                globalProg = 0 to 0
                                act.runBlockingGlobalToggle(
                                    g, target,
                                    onProgress = { d, t -> globalProg = d to t }
                                ) { ok, done, fails ->
                                    globalBusy = null
                                    globalProg = null
                                    if (ok) {
                                        globalDenied = globalDenied.toMutableMap().also { it[g.op] = target }
                                        globalMsg = if (target) "已全局禁止" + g.title + "（" + done + " 个应用）"
                                        else "已全局恢复" + g.title + "（" + done + " 个应用）"
                                    } else {
                                        globalMsg = "部分失败：" + fails.size + " 个包未生效"
                                    }
                                }
                            }
                        )
                    }
                    val pr = globalProg
                    if (globalBusy != null && pr != null) {
                        item(key = "g_prog") {
                            Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                                Text(
                                    "正在处理 " + pr.first + "/" + pr.second + " 个应用…",
                                    color = c.dim, fontSize = 11.sp
                                )
                            }
                        }
                    }
                    globalMsg?.let { m ->
                        item(key = "g_msg") {
                            Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                                Text(m, color = c.accent, fontSize = 11.sp)
                            }
                        }
                    }
                }
            }


            // 吸顶标题：某个大类展开后，其标题行会钉在列表顶部；
// 直到下一个大类的标题把它顶上去为止。这样即便展开 200 项，
// 用户也知道自己正滑动在哪个大类里，且随时能点标题收起。
// 特殊分组：剪贴板（AppOps op-only，系统设置中不可见）
            if (!searching || PermRepo.OP_ONLY_ENTRIES.any { it.title.contains(query) || it.subtitle.contains(query) }) {
                stickyHeader(key = "h_clipboard") {
                    GroupHeader(
                        title = "剪贴板",
                        count = PermRepo.OP_ONLY_ENTRIES.size,
                        dangerCount = PermRepo.OP_ONLY_ENTRIES.size,
                        expanded = clipExpanded,
                        onToggle = { clipExpanded = !clipExpanded },
                        onManage = {}   // 无独立管理页，点条目的「管理应用」即可
                    )
                }
                if (clipExpanded) {
                    items(
                        PermRepo.OP_ONLY_ENTRIES,
                        key = { "op_" + it.op },
                        contentType = { "op" }
                    ) { e ->
                        RowBox(Modifier.clickable { opDetail = e }) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    e.title, color = c.fg, fontSize = 14.sp,
                                    modifier = Modifier.weight(1f)
                                )
                                Badge("AppOps", c.accent)
                            }
                            Spacer(Modifier.height(3.dp))
                            Text(
                                e.subtitle, color = c.dim, fontSize = 11.sp,
                                maxLines = 1, overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
            for (group in groups) {
                val list = grouped[group].orEmpty()
                val isOpen = searching || expanded.contains(group)
                stickyHeader(key = "h_$group") {
                    GroupHeader(
                        title = PermZh.groupName(group),
                        count = list.size,
                        dangerCount = dangerCounts[group] ?: 0,
                        expanded = isOpen,
                        onToggle = {
                            expanded = if (expanded.contains(group)) expanded - group
                            else expanded + group
                        },
                        onManage = { category = group }
                    )
                }
                if (isOpen) {
                    items(list, key = { "p_" + group + "_" + it.name }, contentType = { "perm" }) { p ->
                        RowBox(Modifier.clickable { detail = p }) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    p.label, color = c.fg, fontSize = 14.sp,
                                    modifier = Modifier.weight(1f)
                                )
                                if (p.isDangerous) Badge("危险", c.red) else Badge("普通", c.dim)
                            }
                            Spacer(Modifier.height(3.dp))
                            Text(
                                p.desc, color = c.dim, fontSize = 11.sp,
                                maxLines = 1, overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(16.dp)) }
        }
    }

    detail?.let { p ->
        PermDetailDialog(act = act, p = p, onDismiss = { detail = null })
    }
    opDetail?.let { e ->
        PermDetailDialog(
            act = act,
            p = CLIPBOARD_STUB_PERM,
            onDismiss = { opDetail = null },
            opEntry = e
        )
    }
    category?.let { g ->
        CategoryScreen(
            act = act,
            group = g,
            perms = grouped[g].orEmpty(),
            onClose = { category = null }
        )
    }
            }

/** 全局保护分区里的单项：标题 + 说明 + 一个一键禁止/恢复按钮。 */
@Composable
private fun GlobalRow(
    act: MainActivity,
    g: PermRepo.GlobalOp,
    denied: Boolean,
    busy: Boolean,
    onToggle: () -> Unit
) {
    val c = LocalEggColors.current
    RowBox {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(g.title, color = c.fg, fontSize = 14.sp, modifier = Modifier.weight(1f))
            Badge(
                if (denied) "已全局禁止" else "全局允许",
                if (denied) c.red else c.dim
            )
        }
        Spacer(Modifier.height(3.dp))
        Text(g.subtitle, color = c.dim, fontSize = 11.sp)
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(g.hint, color = c.dim, fontSize = 10.sp, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(8.dp))
            Text(
                when {
                    busy -> "处理中…"
                    denied -> "恢复"
                    else -> "全局禁止"
                },
                color = if (busy) c.dim else if (denied) c.accent else c.red,
                fontSize = 12.sp,
                modifier = Modifier.clickable(enabled = !busy) { onToggle() }
            )
        }
    }
}

/** 权限大类标题行：左侧文字点击=折叠/展开，右侧「管理」按钮进入大类内逐应用开关。 */
@Composable
private fun GroupHeader(
    title: String,
    count: Int,
    dangerCount: Int,
    expanded: Boolean,
    onToggle: () -> Unit,
    onManage: () -> Unit
) {
    val c = LocalEggColors.current  // 当前主题配色
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
            .background(c.card, RoundedCornerShape(12.dp))
            .clickable { onToggle() }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
            contentDescription = if (expanded) "收起" else "展开",
            tint = c.accent,
            modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = c.fg, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(2.dp))
            Text(
                "${count} 项权限" + if (dangerCount > 0) " · ${dangerCount} 项危险" else "",
                color = c.dim, fontSize = 11.sp
            )
        }
        TextButton(
            onClick = onManage,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
        ) {
            Text("管理应用", color = c.accent, fontSize = 12.sp)
        }
    }
}

@Composable
private fun CategoryScreen(
    act: MainActivity,
    group: String,
    perms: List<PermType>,
    onClose: () -> Unit
) {
    val c = LocalEggColors.current  // 当前主题配色
    var loading by remember { mutableStateOf(true) }
    // app -> 已持有的该类权限集合
    var matrix by remember { mutableStateOf<Map<String, Set<String>>>(emptyMap()) }
    // 声明了该类权限的全部应用（含未授权）
    var declApps by remember { mutableStateOf<List<DeclApp>>(emptyList()) }
    // 展开查看细则的应用
    var openPkg by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    val permNames = remember(perms) { perms.map { it.name }.toSet() }
    suspend fun reload() {
        loading = true
        PermRepo.invalidateBulkCache()
        val names = perms.map { it.name }
        // 两个数据源耗时差异很大，必须都算完再一次性提交，否则会先渲染出「0 个持有 + 空列表」的中间态。
        val pair = withContext(Dispatchers.IO) {
            val d = runCatching { PermRepo.declaringApps(act, names) }.getOrDefault(emptyList())
            val m = runCatching { PermRepo.appPermMatrix(names) }.getOrDefault(emptyMap<String, Set<String>>())
            d to m
        }
        declApps = pair.first
        matrix = pair.second
        loading = false
    }
    LaunchedEffect(group) { reload() }
    val rows = remember(declApps, matrix, query) {
        val byPkg = declApps.associateBy { it.packageName }
        // 先列出声明了权限的应用，再补上“实际持有但没有声明记录”的应用
        val base = declApps.map { it }
        val extra = matrix.keys.filter { it !in byPkg }.map { pkg ->
            val lbl = runCatching { PermRepo.labelFor(act, pkg) }
                .getOrDefault("").takeIf { it.isNotBlank() && it != pkg } ?: pkg
            DeclApp(pkg, lbl, false, matrix[pkg] ?: emptySet())
        }
        val all = (base + extra).sortedWith(
            compareByDescending<DeclApp> { (matrix[it.packageName] ?: emptySet()).isNotEmpty() }
                .thenBy { it.label.lowercase() }
        )
        if (query.isBlank()) all else all.filter {
            it.label.contains(query, true) || it.packageName.contains(query, true)
        }
    }
    val holdingCount = matrix.count { it.value.isNotEmpty() }
    AlertDialog(
        onDismissRequest = onClose,
        containerColor = c.card,
        title = {
            Column {
                Text(PermZh.groupName(group), color = c.fg, fontSize = 16.sp)
                Spacer(Modifier.height(2.dp))
                Text(
                    "${perms.size} 项权限 · $holdingCount 个应用持有 · ${rows.size} 个应用声明",
                    color = c.dim, fontSize = 11.sp
                )
            }
        },
        text = {
            Column(Modifier.heightIn(max = 480.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("搜索应用", fontSize = 12.sp) },
                    singleLine = true,
                    leadingIcon = { Icon(Icons.Filled.Search, null, tint = c.dim, modifier = Modifier.size(18.dp)) }
                )
                Spacer(Modifier.height(8.dp))
                if (loading) {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 20.dp),
                        horizontalArrangement = Arrangement.Center
                    ) {
                        CircularProgressIndicator(Modifier.size(20.dp), color = c.accent, strokeWidth = 2.dp)
                    }
                } else if (rows.isEmpty()) {
                    Text(
                        "没有应用声明该大类下的权限",
                        color = c.dim, fontSize = 12.sp,
                        modifier = Modifier.padding(vertical = 14.dp)
                    )
                } else {
                    LazyColumn(Modifier.weight(1f, fill = false)) {
                        items(rows, key = { it.packageName }) { app ->
                            val pkg = app.packageName
                            val held = matrix[pkg] ?: emptySet()
                            val open = openPkg == pkg
                            Column(
                                Modifier.fillMaxWidth()
                                    .padding(vertical = 3.dp)
                                    .background(Color(0xFF26282F), RoundedCornerShape(10.dp))
                                    .clickable { openPkg = if (open) null else pkg }
                                    .padding(horizontal = 10.dp, vertical = 8.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            app.label, color = c.fg, fontSize = 13.sp,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis
                                        )
                                        Spacer(Modifier.height(1.dp))
                                        Text(
                                            pkg, color = c.dim, fontSize = 9.sp,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Text(
                                        if (held.isEmpty()) "未授予" else "已授予 ${held.size} 项",
                                        color = if (held.isEmpty()) c.dim else c.orange,
                                        fontSize = 10.sp
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Icon(
                                        if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                                        contentDescription = null, tint = c.dim,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                                if (open) {
                                    Spacer(Modifier.height(6.dp))
                                    HorizontalDivider(color = Color(0xFF33353D))
                                    Spacer(Modifier.height(6.dp))
                                    val mine = if (app.declared.isNotEmpty()) app.declared else permNames
                                    mine.sortedBy { PermZh.permName(it) }.forEach { pn ->
                                        val label = PermZh.permName(pn)
                                        val isOn = pn in held
                                        Row(
                                            Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                label, color = Color(0xFFC9CDD6), fontSize = 11.sp,
                                                modifier = Modifier.weight(1f)
                                            )
                                            Switch(
                                                checked = isOn,
                                                onCheckedChange = { on ->
                                                    if (on == isOn) return@Switch
                                                    act.lifecycleScope.launch {
                                                        val ok = withContext(Dispatchers.IO) {
                                                            if (on) PermRepo.grantSmart(pkg, pn)
                                                            else PermRepo.revokeSmart(pkg, pn)
                                                        }
                                                        if (ok) {
                                                            matrix = matrix.toMutableMap().also { m ->
                                                                val cur = (m[pkg] ?: emptySet()).toMutableSet()
                                                                if (on) cur.add(pn) else cur.remove(pn)
                                                                if (cur.isEmpty()) m.remove(pkg) else m[pkg] = cur
                                                            }
                                                            act.toast((if (on) "已授权 " else "已撤销 ") + label)
                                                        } else {
                                                            act.toast((if (on) "授权失败：" else "撤销失败：") + label)
                                                        }
                                                        PermRepo.invalidateBulkCache()
                                                    }
                                                },
                                                modifier = Modifier.scale(0.75f)
                                            )
                                        }
                                    }
                                    Spacer(Modifier.height(4.dp))
                                    TextButton(
                                        onClick = {
                                            act.lifecycleScope.launch {
                                                var n = 0
                                                val todo = held.toList()
                                                withContext(Dispatchers.IO) {
                                                    todo.forEach { pn ->
                                                        if (PermRepo.revokeSmart(pkg, pn)) n++
                                                    }
                                                }
                                                matrix = matrix.toMutableMap().also { it.remove(pkg) }
                                                PermRepo.invalidateBulkCache()
                                                act.toast("已关闭 $n 项")
                                            }
                                        },
                                        enabled = held.isNotEmpty(),
                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                                    ) {
                                        Text(
                                            "关闭该类全部权限",
                                            color = if (held.isEmpty()) c.dim else c.red,
                                            fontSize = 11.sp
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onClose) { Text("关闭", color = c.accent) }
        }
    )
}

/** 单个权限详情：说明 + 持有应用列表 + 勾选批量撤销（二次确认 + 结果明细）。 */
/** op-only 条目的占位 PermType（字段全被 opEntry 分支遮蔽，仅为满足签名） */
private val CLIPBOARD_STUB_PERM = PermType(
    name = "android.permission.READ_CLIPBOARD",
    label = "剪贴板",
    group = "剪贴板",
    desc = "剪贴板读写（AppOps 级管控）",
    isDangerous = false,
    isRuntime = false
)

@Composable
private fun PermDetailDialog(
    act: MainActivity,
    p: PermType,
    onDismiss: () -> Unit,
    opEntry: PermRepo.OpOnlyEntry? = null
) {
    val c = LocalEggColors.current  // 当前主题配色
    var loading by remember { mutableStateOf(true) }
    var holders by remember { mutableStateOf<List<String>>(emptyList()) }
    var labels by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var busy by remember { mutableStateOf(false) }

    // —— 批量撤销相关状态 ——
    // 勾选集合：默认勾选非系统应用，系统应用展示但默认不勾（撤销后往往静默失效，用户难以关联）
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var sysPkgs by remember { mutableStateOf<Set<String>>(emptySet()) }
    // 二次确认视图开关
    var confirming by remember { mutableStateOf(false) }
    // 执行结果明细：成功数 / 失败包名列表
    var resultOk by remember { mutableStateOf<Int?>(null) }
    var failedPkgs by remember { mutableStateOf<List<String>>(emptyList()) }

    suspend fun load() {
        loading = true
        val r = withContext(Dispatchers.IO) {
            // op-only 条目没有 runtime 权限，不能走 appStatesForPerm，
            // 直接问 appops 谁当前被 allow。
            val pkgs = if (opEntry != null) {
                runCatching { PermRepo.opAllowHolders(opEntry.op) }.getOrDefault(emptyList())
            } else {
                runCatching { PermRepo.appStatesForPerm(p.name, emptyList()) }
                    .getOrDefault(emptyList())
                    .filter { it.second }
                    .map { it.first }
            }
            // 先用权限声明方的标签打底，再用全量 labelMap 兜底；
            // 只靠 declaringApps 的话，未在 manifest 声明但通过 appops 持有权限的包
            // 不在结果里，界面就会退回成裸包名。
            val declared = runCatching {
                PermRepo.declaringApps(act, listOf(p.name))
                    .associate { it.packageName to it.label }
            }.getOrDefault(emptyMap<String, String>())
            val all = runCatching { PermRepo.labelMap(act) }
                .getOrDefault(emptyMap<String, String>())
            val map = LinkedHashMap<String, String>(all + declared)
            // 逐包兜底：有些包在 User 0 上 installed=false（只在分身/隐私空间装过，
            // 或卸载后残留数据），getInstalledPackages 看不到它们，但权限记录还在。
            // 这些包必须走 labelFor 单独解析，否则主标题会退回成裸包名。
            pkgs.forEach { pkg ->
                // 值等于包名也算无效，必须重新解析（未在 User 0 安装的包会走到这里）
                val cur = map[pkg]
                if (cur.isNullOrBlank() || cur == pkg) map[pkg] = PermRepo.labelFor(act, pkg)
            }
            // 在 IO 线程批量判定系统应用，避免主线程反复 getApplicationInfo
            val sys = pkgs.filter { PermRepo.isSystemPkg(act, it) }.toSet()
            Triple(pkgs, map, sys)
        }
        holders = r.first
        labels = r.second
        sysPkgs = r.third
        // 默认勾选：全部持有者里排除系统应用
        selected = holders.filterNot { it in sysPkgs }.toSet()
        loading = false
    }

    LaunchedEffect(opEntry?.op ?: p.name) { load() }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        containerColor = c.card,
        title = {
            Text(
                if (confirming) "if (opEntry != null) \"确认禁止？\" else \"确认撤销？\"" else (opEntry?.title ?: p.label),
                color = c.fg, fontSize = 16.sp
            )
        },
        text = {
            Column(Modifier.heightIn(max = 420.dp)) {
                if (confirming) {
                    // ——— 二次确认视图 ———
                    if (opEntry == null) {
                        Text(p.name, color = c.accent, fontSize = 10.sp)
                        Spacer(Modifier.height(10.dp))
                    }
                    Text(
                        if (opEntry != null)
                            "将对 ${selected.size} 个应用禁止「${opEntry.title}」，立即生效。注意：该项不受系统设置管理，只能回到本应用解除。"
                        else
                            "将对 ${selected.size} 个应用撤销「${p.label}」，此操作会立即生效，可在系统设置中重新授予。",
                        color = Color(0xFFC9CDD6), fontSize = 12.sp
                    )
                    Spacer(Modifier.height(10.dp))
                    Box(
                        Modifier.fillMaxWidth()
                            .background(Color(0x22FF5252), RoundedCornerShape(8.dp))
                            .padding(10.dp)
                    ) {
                        Text(
                            if (opEntry != null) "该项为 AppOps 级管控，禁止后应用将无法读取剪贴板；输入法需要此权限才能粘贴，请勿禁止输入法。" else "若其中有正在使用的应用（如相机、录音、导航），功能会立刻失效。",
                            color = c.red, fontSize = 11.sp
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    Text(if (opEntry != null) "即将禁止（${selected.size}）" else "即将撤销（${selected.size}）", color = c.dim, fontSize = 11.sp)
                    Spacer(Modifier.height(6.dp))
                    LazyColumn(Modifier.weight(1f, fill = false)) {
                        items(selected.toList().sortedBy { labels[it] ?: it }, key = { it }) { pkg ->
                            Text(
                                labels[pkg]?.takeIf { it.isNotBlank() } ?: pkg,
                                color = Color(0xFFC9CDD6), fontSize = 12.sp,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(vertical = 2.dp)
                            )
                        }
                    }
                } else {
                    // ——— 常规 + 勾选视图 ———
                    if (opEntry == null) {
                        Text(p.name, color = c.accent, fontSize = 10.sp)
                        Spacer(Modifier.height(8.dp))
                        Text(p.desc, color = Color(0xFFC9CDD6), fontSize = 12.sp)
                        Spacer(Modifier.height(10.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (p.isDangerous) Badge("危险权限", c.red)
                            Spacer(Modifier.width(6.dp))
                            if (p.isRuntime) Badge("运行时授权", c.accent)
                            Spacer(Modifier.width(6.dp))
                            Text("权限组：${p.group}", color = c.dim, fontSize = 10.sp)
                        }
                    } else {
                        // op-only：没有 runtime 权限，不能显示权限名/危险度，
                        // 改为展示 AppOps 名称与说明，并显式告知系统设置里看不到
                        Text(
                            "AppOps · ${opEntry.op}",
                            color = c.accent, fontSize = 10.sp
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(opEntry.subtitle, color = Color(0xFFC9CDD6), fontSize = 12.sp)
                        Spacer(Modifier.height(10.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Badge("AppOps 管控", c.accent)
                            Spacer(Modifier.width(6.dp))
                            Text("系统设置中不可见", color = c.dim, fontSize = 10.sp)
                        }
                    }
                    opEntry?.warn?.let { w ->
                        Spacer(Modifier.height(10.dp))
                        Box(
                            Modifier.fillMaxWidth()
                                .background(Color(0x22FFB020), RoundedCornerShape(8.dp))
                                .padding(10.dp)
                        ) {
                            Text(w, color = Color(0xFFFFB020), fontSize = 11.sp)
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    HorizontalDivider(color = Color(0xFF2B2D34))
                    Spacer(Modifier.height(8.dp))

                    // 执行结果明细（存在则显示，成功/失败都回看）
                    resultOk?.let { ok ->
                        Box(
                            Modifier.fillMaxWidth()
                                .background(
                                    if (failedPkgs.isEmpty()) Color(0x2234C759) else Color(0x22FFB020),
                                    RoundedCornerShape(8.dp)
                                )
                                .padding(10.dp)
                        ) {
                            Column {
                                Text(
                                    "上次执行：成功 $ok 个" +
                                        if (failedPkgs.isEmpty()) "，全部成功 ✓"
                                        else "，失败 ${failedPkgs.size} 个",
                                    color = if (failedPkgs.isEmpty()) Color(0xFF34C759) else Color(0xFFFFB020),
                                    fontSize = 11.sp
                                )
                                if (failedPkgs.isNotEmpty()) {
                                    Spacer(Modifier.height(4.dp))
                                    failedPkgs.forEach { fp ->
                                        Text(
                                            "✗ " + (labels[fp]?.takeIf { it.isNotBlank() } ?: fp),
                                            color = c.red, fontSize = 10.sp, maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        "失败常见原因：该包已被卸载、权限由系统策略强制持有，或需 Root/Shizuku 通道。",
                                        color = c.dim, fontSize = 10.sp
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("已授权应用（${holders.size}）", color = c.dim, fontSize = 11.sp)
                        Spacer(Modifier.weight(1f))
                        if (holders.isNotEmpty()) {
                            Text(
                                "已选 ${selected.size}",
                                color = c.accent, fontSize = 11.sp
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    if (loading) {
                        CircularProgressIndicator(Modifier.size(18.dp), color = c.accent, strokeWidth = 2.dp)
                    } else if (holders.isEmpty()) {
                        Text("暂未检测到持有该权限的应用", color = c.dim, fontSize = 11.sp)
                    } else {
                        LazyColumn(Modifier.weight(1f, fill = false)) {
                            items(holders, key = { it }) { pkg ->
                                val isSys = pkg in sysPkgs
                                val checked = pkg in selected
                                Row(
                                    Modifier.fillMaxWidth()
                                        .clickable(enabled = !busy) {
                                            selected = if (checked) selected - pkg else selected + pkg
                                        }
                                        .padding(vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Checkbox(
                                        checked = checked,
                                        onCheckedChange = { on ->
                                            selected = if (on) selected + pkg else selected - pkg
                                        },
                                        enabled = !busy,
                                        modifier = Modifier.size(22.dp)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            labels[pkg]?.takeIf { it.isNotBlank() } ?: pkg,
                                            color = if (checked) Color(0xFFC9CDD6) else c.dim,
                                            fontSize = 12.sp,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            pkg, color = c.dim, fontSize = 9.sp,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    if (isSys) Badge("系统", c.dim)
                                }
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        Button(
                            onClick = {
                                if (selected.isEmpty()) {
                                    act.toast("请至少勾选一个应用")
                                } else {
                                    confirming = true
                                }
                            },
                            enabled = !busy && selected.isNotEmpty(),
                            colors = ButtonDefaults.buttonColors(containerColor = c.red),
                            modifier = Modifier.fillMaxWidth(),
                            contentPadding = PaddingValues(vertical = 8.dp)
                        ) {
                            Text(
                                if (opEntry != null)
                                    if (selected.size == holders.size) "禁止全部（${selected.size}）"
                                    else "禁止所选（${selected.size}）"
                                else
                                    if (selected.size == holders.size) "撤销全部（${selected.size}）"
                                    else "撤销所选（${selected.size}）",
                                fontSize = 12.sp
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (confirming) {
                TextButton(
                    onClick = {
                        val target = selected.toList()
                        act.lifecycleScope.launch {
                            busy = true
                            var ok = 0
                            val failed = ArrayList<String>()
                            withContext(Dispatchers.IO) {
                                if (opEntry != null) {
                                    // op-only：只写 appops，绝不碰 runtime 权限
                                    val (okList, badList) = PermRepo.blockOpAll(target, opEntry.op)
                                    ok = okList.size
                                    badList.forEach { (pkg, _) -> failed.add(pkg) }
                                } else {
                                    target.forEach { pkg ->
                                        if (PermRepo.revokeSmart(pkg, p.name)) ok++ else failed.add(pkg)
                                    }
                                }
                            }
                            PermRepo.invalidateBulkCache()
                            busy = false
                            confirming = false
                            resultOk = ok
                            failedPkgs = failed
                            act.toast(
                                if (opEntry != null)
                                    if (failed.isEmpty()) "已禁止 $ok 个应用${opEntry.title}"
                                    else "禁止完成：成功 $ok，失败 ${failed.size}"
                                else
                                    if (failed.isEmpty()) "已撤销 $ok 个应用的该权限"
                                    else "撤销完成：成功 $ok，失败 ${failed.size}"
                            )
                            load()
                        }
                    },
                    enabled = !busy
                ) {
                    if (busy) {
                        CircularProgressIndicator(Modifier.size(14.dp), color = c.red, strokeWidth = 2.dp)
                    } else {
                        Text(if (opEntry != null) "确认禁止" else "确认撤销", color = c.red)
                    }
                }
            } else {
                TextButton(onClick = onDismiss) { Text("关闭", color = c.accent) }
            }
        },
        dismissButton = {
            if (confirming) {
                TextButton(onClick = { confirming = false }, enabled = !busy) {
                    Text("取消", color = c.dim)
                }
            }
        }
    )
}

/* ======================== 一·五、联网管理 ======================== */
/**
 * WiFi 联网管理。
 *
 * 只承载「禁止指定应用联网」单一能力（WiFi 密码相关功能已按需求砍掉）。
 * 底层走 connectivity 服务的 uid 防火墙链 9，详见 NetGuard。
 */
@Composable
private fun NetCtlScreen(act: MainActivity, refreshTick: Int = 0) {
    val c = LocalEggColors.current
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(true) }
    var apps by remember { mutableStateOf<List<AppItem>>(emptyList()) }
    var blocked by remember { mutableStateOf<Set<String>>(emptySet()) }
    var query by remember { mutableStateOf("") }
    var showSystem by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf<String?>(null) }
    var picking by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var vpn by remember { mutableStateOf<String?>(null) }

    suspend fun refreshStatus() {
        vpn = NetGuard.vpnNotice(act)
        status = runCatching { NetGuard.snapshot(act) }.getOrDefault("状态未知")
    }

    LaunchedEffect(refreshTick) {
        val force = refreshTick > 0
        if (force) loading = true
        blocked = NetGuard.blockedPackages(act)
        if (!force) {
            val cached = PermRepo.loadAppsCached(act)
            if (cached != null) {
                apps = cached
                loading = false
            }
        }
        val fresh = PermRepo.loadApps(act, forceRefresh = force)
        if (fresh !== apps) apps = fresh
        loading = false
        refreshStatus()
    }

    if (loading) { Loading("正在读取应用列表…"); return }

    // 已管控应用（按 block 记录反查 label）
    val blockedItems = apps.filter { blocked.contains(it.packageName) }
    val candidates = apps.filter {
        !blocked.contains(it.packageName) &&
            (showSystem || !it.isSystem) &&
            (query.isBlank() || it.label.contains(query, true) || it.packageName.contains(query, true))
    }

    fun toggle(pkg: String, toBlock: Boolean) {
        if (busy != null) return
        busy = pkg
        scope.launch {
            val err = withContext(Dispatchers.IO) {
                if (toBlock) NetGuard.block(act, pkg) else NetGuard.unblock(act, pkg)
            }
            busy = null
            if (err == null) {
                blocked = NetGuard.blockedPackages(act)
                act.toast(if (toBlock) "已禁止联网" else "已允许联网")
                refreshStatus()
            } else {
                act.toast(err)
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        // ---- 状态条 ----
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(status, fontSize = 12.sp, color = c.fg)
                Text(
                    "禁止联网依赖 Shizuku 通道；规则在应用重启后自动重建",
                    fontSize = 10.sp, color = c.dim
                )
            }
        }

        // ---- VPN 提示 ----
        if (vpn != null) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(c.orange.copy(alpha = 0.12f))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Filled.Warning, null, tint = c.orange)
                Spacer(Modifier.width(8.dp))
                Text(vpn!!, fontSize = 11.sp, color = c.orange, modifier = Modifier.weight(1f))
            }
        }

        // ---- 顶部操作 ----
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
                onClick = { picking = !picking },
                enabled = busy == null,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                modifier = Modifier.height(34.dp)
            ) {
                Icon(Icons.Filled.Add, null, tint = c.bg, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(if (picking) "收起" else "添加应用", fontSize = 12.sp, color = c.bg)
            }
            Spacer(Modifier.width(8.dp))
            if (blockedItems.isNotEmpty()) {
                OutlinedButton(
                    onClick = {
                        if (busy != null) return@OutlinedButton
                        busy = "all"
                        scope.launch {
                            val err = withContext(Dispatchers.IO) { NetGuard.releaseAll(act) }
                            busy = null
                            blocked = NetGuard.blockedPackages(act)
                            picking = false
                            act.toast(err ?: "已全部放行")
                            refreshStatus()
                        }
                    },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.height(34.dp)
                ) { Text("全部放行", fontSize = 12.sp, color = c.red) }
            }
        }

        // ---- 添加面板 ----
        if (picking) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                placeholder = { Text("搜索应用", fontSize = 13.sp) },
                singleLine = true,
                leadingIcon = { Icon(Icons.Filled.Search, null, tint = c.dim) }
            )
            Row(
                Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilterChip(
                    selected = showSystem,
                    onClick = { showSystem = !showSystem },
                    label = { Text("显示系统应用", fontSize = 11.sp) }
                )
            }
        }

        HorizontalDivider(color = c.divider)

        LazyColumn(Modifier.weight(1f)) {
            if (picking) {
                if (candidates.isEmpty()) {
                    item { Empty("没有匹配的应用") }
                } else {
                    items(candidates, key = { "c_" + it.packageName }) { app ->
                        NetCtlRow(
                            label = app.label,
                            pkg = app.packageName,
                            blocked = false,
                            busy = busy == app.packageName,
                            onToggle = { toggle(app.packageName, true) }
                        )
                    }
                }
            } else {
                if (blockedItems.isEmpty()) {
                    item { Empty("还没有被禁止联网的应用，点「添加应用」开始") }
                } else {
                    item {
                        Text(
                            "已禁止联网 · ${blockedItems.size} 个",
                            fontSize = 11.sp,
                            color = c.dim,
                            modifier = Modifier.padding(start = 16.dp, top = 10.dp, bottom = 4.dp)
                        )
                    }
                    items(blockedItems, key = { "b_" + it.packageName }) { app ->
                        NetCtlRow(
                            label = app.label,
                            pkg = app.packageName,
                            blocked = true,
                            busy = busy == app.packageName,
                            onToggle = { toggle(app.packageName, false) }
                        )
                    }
                }
            }
            item { Spacer(Modifier.height(20.dp)) }
        }
    }
}

/** 联网管理里的单行：应用名 + 包名 + 开关。 */
@Composable
private fun NetCtlRow(
    label: String,
    pkg: String,
    blocked: Boolean,
    busy: Boolean,
    onToggle: () -> Unit
) {
    val c = LocalEggColors.current
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, fontSize = 14.sp, color = c.fg, maxLines = 1)
            Text(pkg, fontSize = 10.sp, color = c.dim, maxLines = 1)
        }
        if (busy) {
            Text("处理中…", fontSize = 11.sp, color = c.orange)
        } else {
            Switch(
                checked = blocked,
                onCheckedChange = { onToggle() }
            )
        }
    }
}

/* ============================ 二、应用列表 ============================ */

@Composable
private fun AppsScreen(act: MainActivity, refreshTick: Int = 0) {
    val c = LocalEggColors.current  // 当前主题配色
    var loading by remember { mutableStateOf(true) }
    var apps by remember { mutableStateOf<List<AppItem>>(emptyList()) }
    var query by remember { mutableStateOf("") }
    var showSystem by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<AppItem?>(null) }
    var opsTarget by remember { mutableStateOf<AppItem?>(null) }

    LaunchedEffect(refreshTick) {
        // 先秒出缓存（切页回来的场景），再静默刷新一次拿最新安装列表；
        // 主动刷新（refreshTick > 0）时跳过缓存直读，并显示 loading 让用户看到反馈。
        val force = refreshTick > 0
        if (force) loading = true
        if (!force) {
            val cached = PermRepo.loadAppsCached(act)
            if (cached != null) {
                apps = cached
                loading = false
            }
        }
        val fresh = PermRepo.loadApps(act, forceRefresh = force)
        if (fresh !== apps) apps = fresh
        loading = false
    }

    if (loading) { Loading("正在读取应用列表…"); return }

    // 性能：过滤结果用 remember 缓存。旧写法在组合期直接 filter，
    // 滚动引发的任何重组都会重新遍历全表并分配新 List。
    val filtered = remember(apps, showSystem, query) {
        apps.filter {
            (showSystem || !it.isSystem) &&
                (query.isBlank() || it.label.contains(query, true) || it.packageName.contains(query, true))
        }
    }

    Column {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            placeholder = { Text("搜索应用", fontSize = 13.sp) },
            singleLine = true,
            leadingIcon = { Icon(Icons.Filled.Search, null, tint = c.dim) }
        )
        Row(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            FilterChip(
                selected = showSystem,
                onClick = { showSystem = !showSystem },
                label = { Text("包含系统应用", fontSize = 11.sp) }
            )
            Spacer(Modifier.width(12.dp))
            Text("共 ${filtered.size} 个", color = c.dim, fontSize = 11.sp)
        }
        LazyColumn(Modifier.fillMaxSize()) {
            // 性能：加稳定 key。无 key 时按位置复用，切换「包含系统应用」或搜索时
            // 会造成 item 错位与全量重组合，是滚动抖动的主要来源之一。
            items(filtered, key = { it.packageName }) { a ->
                RowBox(Modifier.clickable { selected = a }) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        AppIcon(a.icon, a.label)
                        Spacer(Modifier.width(10.dp))
                        Text(a.label, color = c.fg, fontSize = 14.sp, modifier = Modifier.weight(1f))
                        if (a.isSystem) Badge("系统", c.dim)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "操作权限",
                            color = c.accent,
                            fontSize = 10.sp,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(c.accent.copy(alpha = 0.14f))
                                .clickable { opsTarget = a }
                                .padding(horizontal = 7.dp, vertical = 3.dp)
                        )
                    }
                    Text(
                        a.packageName, color = c.dim, fontSize = 10.sp, maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = 46.dp)
                    )
                }
            }
            item { Spacer(Modifier.height(16.dp)) }
        }
    }

    selected?.let { a -> AppDetailSheet(act, a) { selected = null } }
    opsTarget?.let { a -> AppOpsDialog(act, a) { opsTarget = null } }
}

@Composable
private fun AppDetailSheet(act: MainActivity, app: AppItem, onDismiss: () -> Unit) {
    val c = LocalEggColors.current  // 当前主题配色
    var loading by remember { mutableStateOf(true) }
    var perms by remember { mutableStateOf<Set<String>>(emptySet()) }
    var diff by remember { mutableStateOf<PermDiff?>(null) }

    LaunchedEffect(app.packageName) {
        perms = PermRepo.grantedPermsOf(app.packageName)
        diff = PermRepo.diffAgainstSnapshot(act, app.packageName)
        loading = false
    }

    val sorted = perms.sortedBy { PermZh.permName(it) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = c.card,
        title = { Text(app.label, color = c.fg, fontSize = 16.sp) },
        text = {
            Column(Modifier.heightIn(max = 420.dp)) {
                Text(app.packageName, color = c.accent, fontSize = 10.sp)
                Spacer(Modifier.height(8.dp))
                // 冻结 / 解冻：把「我正看着这个应用」的上下文直接变成操作入口。
                // 冻结走 pm suspend / pm unsuspend，Shizuku(uid=2000 shell) 即可执行，
                // 不需要 Root —— 已真机实证。这里用 canSuspendCached() 只读缓存、
                // 绝不 fork，弹窗渲染不会被通道探测阻塞。
                FreezeAppRow(
                    pkg = app.packageName,
                    appLabel = app.label,
                    execOk = RootOps.canSuspendCached()
                )
                Spacer(Modifier.height(8.dp))
                diff?.let { d ->
                    if (d.added.isNotEmpty() || d.removed.isNotEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (d.added.isNotEmpty()) Badge("较上次 +${d.added.size}", c.orange)
                            Spacer(Modifier.width(6.dp))
                            if (d.removed.isNotEmpty()) Badge("较上次 -${d.removed.size}", c.green)
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                }
                Text("已授权权限（${sorted.size}）", color = c.dim, fontSize = 11.sp)
                if (loading) {
                    Spacer(Modifier.height(10.dp))
                    CircularProgressIndicator(Modifier.size(18.dp), color = c.accent, strokeWidth = 2.dp)
                } else if (sorted.isEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text("该应用没有检测到已授权权限", color = c.dim, fontSize = 11.sp)
                } else {
                    Spacer(Modifier.height(6.dp))
                    LazyColumn(Modifier.weight(1f)) {
                        items(sorted) { p ->
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(PermZh.permName(p), color = c.fg, fontSize = 12.sp)
                                    if (PermRepo.isDangerousName(p))
                                        Text("危险权限", color = c.red, fontSize = 9.sp)
                                }
                                TextButton(
                                    onClick = {
                                        kotlinx.coroutines.MainScope().launch {
                                            val ok = PermRepo.revokeSmart(app.packageName, p)
                                            act.toast(if (ok) "已撤销：${PermZh.permName(p)}" else "撤销失败或有保护")
                                            perms = PermRepo.grantedPermsOf(app.packageName)
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 6.dp)
                                ) { Text("撤销", color = c.red, fontSize = 11.sp) }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = { act.openAppInfo(app.packageName) }) { Text("系统详情", color = c.dim, fontSize = 12.sp) }
                TextButton(onClick = onDismiss) { Text("关闭", color = c.accent) }
            }
        }
    )
}

/* ============================ 二·五、应用 AppOps 全量面板 ============================ */
@Composable
private fun AppOpsDialog(act: MainActivity, app: AppItem, onDismiss: () -> Unit) {
    val c = LocalEggColors.current  // 当前主题配色
    var loading by remember { mutableStateOf(true) }
    var ops by remember { mutableStateOf<List<AppOpEntry>>(emptyList()) }
    var err by remember { mutableStateOf<String?>(null) }
    var onlyActive by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    suspend fun reload() {
        loading = true
        err = null
        runCatching { PermRepo.allOpsOf(app.packageName) }
            .onSuccess { ops = it }
            .onFailure { err = it.message ?: "读取失败" }
        loading = false
    }

    LaunchedEffect(app.packageName) { reload() }

    val shown = if (onlyActive) ops.filter { it.mode != "default" } else ops

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = c.card,
        title = {
            Column {
                Text(app.label + " · 操作权限", color = c.fg, fontSize = 16.sp)
                Text(
                    app.packageName,
                    color = c.accent,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        text = {
            Column(Modifier.height(460.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("共 ${ops.size} 项", color = c.dim, fontSize = 11.sp)
                    Spacer(Modifier.width(10.dp))
                    FilterChip(
                        selected = onlyActive,
                        onClick = { onlyActive = !onlyActive },
                        label = { Text("只看已设置", fontSize = 10.sp) }
                    )
                    Spacer(Modifier.weight(1f))
                    TextButton(
                        onClick = {
                            scope.launch {
                                val ok = PermRepo.resetOps(app.packageName)
                                act.toast(if (ok) "已重置为默认" else "重置失败")
                                reload()
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 6.dp)
                    ) { Text("重置全部", color = c.orange, fontSize = 11.sp) }
                }
                Spacer(Modifier.height(4.dp))
                if (loading) {
                    Box(Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(20.dp), color = c.accent, strokeWidth = 2.dp)
                    }
                } else if (err != null) {
                    Text("读取失败：$err", color = c.red, fontSize = 11.sp)
                } else if (shown.isEmpty()) {
                    Text("暂无可操作项", color = c.dim, fontSize = 11.sp)
                } else {
                    LazyColumn(Modifier.weight(1f)) {
                        items(shown, key = { (if (it.isUidMode) "u" else "p") + it.op }) { e ->
                            OpRow(
                                entry = e,
                                busy = busy == e.op,
                                onSet = { m ->
                                    scope.launch {
                                        busy = e.op
                                        val r = PermRepo.setOpModeVerified(app.packageName, e.op, m)
                                        busy = null
                                        when (r) {
                                            is OpSetResult.Ok -> act.toast("${e.label} → 已设为「${modeZh(m)}」")
                                            is OpSetResult.Rejected ->
                                                act.toast("${e.label} 在本机不可写（仍为「${modeZh(r.actual)}」）")
                                            is OpSetResult.Failed -> act.toast("操作失败：${r.reason}")
                                        }
                                        reload()
                                    }
                                }
                            )
                        }
                        item { Spacer(Modifier.height(8.dp)) }
                    }
                }
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = { scope.launch { reload() } }) { Text("刷新", color = c.dim, fontSize = 12.sp) }
                TextButton(onClick = onDismiss) { Text("关闭", color = c.accent) }
            }
        }
    )
}

private fun modeZh(m: String): String = when (m) {
    "allow" -> "允许"
    "foreground" -> "仅前台"
    "ignore" -> "忽略"
    "deny" -> "拒绝"
    "default" -> "默认"
    else -> m
}

@Composable
private fun modeColor(m: String): Color {
    val c = LocalEggColors.current
    return when (m) {
        "allow" -> c.green
        "foreground" -> c.accent
        "ignore", "deny" -> c.red
        else -> c.dim
    }
}

@Composable
private fun OpRow(entry: AppOpEntry, busy: Boolean, onSet: (String) -> Unit) {
    val c = LocalEggColors.current  // 当前主题配色
    Column(Modifier.fillMaxWidth().padding(vertical = 7.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(entry.label, color = c.fg, fontSize = 12.sp)
                    if (entry.isUidMode) {
                        Spacer(Modifier.width(5.dp))
                        Badge("共享UID", c.dim)
                    }
                }
                val meta = buildString {
                    append(entry.op)
                    if (entry.timeAgo.isNotEmpty()) append(" · 用 ${entry.timeAgo}")
                    if (entry.rejectAgo.isNotEmpty()) append(" · 拒 ${entry.rejectAgo}")
                }
                Text(
                    meta,
                    color = c.dim,
                    fontSize = 9.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (busy) {
                CircularProgressIndicator(Modifier.size(14.dp), color = c.accent, strokeWidth = 2.dp)
            } else {
                Badge(modeZh(entry.mode), modeColor(entry.mode))
            }
        }
        Spacer(Modifier.height(4.dp))
        Row(Modifier.fillMaxWidth()) {
            PermRepo.OP_MODES.forEach { (m, zh) ->
                val sel = entry.mode == m
                Box(
                    Modifier.weight(1f).padding(end = 4.dp)
                        .background(
                            if (sel) modeColor(m).copy(alpha = 0.22f) else Color(0xFF2A2C33),
                            RoundedCornerShape(6.dp)
                        )
                        .clickable(enabled = !busy && !sel) { onSet(m) }
                        .padding(vertical = 5.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        zh,
                        color = if (sel) modeColor(m) else c.dim,
                        fontSize = 10.sp,
                        fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal
                    )
                }
            }
        }
    }
    HorizontalDivider(color = Color(0xFF2A2C33), thickness = 1.dp)
}

/* ============================ 三、权限体检 ============================ */
@Composable
internal fun HealthScreen(act: MainActivity, refreshTick: Int = 0) {
    val c = LocalEggColors.current  // 当前主题配色
    var loading by remember { mutableStateOf(true) }
    var items by remember { mutableStateOf<List<HealthItem>>(emptyList()) }
    var usageOk by remember { mutableStateOf(true) }
    var days by remember { mutableStateOf(30L) }
    fun run() {
        loading = true
        kotlinx.coroutines.MainScope().launch {
            usageOk = PermRepo.hasUsageAccess(act)
            items = PermRepo.healthCheck(act, days)
            loading = false
            Account.addUsage(act, "体检", "完成闲置危险权限体检（阈值 " + days + " 天，命中 " + items.size + " 个）")
        }
    }
    LaunchedEffect(refreshTick) {
        // tick 变化即重跑：days 阈值切换由下方按钮直接调 run()，不受影响。
        run()
    }
    Column {
        if (!usageOk) {
            RowBox(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                Text("未授予「使用情况访问」", color = c.orange, fontSize = 12.sp)
                Spacer(Modifier.height(4.dp))
                Text("无法判断应用是否长期不用，当前会把所有持有危险权限的应用都列为可疑。", color = c.dim, fontSize = 10.sp)
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = { act.openUsageAccess() }, contentPadding = PaddingValues(0.dp)) {
                    Text("去授权", color = c.accent, fontSize = 12.sp)
                }
            }
        }
        Row(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("超过", color = c.dim, fontSize = 11.sp)
            listOf(30L, 60L, 90L).forEach { d ->
                Spacer(Modifier.width(6.dp))
                FilterChip(
                    selected = days == d,
                    onClick = { days = d; run() },
                    label = { Text("$d 天", fontSize = 11.sp) }
                )
            }
            Spacer(Modifier.weight(1f))
            Text("${items.size} 个", color = c.dim, fontSize = 11.sp)
        }
        if (loading) Loading("正在体检…")
        else if (items.isEmpty()) Empty("很干净，没有长期闲置却持有危险权限的应用")
        else LazyColumn(Modifier.fillMaxSize()) {
            items(items) { h ->
                RowBox {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        AppIcon(h.icon, h.label)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(h.label, color = c.fg, fontSize = 14.sp)
                            Text(
                                if (h.lastUsedDays < 0) "无使用记录（疑似从未使用）"
                                else "已 ${h.lastUsedDays} 天未使用",
                                color = if (h.lastUsedDays < 0) c.red else c.orange,
                                fontSize = 10.sp
                            )
                        }
                        Badge("${h.dangerousPerms.size} 个危险权限", c.red)
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        h.dangerousPerms.take(3).joinToString("、") { PermZh.permName(it) } +
                            if (h.dangerousPerms.size > 3) "…" else "",
                        color = c.dim, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(6.dp))
                    Row {
                        TextButton(
                            onClick = {
                                val target = h.dangerousPerms.first()
                                val appLabel = h.label.ifBlank { h.packageName }
                                AlertDialog.Builder(act)
                                .setTitle("确认撤销")
                                .setMessage(
                                    "即将撤销「$appLabel」的权限：" +
                                        "${PermZh.permName(target)}\n" +
                                        "撤销后该应用相关功能会失效，可由系统设置或本应用重新授予。"
                                )
                                .setNegativeButton("取消", null)
                                .setPositiveButton("确认撤销") { _, _ ->
                                    kotlinx.coroutines.MainScope().launch {
                                        val n = PermRepo.revokeAllUnder(target, listOf(h.packageName))
                                        act.toast(if (n > 0) "已撤销该权限" else "撤销失败")
                                    }
                                }
                                .show()
                            },
                            contentPadding = PaddingValues(0.dp)
                        ) { Text("撤销首个权限", color = c.red, fontSize = 11.sp) }
                        Spacer(Modifier.width(16.dp))
                        TextButton(
                            onClick = { act.openAppInfo(h.packageName) },
                            contentPadding = PaddingValues(0.dp)
                        ) { Text("系统管理", color = c.accent, fontSize = 11.sp) }
                    }
                }
            }
            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}

/* ============================ 四、风险画像 ============================ */

@Composable
private fun RiskScreen(act: MainActivity, refreshTick: Int = 0) {
    val c = LocalEggColors.current  // 当前主题配色
    var loading by remember { mutableStateOf(true) }
    var list by remember { mutableStateOf<List<AppRisk>>(emptyList()) }
    var onlyRisky by remember { mutableStateOf(true) }

    LaunchedEffect(refreshTick) {
        if (refreshTick > 0) loading = true
        list = PermRepo.riskAll(act, forceRefresh = refreshTick > 0)
        loading = false
    }

    if (loading) { Loading("正在分析风险…"); return }

    val filtered = list.filter { !onlyRisky || it.level != RiskLevel.LOW }
    val high = list.count { it.level == RiskLevel.HIGH }
    val mid = list.count { it.level == RiskLevel.MEDIUM }

    Column {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Badge("高危 $high", c.red)
            Spacer(Modifier.width(8.dp))
            Badge("注意 $mid", c.orange)
            Spacer(Modifier.weight(1f))
            FilterChip(
                selected = onlyRisky,
                onClick = { onlyRisky = !onlyRisky },
                label = { Text("只看有风险", fontSize = 11.sp) }
            )
        }
        if (filtered.isEmpty()) Empty("没有发现明显风险的应用")
        else LazyColumn(Modifier.fillMaxSize()) {
            items(filtered) { r ->
                RowBox {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(r.label, color = c.fg, fontSize = 14.sp, modifier = Modifier.weight(1f))
                        Badge(r.level.label, levelColor(r.level))
                    }
                    Text("${r.dangerousCount} 个危险权限 · ${r.packageName}", color = c.dim, fontSize = 10.sp)
                    Spacer(Modifier.height(6.dp))
                    val warns = PermRepo.comboWarnings(r.dangerousPerms.toSet())
                    if (warns.isNotEmpty()) {
                        warns.forEach { w ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Filled.Warning, null, tint = c.red, modifier = Modifier.size(12.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(w, color = c.red, fontSize = 10.sp)
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                    }
                    Text(
                        r.dangerousPerms.take(4).joinToString("、") { PermZh.permName(it) },
                        color = c.dim, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis
                    )
                }
            }
            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}

/* ============================ 五、变更历史 ============================ */

@Composable
internal fun HistoryScreen(act: MainActivity, scope: kotlinx.coroutines.CoroutineScope, refreshTick: Int = 0) {
    val c = LocalEggColors.current  // 当前主题配色
    var loading by remember { mutableStateOf(true) }
    var scanRunning by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf<List<HistoryItem>>(emptyList()) }

    fun reload() {
        history = Store.readHistory(act)
    }

    LaunchedEffect(refreshTick) {
        withContext(Dispatchers.IO) { reload() }
        loading = false
    }

    fun doExport() {
        exporting = true
        act.toast("正在生成报告，稍等…")
        scope.launch {
            val r = runCatching {
                withContext(Dispatchers.IO) { PermRepo.exportReport(act) }
            }
            r.onSuccess { report ->
                act.shareFile(report, "权限报告_" + System.currentTimeMillis() + ".json", "权限报告")
            }.onFailure { e ->
                act.toast("导出失败: " + (e.message ?: e.javaClass.simpleName))
            }
            exporting = false
        }
    }
    val fmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.CHINA) }

    Column {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(
                onClick = {
                    scanRunning = true
                    scope.launch {
                        val t0 = System.currentTimeMillis()
                        val rApps = runCatching { withContext(Dispatchers.IO) { PermRepo.loadApps(act, includeSystem = false) } }
                        val appList = rApps.getOrDefault(emptyList())
                        val t1 = System.currentTimeMillis()
                        val rChg = runCatching { PermRepo.detectChanges(act, appList) }
                        val chg = rChg.getOrDefault(emptyList())
                        withContext(Dispatchers.IO) {
                            if (chg.isNotEmpty()) Store.appendHistory(act, chg)
                            reload()
                        }
                        act.toast(if (chg.isEmpty()) "没有检测到权限变更" else "发现 " + chg.size + " 条变更")
                        scanRunning = false
                    }
                },
                enabled = !scanRunning,
                colors = ButtonDefaults.buttonColors(containerColor = c.accent)
            ) {
                if (scanRunning) CircularProgressIndicator(Modifier.size(14.dp), color = c.fg, strokeWidth = 2.dp)
                else Text("扫描变更", fontSize = 12.sp)
            }
            Spacer(Modifier.weight(1f))
            Button(
                onClick = { if (!exporting) doExport() },
                enabled = !exporting,
                colors = ButtonDefaults.buttonColors(containerColor = c.card)
            ) {
                if (exporting) CircularProgressIndicator(Modifier.size(14.dp), color = c.accent, strokeWidth = 2.dp)
                else Text("导出报告", fontSize = 12.sp, color = c.accent)
            }
        }
        Text(
            "首次扫描只建立基线快照，第二次起才能对比出新增/撤销。",
            color = c.dim, fontSize = 10.sp, modifier = Modifier.padding(horizontal = 16.dp)
        )
        Spacer(Modifier.height(6.dp))

        if (loading) Loading()
        else if (history.isEmpty()) Empty("暂无变更记录，点上方「扫描变更」建立基线")
        else LazyColumn(Modifier.fillMaxSize()) {
            items(history) { h ->
                RowBox {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // 三元：新增=橙、撤销=绿、冻结/开关=蓝紫。
                        // 原来是二元的「不是 GRANTED 就绿」，新增 SUSPEND 后会误标成绿色（=撤销），
                        // 用户会把「冻结了一个应用」看成「撤销了一条权限」，语义完全错。
                        Badge(
                            h.type.label,
                            when (h.type) {
                                ChangeType.GRANTED -> c.orange
                                ChangeType.REVOKED -> c.green
                                ChangeType.SUSPEND -> Color(0xFF7C8CF8)
                            }
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(h.appLabel, color = c.fg, fontSize = 13.sp, modifier = Modifier.weight(1f))
                        Text(fmt.format(Date(h.timeMillis)), color = c.dim, fontSize = 10.sp)
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(h.permLabel, color = Color(0xFFC9CDD6), fontSize = 12.sp)
                }
            }
            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}

/* ============================ 通道页 ============================ */

/**
 * 自研 Shizuku 通道状态与激活引导。
 *
 * 设计要点：App 自身 uid=10592 无法 fork 出 uid=2000(shell) 的子进程，
 * 因此 app_process 必须由外部 shell 拉起一次。本页只做三件事：
 *   1) 展示当前通道是否已连接；
 *   2) 生成可直接粘贴到 adb 的激活命令（从已安装 APK 内提取 dex，不依赖外部文件）；
 *   3) 提供复制/分享入口。
 */
@Composable
private fun ChannelScreen(act: MainActivity) {
    val c = LocalEggColors.current  // 当前主题配色
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf("...") }
    var servers by remember { mutableStateOf(emptyList<String>()) }
    var cmd by remember { mutableStateOf("") }
    var wifiMsg by remember { mutableStateOf("") }
    var wifiBusy by remember { mutableStateOf(false) }
    // 三通道探测结果 + 当前生效通道 + Root 请求结果提示
    var states by remember { mutableStateOf(listOf<ChannelState>()) }
    var probing by remember { mutableStateOf(true) }
    var rootMsg by remember { mutableStateOf("") }
    var adbMsg by remember { mutableStateOf("") }
    var adbBusy by remember { mutableStateOf(false) }

    suspend fun refresh(force: Boolean = false) {
        probing = true
        if (force) ChannelRouter.invalidate()
        status = runCatching { ShizukuLauncher.statusText() }.getOrDefault("探测失败")
        servers = runCatching { ShizukuLauncher.runningServers() }.getOrDefault(emptyList())
        cmd = runCatching { ShizukuLauncher.buildActivateCommand(act) }.getOrDefault("")
        states = runCatching { ChannelRouter.probeAll(force) }.getOrDefault(emptyList())
        ChannelRouter.pick(force)
        probing = false
    }

    LaunchedEffect(Unit) { refresh() }

    val ok = status.startsWith("已连接")

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        /* ---------- 三通道统一管理 ---------- */
        item {
            SectionTitle("提权通道（按优先级 Root > Shizuku > Adb）")
            RowBox {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        when {
                            probing -> "正在检测三种通道 …"
                            ChannelRouter.active != null -> "当前生效：" + ChannelRouter.active!!
                                .label
                            else -> "当前无可用的提权通道"
                        },
                        color = if (ChannelRouter.active != null) c.green else c.orange,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        "重新检测",
                        color = c.accent,
                        fontSize = 13.sp,
                        modifier = Modifier.clickable {
                            if (!probing) scope.launch { refresh(force = true) }
                        }
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "三通道等价于同一层能力封装，任选其一可用即可正常工作；" +
                        "下方不可用的通道会置灰，避免误点到无法执行的入口。",
                    color = c.dim,
                    fontSize = 11.sp,
                    lineHeight = 16.sp
                )
            }
        }

        items(states) { st ->
            val on = st.available
            RowBox {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        when {
                            probing -> "…"
                            on -> "\u25cf"
                            else -> "\u25cb"
                        },
                        color = when {
                            probing -> c.dim
                            on -> c.green
                            else -> c.dim
                        },
                        fontSize = 14.sp
                    )
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            st.kind.label,
                            color = if (on) c.fg else c.dim,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            st.detail,
                            color = if (on) c.dim else c.dim.copy(alpha = 0.7f),
                            fontSize = 11.sp,
                            lineHeight = 15.sp
                        )
                    }
                    Text(
                        if (on) "可用" else "不可用",
                        color = if (on) c.green else c.dim.copy(alpha = 0.7f),
                        fontSize = 12.sp
                    )
                }
                // 各通道的操作入口：不可用时置灰且不可点击
                Spacer(Modifier.height(8.dp))
                when (st.kind) {
                    ChannelKind.ROOT -> {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "请求 Root 授权",
                                color = if (on) c.accent else c.dim.copy(alpha = 0.5f),
                                fontSize = 13.sp,
                                modifier = Modifier.clickable(enabled = on) {
                                    scope.launch {
                                        rootMsg = ChannelRouter.requestRoot()
                                        refresh()
                                    }
                                }
                            )
                            if (rootMsg.isNotEmpty()) {
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    rootMsg,
                                    color = if (rootMsg.startsWith("已获得")) c.green else c.orange,
                                    fontSize = 11.sp
                                )
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "执行 su -c 调起 Magisk/SuperSU 授权弹窗；已安装 su 但拒绝授权时，此通道仍会判为不可用。",
                            color = c.dim,
                            fontSize = 11.sp,
                            lineHeight = 15.sp
                        )
                    }

                    ChannelKind.SHIZUKU -> {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "一键无线激活",
                                color = if (!on && !wifiBusy) c.dim.copy(alpha = 0.5f) else c.accent,
                                fontSize = 13.sp,
                                modifier = Modifier.clickable(enabled = on && !wifiBusy) {
                                    wifiBusy = true
                                    wifiMsg = ""
                                    scope.launch {
                                        val msg = runCatching {
                                            ShizukuLauncher.activateOverWifi(
                                                act,
                                                onNeedAuth = {
                                                    act.toast("请在系统弹窗中勾选「始终允许」并点允许")
                                                }
                                            )
                                        }.getOrElse { "异常：" + (it.message ?: it.toString()) }
                                        wifiMsg = msg
                                        wifiBusy = false
                                        refresh()
                                    }
                                }
                            )
                            Spacer(Modifier.width(16.dp))
                            Text(
                                "复制激活命令",
                                color = if (on) c.accent else c.dim.copy(alpha = 0.5f),
                                fontSize = 13.sp,
                                modifier = Modifier.clickable(enabled = on) {
                                    val cb = act.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                                        as android.content.ClipboardManager
                                    cb.setPrimaryClip(android.content.ClipData.newPlainText("cmd", cmd))
                                    act.toast("激活命令已复制")
                                }
                            )
                        }
                        if (wifiBusy) {
                            Spacer(Modifier.height(6.dp))
                            Text("正在连接 127.0.0.1:5555 …", color = c.dim, fontSize = 11.sp)
                        }
                        if (wifiMsg.isNotEmpty()) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                wifiMsg,
                                color = if (wifiMsg.contains("成功")) c.green else c.orange,
                                fontSize = 11.sp,
                                lineHeight = 15.sp
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "内嵌 server（assets/shizuku_server.dex），需借外部 shell 拉起一次；" +
                                "执行后以独立进程常驻，重启手机失效。",
                            color = c.dim,
                            fontSize = 11.sp,
                            lineHeight = 15.sp
                        )
                    }

                    ChannelKind.ADB -> {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (adbBusy) "正在握手 …" else "测试连接",
                                color = if (!on || adbBusy) c.dim.copy(alpha = 0.5f) else c.accent,
                                fontSize = 13.sp,
                                modifier = Modifier.clickable(enabled = on && !adbBusy) {
                                    adbBusy = true
                                    adbMsg = ""
                                    scope.launch {
                                        val r = runCatching {
                                            AdbClient.shell(
                                                "127.0.0.1", 5555, "id", act,
                                                onNeedAuth = {
                                                    act.toast("请在系统弹窗中勾选「始终允许」并点允许")
                                                }
                                            )
                                        }.getOrElse {
                                            AdbClient.Result(false, it.message ?: it.toString())
                                        }
                                        adbMsg = if (r.ok) "连接成功：" + r.output.trim().take(60)
                                        else "连接失败：" + r.output.trim().take(80)
                                        adbBusy = false
                                    }
                                }
                            )
                            if (adbMsg.isNotEmpty()) {
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    adbMsg,
                                    color = if (adbMsg.startsWith("连接成功")) c.green else c.orange,
                                    fontSize = 11.sp
                                )
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "直连本机 adbd（127.0.0.1:5555），身份为 shell：可执行 appops / pm / settings，" +
                                "但无法改 /system、读不到 /data/data；每次执行都需重新握手。",
                            color = c.dim,
                            fontSize = 11.sp,
                            lineHeight = 15.sp
                        )
                    }
                }
            }
        }

        item {
            SectionTitle("Shizuku server 详情")
            RowBox {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (ok) "\u25cf" else "\u25cb",
                        color = if (ok) c.green else c.orange,
                        fontSize = 14.sp
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        status,
                        color = c.fg,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        "刷新",
                        color = c.accent,
                        fontSize = 13.sp,
                        modifier = Modifier.clickable {
                            scope.launch { refresh(force = true) }
                        }
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    if (servers.isEmpty()) "自研 server 进程：无"
                    else "自研 server 进程：" + servers.joinToString("、"),
                    color = c.dim,
                    fontSize = 12.sp
                )
            }
        }

        item {
            SectionTitle("说明")
            RowBox {
                Text(
                    "本应用内嵌 Shizuku server（assets/shizuku_server.dex），" +
                        "无需安装官方 Shizuku Manager。\n\n" +
                        "但 App 自身的 uid 无法创建 shell(uid 2000) 子进程，" +
                        "首次启动 server 必须借外部 shell 执行一次：" +
                        "可直接点上面的「一键无线激活」（需开发者选项里无线调试/5555 端口开启），" +
                        "也可复制下面命令到电脑 adb 执行。" +
                        "执行后 server 以独立进程常驻，直到重启手机或手动结束。",
                    color = c.dim,
                    fontSize = 12.sp,
                    lineHeight = 18.sp
                )
            }
        }

        item {
            SectionTitle("无线激活（无需电脑）")
            RowBox {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (wifiBusy) "正在连接 127.0.0.1:5555 …" else "一键无线激活",
                        color = if (wifiBusy) c.dim else c.accent,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        if (wifiBusy) "处理中" else "执行",
                        color = if (wifiBusy) c.dim else c.green,
                        fontSize = 13.sp,
                        modifier = Modifier.clickable {
                            if (!wifiBusy) {
                                wifiBusy = true
                                wifiMsg = ""
                                scope.launch {
                                    val msg = runCatching {
                                        ShizukuLauncher.activateOverWifi(
                                            act,
                                            onNeedAuth = {
                                                act.toast("请在系统弹窗中勾选「始终允许」并点允许")
                                            }
                                        )
                                    }.getOrElse { "异常：" + (it.message ?: it.toString()) }
                                    wifiMsg = msg
                                    wifiBusy = false
                                    refresh()
                                }
                            }
                        }
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "原理：本机 adbd 以 shell 身份监听 5555，应用直接走 adb 协议连本机，" +
                        "RSA 认证后执行激活。首次会弹「允许 USB 调试吗」，勾选始终允许即可。",
                    color = c.dim,
                    fontSize = 11.sp,
                    lineHeight = 16.sp
                )
                if (wifiMsg.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        wifiMsg,
                        color = if (wifiMsg.contains("成功")) c.green else c.orange,
                        fontSize = 11.sp,
                        lineHeight = 16.sp
                    )
                }
            }
        }

        item {
            SectionTitle("激活命令（电脑 adb 执行一次）")
            RowBox {
                Row {
                    Text("复制", color = c.accent, fontSize = 13.sp, modifier = Modifier.clickable {
                        val cb = act.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                            as android.content.ClipboardManager
                        cb.setPrimaryClip(android.content.ClipData.newPlainText("cmd", cmd))
                        act.toast("激活命令已复制")
                    })
                    Spacer(Modifier.width(16.dp))
                    Text("分享", color = c.accent, fontSize = 13.sp, modifier = Modifier.clickable {
                        act.shareFile(cmd, "activate.txt", "激活命令")
                    })
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    cmd,
                    color = Color(0xFFB8BECC),
                    fontSize = 11.sp,
                    lineHeight = 16.sp
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "用法：把上面整段内容复制到电脑终端，确保 adb 已连接设备。",
                    color = c.dim,
                    fontSize = 11.sp
                )
            }
        }

        item {
            SectionTitle("授权状态")
            RowBox {
                val granted = runCatching { ShellExecutor.isGranted() }.getOrDefault(false)
                Text(
                    if (granted) "API_V23 权限：已授予" else "API_V23 权限：未授予",
                    color = if (granted) c.green else c.orange,
                    fontSize = 13.sp
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "若已连接但未授权，在系统弹窗中点允许，或在本页刷新后重试。",
                    color = c.dim,
                    fontSize = 11.sp
                )
            }
        }
    }
}
/* ============================ 设置 ============================ */
/**
 * 强调色预设。
 *
 * 首项「莫奈蓝」取 Material You（Monet）动态蓝色调色板的主色，
 * 与自适应图标的蓝色底（#4186C7）同源，图标与界面不再打架。
 * 其余五项也全部换成 Monet 系的低饱和柔和色，作为辅色使用。
 */
private data class AccentPreset(val name: String, val color: Color)
private val ACCENT_PRESETS = listOf(
    AccentPreset("莫奈蓝", Color(0xFF6D9DD8)),
    AccentPreset("雾青", Color(0xFF7FC8C0)),
    AccentPreset("苔绿", Color(0xFF8FC29A)),
    AccentPreset("陶沙", Color(0xFFD9A96B)),
    AccentPreset("珊瑚", Color(0xFFE08E8E)),
    AccentPreset("丁香", Color(0xFFB2A0D9))
)

/** 主题模式。 */
private const val THEME_DARK = 0
private const val THEME_LIGHT = 1
private const val THEME_SYSTEM = 2

/** 语言模式。 */
private const val LANG_SYSTEM = 0
private const val LANG_ZH = 1
private const val LANG_EN = 2

/**
 * 「向作者提意见」的收件地址。
 *
 * 单独抽成常量，是因为 sendFeedback 里有两处要用它（opaquePart、剪贴板兜底与 toast 文案），
 * 散落字面量一旦改地址就会漏改。后续换成真实邮箱只需改这一行。
 */
internal const val FEEDBACK_MAIL = "m15719248609@hotmail.com"

private const val PREF_NAME = "egg_settings"
private const val KEY_THEME = "theme"
private const val KEY_ACCENT = "accent"
private const val KEY_LANG = "lang"
private const val KEY_DYNAMIC = "dynamic_color"

/** 读取设置（每次读 SharedPreferences，量很小，不缓存）。 */
private fun readPrefInt(act: Activity, key: String, def: Int): Int =
    act.getSharedPreferences(PREF_NAME, Activity.MODE_PRIVATE).getInt(key, def)

private fun writePrefInt(act: Activity, key: String, v: Int) {
    act.getSharedPreferences(PREF_NAME, Activity.MODE_PRIVATE).edit().putInt(key, v).apply()
    // 使用历史：设置类变更统一在此登记（权限修改不计入）。
    val detail = when (key) {
        KEY_THEME -> "主题改为" + when (v) {
            THEME_DARK -> "深色"
            THEME_LIGHT -> "浅色"
            else -> "跟随系统"
        }
        KEY_ACCENT -> "强调色改为" + (ACCENT_PRESETS.getOrNull(v)?.name ?: "默认")
        KEY_LANG -> "语言改为" + when (v) {
            LANG_ZH -> "简体中文"
            LANG_EN -> "English"
            else -> "跟随系统"
        }
        KEY_DYNAMIC -> if (v == 1) "开启动态取色（跟随壁纸）" else "关闭动态取色"
        else -> null
    }
    if (detail != null) Account.addUsage(act, "设置", detail)
}

/** 当前应使用的强调色。 */
private fun currentAccent(act: Activity): Color {
    val idx = readPrefInt(act, KEY_ACCENT, 0).coerceIn(0, ACCENT_PRESETS.size - 1)
    return ACCENT_PRESETS[idx].color
}

@Composable
internal fun SettingsScreen(act: MainActivity) {
    val c = LocalEggColors.current  // 当前主题配色
    var theme by remember { mutableIntStateOf(readPrefInt(act, KEY_THEME, THEME_DARK)) }
    var accentIdx by remember { mutableIntStateOf(readPrefInt(act, KEY_ACCENT, 0)) }
    var lang by remember { mutableIntStateOf(readPrefInt(act, KEY_LANG, LANG_SYSTEM)) }
    val dynSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    var dyn by remember { mutableIntStateOf(readPrefInt(act, KEY_DYNAMIC, 0)) }
    var showAbout by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LazyColumn(Modifier.fillMaxSize()) {
        item { SectionTitle("外观") }

        item {
            Column(Modifier.fillMaxWidth()) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                        .let { if (dynSupported) it.clickable {
                            val nv = if (dyn == 1) 0 else 1
                            dyn = nv
                            writePrefInt(act, KEY_DYNAMIC, nv)
                            act.toast(
                                if (nv == 1) "已开启动态取色，重启应用后生效"
                                else "已关闭动态取色，重启应用后使用自选强调色"
                            )
                        } else it },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("跟随壁纸取色", color = if (dynSupported) c.fg else c.dim, fontSize = 14.sp)
                        Text(
                            if (dynSupported) "使用系统壁纸动态色（Material You），开启时会覆盖自选强调色"
                            else "当前系统版本不支持动态取色，需 Android 12 及以上",
                            color = c.dim, fontSize = 11.sp
                        )
                    }
                    Switch(
                        checked = dynSupported && dyn == 1,
                        enabled = dynSupported,
                        onCheckedChange = { on ->
                            if (!dynSupported) return@Switch
                            val nv = if (on) 1 else 0
                            dyn = nv
                            writePrefInt(act, KEY_DYNAMIC, nv)
                            act.toast(
                                if (on) "已开启动态取色，重启应用后生效"
                                else "已关闭动态取色，重启应用后使用自选强调色"
                            )
                        }
                    )
                }
                Spacer(Modifier.height(4.dp))
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("主题", color = c.fg, fontSize = 14.sp)
                        Text("切换后需重启应用生效", color = c.dim, fontSize = 11.sp)
                    }
                }
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ChoiceChip("深色", Icons.Filled.DarkMode, theme == THEME_DARK, Modifier.weight(1f)) {
                        theme = THEME_DARK
                        writePrefInt(act, KEY_THEME, THEME_DARK)
                        act.toast("主题已设为「深色」，重启应用后生效")
                    }
                    ChoiceChip("浅色", Icons.Filled.LightMode, theme == THEME_LIGHT, Modifier.weight(1f)) {
                        theme = THEME_LIGHT
                        writePrefInt(act, KEY_THEME, THEME_LIGHT)
                        act.toast("主题已设为「浅色」，重启应用后生效")
                    }
                    ChoiceChip(
                        "跟随系统",
                        Icons.Filled.SettingsBrightness,
                        theme == THEME_SYSTEM,
                        Modifier.weight(1f)
                    ) {
                        theme = THEME_SYSTEM
                        writePrefInt(act, KEY_THEME, THEME_SYSTEM)
                        act.toast("主题已设为「跟随系统」，重启应用后生效")
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
        }

        item { SectionTitle("强调色") }

        item {
            Column(Modifier.fillMaxWidth()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    ACCENT_PRESETS.forEachIndexed { i, p ->
                        val selected = accentIdx == i
                        Box(
                            Modifier
                                .size(40.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(p.color)
                                .clickable {
                                    accentIdx = i
                                    writePrefInt(act, KEY_ACCENT, i)
                                    act.toast("强调色已设为「${p.name}」，重启应用后生效")
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            if (selected) {
                                Icon(Icons.Filled.Check, contentDescription = p.name, tint = c.bg)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "当前：" + ACCENT_PRESETS[accentIdx.coerceIn(0, ACCENT_PRESETS.lastIndex)].name,
                    color = c.dim,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
                Spacer(Modifier.height(12.dp))
            }
        }

        item { SectionTitle("语言") }

        item {
            Column(Modifier.fillMaxWidth()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ChoiceChip("跟随系统", Icons.Filled.Language, lang == LANG_SYSTEM, Modifier.weight(1f)) {
                        lang = LANG_SYSTEM
                        writePrefInt(act, KEY_LANG, LANG_SYSTEM)
                        act.toast("语言偏好已保存")
                    }
                    ChoiceChip("简体中文", Icons.Filled.Translate, lang == LANG_ZH, Modifier.weight(1f)) {
                        lang = LANG_ZH
                        writePrefInt(act, KEY_LANG, LANG_ZH)
                        act.toast("语言偏好已保存")
                    }
                    ChoiceChip("English", Icons.Filled.Translate, lang == LANG_EN, Modifier.weight(1f)) {
                        lang = LANG_EN
                        writePrefInt(act, KEY_LANG, LANG_EN)
                        act.toast("语言偏好已保存")
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
        }

        item { SectionTitle("数据") }

        item {
            RowBox(Modifier.clickable {
                scope.launch {
                    withContext(Dispatchers.IO) { Store.clearHistory(act) }
                    act.toast("权限变更历史已清空")
                }
            }) {
                Column(Modifier.weight(1f)) {
                    Text("清空权限变更历史", color = c.fg, fontSize = 14.sp)
                    Text("删除本地记录，不影响系统实际权限", color = c.dim, fontSize = 11.sp)
                }
                Icon(Icons.Filled.Delete, contentDescription = "清空", tint = c.red)
            }
            Spacer(Modifier.height(12.dp))
        }

        item { SectionTitle("关于") }

        item {
            RowBox(Modifier.clickable { showAbout = true }) {
                Column(Modifier.weight(1f)) {
                    Text("关于 ZERO-ops", color = c.fg, fontSize = 14.sp)
                    Text("版本 · 通道状态", color = c.dim, fontSize = 11.sp)
                }
                Icon(Icons.Filled.ChevronRight, contentDescription = "详情", tint = c.dim)
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    if (showAbout) {
        val version = remember {
            runCatching {
                act.packageManager.getPackageInfo(act.packageName, 0).versionName
            }.getOrNull() ?: "unknown"
        }
        AlertDialog(
            onDismissRequest = { showAbout = false },
            confirmButton = {
                TextButton(onClick = { showAbout = false }) { Text("关闭") }
            },
            containerColor = c.card,
            title = { Text("ZERO-ops", color = c.fg) },
            text = {
                Column {
                    Text("版本 $version", color = c.dim, fontSize = 13.sp)
                    Spacer(Modifier.height(6.dp))
                    Text("包名 " + act.packageName, color = c.dim, fontSize = 13.sp)
                    Spacer(Modifier.height(6.dp))
                    Text("通道：" + shizukuStatus(), color = c.dim, fontSize = 13.sp)
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "本应用为本地权限管理工具，高权限操作均由用户自行通过 ADB 授权后启用，无云端服务。",
                        color = c.dim,
                        fontSize = 12.sp
                    )
                }
            }
        )
    }
}

/** 分段选择按钮。 */
@Composable
internal fun ChoiceChip(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val c = LocalEggColors.current  // 当前主题配色
    Column(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) c.accent.copy(alpha = 0.18f) else c.card)
            .clickable { onClick() }
            .padding(vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            icon,
            contentDescription = label,
            tint = if (selected) c.accent else c.dim,
            modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.height(4.dp))
        Text(
            label,
            color = if (selected) c.accent else c.dim,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}/* ============================ 主题色体系 ============================ */

/**
 * 一套完整的界面配色。深浅色各一份，用 CompositionLocal 下发，
 * 所有 Composable 通过 LocalEggColors.current 读取，切换主题时全量换色。
 */
internal data class EggColors(
    val bg: Color = Color.Unspecified,
    val card: Color = Color.Unspecified,
    val accent: Color = Color.Unspecified,
    val fg: Color = Color.Unspecified,
    val dim: Color = Color.Unspecified,
    val red: Color = Color.Unspecified,
    val orange: Color = Color.Unspecified,
    val green: Color = Color.Unspecified,
    val divider: Color = Color.Unspecified
)

/**
 * 深色主题（默认）。
 * bg/card 采用 Monet 深色系的中性偏蓝灰（而非纯中性灰），
 * 与莫奈蓝主色同色相、低饱和，配起来不会发脏。
 */
internal fun darkEggColors(accent: Color): EggColors = EggColors(
    // 暖炭底：比纯蓝灰更沉，与暖色强调色同温，界面不发冷。
    bg = Color(0xFF141110),
    card = Color(0xFF201B19),
    accent = accent,
    fg = Color(0xFFF0EAE6),
    dim = Color(0xFF9C928B),
    red = Color(0xFFE88A8A),
    orange = Color(0xFFE5BB7C),
    green = Color(0xFF86C9A4),
    divider = Color(0xFF2E2825)
)

/** 浅色主题：背景带极淡蓝灰、卡片白、正文近黑、次要文字中灰。 */
internal fun lightEggColors(accent: Color): EggColors = EggColors(
    bg = Color(0xFFF4F6FA),
    card = Color(0xFFFFFFFF),
    accent = accent,
    fg = Color(0xFF1A1D23),
    dim = Color(0xFF6C7480),
    red = Color(0xFFC9544F),
    orange = Color(0xFFB8823A),
    green = Color(0xFF3E9169),
    divider = Color(0xFFE1E5EC)
)

internal val LocalEggColors = staticCompositionLocalOf<EggColors> {
    darkEggColors(Color(0xFF6D9DD8))
}

/** 在任意 Composable 内读取当前配色。 */
private val egg: EggColors
    @Composable @ReadOnlyComposable
    get() = LocalEggColors.current

/** 非 Composable 上下文（如 Theme 构造时）取当前强调色。 */
private val eggAccent: Color
    @Composable @ReadOnlyComposable
    get() = LocalEggColors.current.accent
