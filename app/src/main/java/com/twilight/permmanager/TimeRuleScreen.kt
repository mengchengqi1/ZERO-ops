package com.twilight.permmanager

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.Button
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 分时段授权设置页。
 *
 * 这个页面是「规则的编辑入口」，本身不执行任何 appops 操作：
 *  - 保存/删除后只调 [AutoScheduler.rescheduleAll] 重排闹钟 + [AutoScheduler.forget] 清状态；
 *  - 「立即执行」调 [AutoScheduler.reconcileAsync] 并传 force=true，能越过状态缓存强制下发一次；
 *  - 真正的成败以 [AutoRuleStore.RunLog] 与结果列表为准，界面从不假装成功。
 *
 * 之所以把「闹钟是否真的被系统接住」写进说明而不是藏着：setExactAndAllowWhileIdle 在
 * 深度省电/免打扰下仍可能被推迟几分钟，这个限制无法在应用层消除，只能让用户知道。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TimeRuleScreen(
    act: MainActivity,
    visible: Boolean = true
) {
    val c = LocalEggColors.current
    val ctx = act
    val scope = rememberCoroutineScope()

    var rules by remember { mutableStateOf<List<AutoRuleStore.TimeRule>>(emptyList()) }
    var logs by remember { mutableStateOf<List<AutoRuleStore.RunLog>>(emptyList()) }
    var apps by remember { mutableStateOf<List<AppItem>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var resultText by remember { mutableStateOf<String?>(null) }

    // 编辑态：null = 不在编辑
    var editing by remember { mutableStateOf<Draft?>(null) }

    fun reload() {
        rules = AutoRuleStore.loadRules(ctx)
        logs = AutoRuleStore.loadLogs(ctx)
    }

    // AppRoot 的页面常驻，只在可见时刷新，避免重复 IO。
    LaunchedEffect(visible) {
        if (!visible) return@LaunchedEffect
        loading = true
        reload()
        if (apps.isEmpty()) {
            apps = withContext(Dispatchers.IO) { runCatching { PermRepo.loadApps(ctx) }.getOrDefault(emptyList()) }
        }
        loading = false
    }

    if (loading) {
        Loading("读取规则…")
        return
    }

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 14.dp)) {
        item {
            SectionTitle("分时段授权")
            Text(
                "到达设定时段自动切换权限，时段结束按需恢复。闹钟在深度省电下可能延迟几分钟，" +
                    "打开 App 时会自动补跑错过的时段。",
                color = c.dim,
                fontSize = 11.sp
            )
        }

        // ---------- 规则列表 ----------
        if (rules.isEmpty() && editing == null) {
            item {
                Empty("还没有规则，点下面按钮新建一条")
            }
        }
        items(rules, key = { it.id }) { r ->
            val active = AutoRunner.isActive(r, AutoRunner.nowMinute())
            Surface(
                color = c.card,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
            ) {
                Column(Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            r.name,
                            color = c.fg,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (active) Badge("生效中", c.green)
                        Spacer(Modifier.width(6.dp))
                        if (!r.enabled) Badge("已停用", c.dim)
                    }
                    Text(
                        "${r.rangeText()} · ${r.actions.size} 项权限" +
                            if (r.restoreOnEnd) " · 结束恢复" else " · 结束保留",
                        color = c.dim,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                    r.actions.take(3).forEach { a ->
                        Text(
                            "${a.appLabel} · ${a.opLabel} → ${a.mode.label}",
                            color = c.dim,
                            fontSize = 10.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (r.actions.size > 3) {
                        Text("… 另有 ${r.actions.size - 3} 项", color = c.dim, fontSize = 10.sp)
                    }
                    Row(
                        modifier = Modifier.padding(top = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Switch(
                            checked = r.enabled,
                            onCheckedChange = { on ->
                                AutoRuleStore.upsertRule(ctx, r.copy(enabled = on))
                                AutoScheduler.rescheduleAll(ctx)
                                reload()
                            }
                        )
                        Spacer(Modifier.width(8.dp))
                        TextButton(onClick = {
                            editing = Draft.from(r)
                        }) { Text("编辑", fontSize = 12.sp) }
                        TextButton(onClick = {
                            // 先清状态缓存再删规则，否则残留的 state_ 会让下次同名规则误判
                            AutoScheduler.forget(ctx, r.id)
                            AutoRuleStore.deleteRule(ctx, r.id)
                            // 必须重排一次：删掉的这条规则在系统里还挂着 22:00 / 07:00 两个
                            // AUTO_TICK，不撤掉的话到点会收到一次空跑广播（没有规则可执行）。
                            // 保存路径早就调了 rescheduleAll，删除路径之前漏了，与文件头注释不符。
                            AutoScheduler.rescheduleAll(ctx)
                            reload()
                        }) {
                            Icon(Icons.Filled.Delete, null, Modifier.size(16.dp), tint = c.red)
                            Spacer(Modifier.width(4.dp))
                            Text("删除", fontSize = 12.sp, color = c.red)
                        }
                    }
                }
            }
        }

        // ---------- 编辑区 ----------
        editing?.let { d ->
            item {
                EditPanel(
                    draft = d,
                    apps = apps,
                    onChange = { editing = it },
                    onCancel = { editing = null },
                    onSave = {
                        val rule = d.toRule()
                        AutoRuleStore.upsertRule(ctx, rule)
                        // 内容变了，旧状态不再可信，清掉让下次 reconcile 按新规则重算
                        AutoScheduler.forget(ctx, rule.id)
                        AutoScheduler.rescheduleAll(ctx)
                        editing = null
                        reload()
                    }
                )
            }
        }

        // ---------- 操作按钮 ----------
        item {
            Row(Modifier.fillMaxWidth().padding(top = 12.dp)) {
                if (editing == null) {
                    Button(
                        onClick = { editing = Draft.new() },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Filled.Add, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("新建规则", fontSize = 12.sp)
                    }
                } else {
                    Spacer(Modifier.weight(1f))
                }
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = {
                        if (busy) return@Button
                        busy = true
                        resultText = null
                        AutoScheduler.reconcileAsync(ctx, force = true) { list ->
                            busy = false
                            resultText = if (list.isEmpty()) {
                                "没有任何规则需要执行（当前时段无规则，或全部已在目标状态）"
                            } else {
                                list.joinToString("\n") { (name, s) -> "$name：$s" }
                            }
                            reload()
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Filled.Refresh, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (busy) "执行中…" else "立即执行", fontSize = 12.sp)
                }
            }
        }

        resultText?.let { t ->
            item {
                Surface(
                    color = c.card,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
                ) {
                    Text(t, color = c.fg, fontSize = 11.sp, modifier = Modifier.padding(10.dp))
                }
            }
        }

        // ---------- 运行日志 ----------
        item {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                SectionTitle("运行日志")
                Spacer(Modifier.weight(1f))
                if (logs.isNotEmpty()) {
                    TextButton(onClick = {
                        AutoRuleStore.clearLogs(ctx)
                        reload()
                    }) { Text("清空", fontSize = 11.sp, color = c.dim) }
                }
            }
        }
        if (logs.isEmpty()) {
            item { Text("暂无执行记录", color = c.dim, fontSize = 11.sp) }
        }
        items(logs.take(20)) { lg ->
            val okColor = when {
                lg.ok == lg.total -> c.green
                lg.ok > 0 -> c.orange
                else -> c.red
            }
            Surface(
                color = c.card,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
            ) {
                Column(Modifier.padding(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            lg.ruleName,
                            color = c.fg,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text("${lg.ok}/${lg.total}", color = okColor, fontSize = 12.sp)
                    }
                    Text(
                        fmtTime(lg.time) + " · " + lg.message,
                        color = c.dim,
                        fontSize = 10.sp,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
            }
        }

        item { Spacer(Modifier.height(24.dp)) }
    }
}
/**
 * 分时段授权可选的目标 op。
 *
 * 固定这 12 项而不是全量：appops 列表有几百条，其中大量 op 在时段切换里毫无意义
 * （例如 READ_CLIPBOARD 这种瞬时行为），把用户丢进全量列表只会让他选错。
 */
private val TIME_OPS = listOf(
    "android:camera",
    "android:record_audio",
    "android:fine_location",
    "android:coarse_location",
    "android:read_contacts",
    "android:write_contacts",
    "android:read_calendar",
    "android:write_calendar",
    "android:read_call_log",
    "android:read_sms",
    "android:read_clipboard",
    "android:post_notification"
)

/** 编辑中的临时状态，与落盘的 [AutoRuleStore.TimeRule] 分离，取消时丢弃即可。 */
private data class Draft(
    val id: String,
    var name: String,
    var startMin: Int,
    var endMin: Int,
    var restoreOnEnd: Boolean,
    var actions: List<AutoRuleStore.OpAction>
) {
    fun toRule(): AutoRuleStore.TimeRule = AutoRuleStore.TimeRule(
        id = id,
        name = name.ifBlank { "未命名规则" },
        enabled = true,
        startMin = startMin,
        endMin = endMin,
        actions = actions,
        restoreOnEnd = restoreOnEnd
    )

    companion object {
        fun new(): Draft {
            return Draft(
                id = "r_" + System.currentTimeMillis(),
                name = "新规则",
                startMin = 22 * 60,
                endMin = 7 * 60,
                restoreOnEnd = true,
                actions = emptyList()
            )
        }

        fun from(r: AutoRuleStore.TimeRule): Draft = Draft(
            id = r.id,
            name = r.name,
            startMin = r.startMin,
            endMin = r.endMin,
            restoreOnEnd = r.restoreOnEnd,
            actions = r.actions
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EditPanel(
    draft: Draft,
    apps: List<AppItem>,
    onChange: (Draft) -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit
) {
    val c = LocalEggColors.current
    // 时间用「小时/分钟」步进而不是滚动选择器：跨零点规则靠小时为 0 明确表达，步进更不容易点错。
    Surface(
        color = c.card,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
    ) {
        Column(Modifier.padding(12.dp)) {
            Text("规则设置", color = c.fg, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            OutlinedTextField(
                value = draft.name,
                onValueChange = { onChange(draft.copy(name = it)) },
                label = { Text("规则名称", fontSize = 11.sp) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
            )
            TimeRow("开始", draft.startMin) { onChange(draft.copy(startMin = it)) }
            TimeRow("结束", draft.endMin) { onChange(draft.copy(endMin = it)) }
            if (draft.startMin > draft.endMin) {
                Text(
                    "跨零点：" + AutoRuleStore.TimeRule(
                        draft.id, draft.name, true, draft.startMin, draft.endMin, emptyList()
                    ).rangeText(),
                    color = c.accent,
                    fontSize = 10.sp
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("时段结束恢复默认", color = c.fg, fontSize = 12.sp)
                    Text(
                        "关闭则时段结束后保留授权状态",
                        color = c.dim,
                        fontSize = 10.sp
                    )
                }
                Switch(
                    checked = draft.restoreOnEnd,
                    onCheckedChange = { onChange(draft.copy(restoreOnEnd = it)) }
                )
            }

            Text(
                "1. 选择权限（决定要改哪个 op）",
                color = c.dim,
                fontSize = 11.sp,
                modifier = Modifier.padding(top = 8.dp)
            )
            var pickOp by remember { mutableStateOf(TIME_OPS.first()) }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(vertical = 4.dp)
            ) {
                TIME_OPS.forEach { op ->
                    val on = pickOp == op
                    Surface(
                        color = if (on) c.accent.copy(alpha = 0.18f) else c.bg,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.clickable { pickOp = op }
                    ) {
                        Text(
                            AutoTemplate.GAME.opLabel(op),
                            color = if (on) c.accent else c.fg,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            Text(
                "2. 选择目标状态",
                color = c.dim,
                fontSize = 11.sp,
                modifier = Modifier.padding(top = 4.dp)
            )
            var pickMode by remember { mutableStateOf(AutoRuleStore.OpMode.IGNORE) }
            Row(Modifier.padding(vertical = 4.dp)) {
                AutoRuleStore.OpMode.entries.forEach { m ->
                    val on = pickMode == m
                    Surface(
                        color = if (on) c.accent.copy(alpha = 0.18f) else c.bg,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.padding(end = 6.dp).clickable { pickMode = m }
                    ) {
                        Text(
                            m.label,
                            color = if (on) c.accent else c.fg,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            Text(
                "3. 选择应用（点一下加入规则）",
                color = c.dim,
                fontSize = 11.sp,
                modifier = Modifier.padding(top = 4.dp)
            )
            LazyRow(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                items(apps.take(40)) { app ->
                    val picked = draft.actions.any {
                        it.pkg == app.packageName && it.op == pickOp && it.mode == pickMode
                    }
                    Surface(
                        color = if (picked) c.accent.copy(alpha = 0.18f) else c.bg,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .padding(end = 6.dp)
                            .clickable {
                                if (picked) {
                                    // 再点一次就是撤销这一条，避免只能靠删整条规则来纠错
                                    onChange(draft.copy(actions = draft.actions.filterNot {
                                        it.pkg == app.packageName && it.op == pickOp && it.mode == pickMode
                                    }))
                                } else {
                                    onChange(draft.copy(actions = draft.actions + AutoRuleStore.OpAction(
                                        pkg = app.packageName,
                                        appLabel = app.label,
                                        op = pickOp,
                                        opLabel = AutoTemplate.GAME.opLabel(pickOp),
                                        mode = pickMode
                                    )))
                                }
                            }
                    ) {
                        Text(
                            app.label,
                            color = if (picked) c.accent else c.fg,
                            fontSize = 11.sp,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            // 已加入的条目逐条可删，保存前用户能看清到底会改哪些东西
            if (draft.actions.isNotEmpty()) {
                Text(
                    "已加入 ${draft.actions.size} 项",
                    color = c.fg,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(top = 6.dp)
                )
                draft.actions.forEachIndexed { idx, a ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "${a.appLabel} · ${a.opLabel} → ${a.mode.label}",
                            color = c.dim,
                            fontSize = 10.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = {
                            onChange(draft.copy(actions = draft.actions.filterIndexed { i, _ -> i != idx }))
                        }) { Text("删", fontSize = 11.sp, color = c.red) }
                    }
                }
            }

            Row(Modifier.padding(top = 8.dp)) {
                TextButton(onClick = onCancel) { Text("取消", fontSize = 12.sp, color = c.dim) }
                Spacer(Modifier.weight(1f))
                Button(
                    onClick = onSave,
                    enabled = draft.actions.isNotEmpty()
                ) { Text("保存规则", fontSize = 12.sp) }
            }
        }
    }
}

/** 单个时间步进行：小时 ±1、分钟 ±5，分钟跨 60 自动进位。 */
@Composable
private fun TimeRow(label: String, minute: Int, onChange: (Int) -> Unit) {
    val c = LocalEggColors.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, color = c.fg, fontSize = 12.sp, modifier = Modifier.width(36.dp))
        StepBtn("−") { onChange((minute - 60 + 1440) % 1440) }
        Text(
            "%02d:%02d".format(minute / 60, minute % 60),
            color = c.fg,
            fontSize = 15.sp,
            modifier = Modifier.width(56.dp),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
        StepBtn("+") { onChange((minute + 60) % 1440) }
        Spacer(Modifier.width(10.dp))
        StepBtn("−5") { onChange((minute - 5 + 1440) % 1440) }
        StepBtn("+5") { onChange((minute + 5) % 1440) }
    }
}

@Composable
private fun StepBtn(text: String, onClick: () -> Unit) {
    val c = LocalEggColors.current
    Surface(
        color = c.bg,
        shape = RoundedCornerShape(6.dp),
        modifier = Modifier.padding(horizontal = 2.dp).clickable(onClick = onClick)
    ) {
        Text(text, color = c.fg, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
    }
}

private fun fmtTime(ms: Long): String {
    val f = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
    return f.format(java.util.Date(ms))
}
