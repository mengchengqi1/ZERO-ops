package com.twilight.permmanager

import android.os.Build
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「极客」页：用户自写脚本的管理界面。
 *
 * 设计取向：
 *  - 不做「脚本市场」「一键注入」，全部靠手写，边界写进 UI 文案里；
 *  - 每条脚本一屏可见「模式 / 触发条件 / 上次结果」，避免用户不知道自己开了什么；
 *  - 运行按钮永远可用（即使 Shizuku 没连上），因为失败原因本身就是有用的信息。
 */
@Composable
internal fun ScriptScreen(act: MainActivity) {
    val c = LocalEggColors.current
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current

    var scripts by remember { mutableStateOf<List<GeekScript>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf<String?>(null) }
    // 编辑态：null = 不显示编辑器；否则为正在编辑/新建的草稿
    var draft by remember { mutableStateOf<GeekScript?>(null) }
    // 展开查看输出的脚本 id
    var expanded by remember { mutableStateOf<String?>(null) }

    fun reload() {
        scripts = ScriptStore.load(ctx)
        loading = false
    }

    LaunchedEffect(Unit) {
        ScriptStore.seedIfNeeded(ctx)
        // 回到界面时补一次通道检查：用户可能刚在系统里给 Shizuku 授权。
        withContext(Dispatchers.IO) {
            runCatching { ScriptRunner.reclaimExpiredRestores(ctx) }
        }
        reload()
    }

    if (loading) { Loading("正在读取脚本…"); return }

    // 三通道门禁：Root / Shizuku / Adb 任一可用即视为可执行脚本。
    val ready = ShellExecutor.canExec()

    Column(Modifier.fillMaxSize()) {

        // ---- 通道状态条 ----
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier
                    .size(7.dp)
                    .clip(RoundedCornerShape(50))
                    .background(if (ready) c.green else c.orange)
            )
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    if (ready) "Shizuku 通道就绪" else "Shizuku 未就绪",
                    fontSize = 12.sp,
                    color = c.fg,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    if (ready) "脚本以 shell 身份执行，可读写 appops / pm 等系统接口"
                    else "去「通道」页完成激活后才能执行脚本",
                    fontSize = 10.sp,
                    color = c.dim
                )
            }
        }

        // ---- 安全边界说明 ----
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(c.orange.copy(alpha = 0.10f))
                .padding(horizontal = 12.dp, vertical = 10.dp)
        ) {
            Icon(Icons.Filled.Info, null, tint = c.orange, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                "脚本内容只保存在本机，不上传、不支持导入导出。写错可能导致应用异常或断网，恢复命令留空时请自行确认后果。",
                fontSize = 10.sp,
                color = c.orange,
                lineHeight = 15.sp
            )
        }

        Spacer(Modifier.height(10.dp))

        // ---- 新建按钮 ----
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(c.accent.copy(alpha = 0.14f))
                .clickable {
                    draft = GeekScript(
                        id = "s_" + System.currentTimeMillis().toString(36),
                        name = "",
                        body = "",
                        mode = ScriptMode.ONCE
                    )
                }
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Filled.Add, null, tint = c.accent, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("新建脚本", fontSize = 13.sp, color = c.accent, fontWeight = FontWeight.Medium)
            Spacer(Modifier.weight(1f))
            Text("${scripts.size} 条", fontSize = 11.sp, color = c.dim)
        }

        Spacer(Modifier.height(6.dp))

        if (scripts.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("还没有脚本，点上方新建", fontSize = 12.sp, color = c.dim)
            }
        } else {
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
            ) {
                items(scripts, key = { it.id }) { s ->
                    ScriptCard(
                        act = act,
                        s = s,
                        ready = ready,
                        busy = busy == s.id,
                        expanded = expanded == s.id,
                        onToggleExpand = { expanded = if (expanded == s.id) null else s.id },
                        onRun = {
                            if (busy != null) return@ScriptCard
                            busy = s.id
                            scope.launch {
                                val r = withContext(Dispatchers.IO) { ScriptRunner.run(ctx, s) }
                                busy = null
                                act.toast(r.summary())
                                expanded = s.id
                                reload()
                            }
                        },
                        onEdit = { draft = s },
                        onToggleEnabled = {
                            val updated = s.copy(enabled = !s.enabled)
                            ScriptStore.update(ctx, updated)
                            reload()
                            // 启停会改变「是否需要常驻」，必须同步服务状态，
                            // 否则用户关掉唯一一条常驻脚本后通知还挂在那。
                            ScriptService.syncState(ctx)
                        },
                        onDelete = {
                            ScriptStore.delete(ctx, s.id)
                            reload()
                            ScriptService.syncState(ctx)
                            act.toast("已删除「${s.name.ifBlank { "未命名" }}」")
                        }
                    )
                }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }

    // 编辑器弹层
    draft?.let { d ->
        ScriptEditorDialog(
            act = act,
            initial = d,
            // 排除自身：编辑时保留原名不应被判为重名。
            existingNames = scripts.filter { it.id != d.id }
                .map { it.name.trim() }.toSet(),
            onDismiss = { draft = null },
            onSave = { saved ->
                if (ScriptStore.find(ctx, saved.id) == null) {
                    ScriptStore.add(ctx, saved)
                } else {
                    ScriptStore.update(ctx, saved)
                }
                draft = null
                reload()
                ScriptService.syncState(ctx)
                act.toast("已保存「${saved.name}」")
            }
        )
    }
}

/** 单条脚本卡片。 */
@Composable
private fun ScriptCard(
    act: MainActivity,
    s: GeekScript,
    ready: Boolean,
    busy: Boolean,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onRun: () -> Unit,
    onEdit: () -> Unit,
    onToggleEnabled: () -> Unit,
    onDelete: () -> Unit
) {
    val c = LocalEggColors.current
    var confirmDelete by remember { mutableStateOf(false) }

    Column(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(c.card)
            .padding(14.dp)
    ) {
        // 标题行
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    s.name.ifBlank { "未命名脚本" },
                    fontSize = 13.sp,
                    color = c.fg,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(3.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ModeChip(s.mode)
                    Spacer(Modifier.width(6.dp))
                    Text(s.triggerText(), fontSize = 10.sp, color = c.dim)
                }
            }
            Switch(
                checked = s.enabled,
                onCheckedChange = { onToggleEnabled() },
                modifier = Modifier.height(28.dp)
            )
        }

        Spacer(Modifier.height(8.dp))

        // 上次执行结果
        if (s.lastRunAt > 0L) {
            val okColor = if (s.lastExitCode == 0) c.green else c.red
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "上次 " + fmtTime(s.lastRunAt),
                    fontSize = 10.sp,
                    color = c.dim
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    if (s.lastExitCode == 0) "成功" else "退出码 ${s.lastExitCode}",
                    fontSize = 10.sp,
                    color = okColor
                )
            }
        } else {
            Text("尚未运行", fontSize = 10.sp, color = c.dim)
        }

        // 输出预览
        if (expanded && s.lastOutput.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(
                s.lastOutput.trim().take(1200),
                fontSize = 10.sp,
                color = c.dim,
                lineHeight = 14.sp,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(c.bg)
                    .padding(10.dp)
            )
        }

        Spacer(Modifier.height(10.dp))

        // 操作行
        Row(verticalAlignment = Alignment.CenterVertically) {
            SmallAction(
                text = if (busy) "执行中…" else "运行",
                color = if (ready) c.accent else c.dim,
                enabled = !busy
            ) { onRun() }
            Spacer(Modifier.width(6.dp))
            SmallAction("编辑", c.fg) { onEdit() }
            if (s.lastOutput.isNotBlank()) {
                Spacer(Modifier.width(6.dp))
                SmallAction(if (expanded) "收起" else "输出", c.dim) { onToggleExpand() }
            }
            Spacer(Modifier.weight(1f))
            SmallAction("删除", c.red) { confirmDelete = true }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("删除脚本") },
            text = {
                Text(
                    "确定删除「${s.name.ifBlank { "未命名" }}」？\n" +
                        "如果这条脚本已经改动过系统状态（例如禁止了某应用联网），" +
                        "删除它不会自动还原，需要你手动恢复。"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    onDelete()
                }) { Text("删除", color = c.red) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text("取消") }
            }
        )
    }
}

/** 模式小标签。 */
@Composable
private fun ModeChip(mode: ScriptMode) {
    val c = LocalEggColors.current
    val color = when (mode) {
        ScriptMode.PERSIST_BOOT -> c.green
        ScriptMode.ONCE -> c.accent
        ScriptMode.SCHEDULED -> c.orange
    }
    Text(
        mode.label,
        fontSize = 9.sp,
        color = color,
        modifier = Modifier
            .clip(RoundedCornerShape(5.dp))
            .background(color.copy(alpha = 0.14f))
            .padding(horizontal = 5.dp, vertical = 2.dp)
    )
}

/** 卡片底部的文字按钮。 */
@Composable
private fun SmallAction(text: String, color: Color, enabled: Boolean = true, onClick: () -> Unit) {
    Text(
        text,
        fontSize = 11.sp,
        color = if (enabled) color else color.copy(alpha = 0.45f),
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 9.dp, vertical = 5.dp)
    )
}

/** 编辑/新建弹层。 */
@Composable
private fun ScriptEditorDialog(
    act: MainActivity,
    initial: GeekScript,
    /** 已存在的其它脚本名称（不含本条自身），用于重名校验。 */
    existingNames: Set<String>,
    onDismiss: () -> Unit,
    onSave: (GeekScript) -> Unit
) {
    val c = LocalEggColors.current
    var name by remember { mutableStateOf(initial.name) }
    var body by remember { mutableStateOf(initial.body) }
    var mode by remember { mutableStateOf(initial.mode) }
    var interval by remember { mutableStateOf(if (initial.intervalMinutes > 0) initial.intervalMinutes.toString() else "") }
    var dailyAt by remember { mutableStateOf(initial.dailyAt ?: "") }
    var restoreBody by remember { mutableStateOf(initial.restoreBody ?: "") }
    var err by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial.name.isBlank()) "新建脚本" else "编辑脚本") },
        text = {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                if (err.isNotBlank()) {
                    Text(err, fontSize = 11.sp, color = c.red, modifier = Modifier.padding(bottom = 6.dp))
                }
                FieldLabel("名称")
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    singleLine = true,
                    placeholder = { Text("例如：禁用某应用联网", fontSize = 12.sp) },
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(Modifier.height(12.dp))
                FieldLabel("生效模式")
                ScriptMode.entries.forEach { m ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 3.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .background(if (mode == m) c.accent.copy(alpha = 0.12f) else c.card)
                            .clickable { mode = m }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = mode == m,
                            onClick = { mode = m },
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Column {
                            Text(m.label, fontSize = 12.sp, color = c.fg)
                            Text(m.desc, fontSize = 9.sp, color = c.dim, lineHeight = 13.sp)
                        }
                    }
                }

                // 定时参数
                if (mode == ScriptMode.SCHEDULED) {
                    Spacer(Modifier.height(10.dp))
                    FieldLabel("间隔分钟（留空则不用此档）")
                    OutlinedTextField(
                        value = interval,
                        onValueChange = { t -> interval = t.filter { it.isDigit() }.take(5) },
                        singleLine = true,
                        placeholder = { Text("例如 30", fontSize = 12.sp) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                    FieldLabel("每天固定时刻（HH:mm，留空则不用）")
                    OutlinedTextField(
                        value = dailyAt,
                        onValueChange = { dailyAt = it.take(5) },
                        singleLine = true,
                        placeholder = { Text("例如 07:30", fontSize = 12.sp) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        "两档可同时填写，任一到期即执行。定时检查精度约 1 分钟，由常驻服务负责。",
                        fontSize = 9.sp,
                        color = c.dim,
                        lineHeight = 13.sp,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }

                Spacer(Modifier.height(12.dp))
                FieldLabel("脚本内容（shell）")
                OutlinedTextField(
                    value = body,
                    onValueChange = { body = it },
                    placeholder = { Text("appops set com.example 2", fontSize = 12.sp) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 110.dp)
                )
                Text(
                    "以 shell 身份执行，可调用 appops、pm、settings 等。不要放 do-while 常驻循环，本模块不负责守护这类进程。",
                    fontSize = 9.sp,
                    color = c.dim,
                    lineHeight = 13.sp,
                    modifier = Modifier.padding(top = 4.dp)
                )

                Spacer(Modifier.height(12.dp))
                FieldLabel("恢复命令（可选，退出/定时结束时自动执行）")
                OutlinedTextField(
                    value = restoreBody,
                    onValueChange = { restoreBody = it },
                    placeholder = { Text("appops set com.example default", fontSize = 12.sp) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 66.dp)
                )
                Text(
                    "填写后即使进程中途被杀，下次启动也会补执行这条恢复命令，避免留下永久副作用。",
                    fontSize = 9.sp,
                    color = c.dim,
                    lineHeight = 13.sp,
                    modifier = Modifier.padding(top = 4.dp)
                )

            }
        },
        confirmButton = {
            TextButton(onClick = {
                val n = name.trim()
                val b = body.trim()
                if (n.isEmpty()) { err = "请填写名称"; return@TextButton }
                if (b.isEmpty()) { err = "脚本内容不能为空"; return@TextButton }
                // 重名校验：列表里只显示名称和模式，同名脚本无法区分，
                // 用户极易对错条目执行或删除。这里按 trim 后的名称精确比对。
                if (n in existingNames) {
                    err = "已有同名脚本「$n」，请换个名称"
                    return@TextButton
                }

                val iv = interval.trim().toIntOrNull() ?: 0
                val d = dailyAt.trim()
                if (mode == ScriptMode.SCHEDULED && iv <= 0 && d.isEmpty()) {
                    err = "定时生效至少要填写间隔分钟或每日时刻之一"
                    return@TextButton
                }
                if (d.isNotEmpty() && !Regex("^\\d{2}:\\d{2}$").matches(d)) {
                    err = "每日时刻格式应为 HH:mm"
                    return@TextButton
                }
                if (d.isNotEmpty()) {
                    val h = d.substring(0, 2).toIntOrNull() ?: -1
                    val mm = d.substring(3, 5).toIntOrNull() ?: -1
                    if (h !in 0..23 || mm !in 0..59) { err = "时刻超出范围"; return@TextButton }
                }

                onSave(
                    initial.copy(
                        name = n,
                        body = b,
                        mode = mode,
                        intervalMinutes = if (mode == ScriptMode.SCHEDULED) iv else 0,
                        dailyAt = if (mode == ScriptMode.SCHEDULED) d.trim() else "",
                        restoreBody = restoreBody.trim()
                    )
                )
            }) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

@Composable
private fun FieldLabel(t: String) {
    val c = LocalEggColors.current
    Text(
        t,
        fontSize = 10.sp,
        color = c.dim,
        modifier = Modifier.padding(bottom = 4.dp)
    )
}

private fun fmtTime(ms: Long): String {
    val f = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
    return f.format(java.util.Date(ms))
}