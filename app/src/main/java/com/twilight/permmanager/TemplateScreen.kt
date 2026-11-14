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
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 一键权限模板页：游戏 / 隐私 / 工作。
 *
 * 三个模板共用这一个 Composable，差异只来自 [template] 参数的 spec。
 * 页面职责有两件事：
 *  1. 让用户勾选要作用的应用（本机已安装应用列表，可搜索）；
 *  2. 勾完后按 [AutoTemplate.build] 展开成 op 动作，交给 [AutoRunner.runActions] 下发，
 *     并把「成功 / 被系统拒绝 / 失败」的逐条结果如实展示在下方结果卡里。
 *
 * 为什么结果必须逐条展示而不是只弹一个「完成」：
 * appops 在不同 ROM 上对某些 op 会静默拒绝（写后读回不一致），
 * 只报总数会让用户以为全部生效，实际游戏里照样被要权限。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TemplateScreen(
    act: MainActivity,
    template: AutoTemplate,
    visible: Boolean = true
) {
    val c = LocalEggColors.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var apps by remember { mutableStateOf<List<AppItem>>(PermRepo.loadAppsCached(ctx) ?: emptyList()) }
    var loading by remember { mutableStateOf(apps.isEmpty()) }
    var query by remember { mutableStateOf("") }
    var picked by remember { mutableStateOf(setOf<String>()) }
    var running by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<AutoRunner.Result?>(null) }

    // 页面常驻架构：只在变为可见时加载，避免首次进 App 就扫全量应用。
    LaunchedEffect(visible) {
        if (!visible) return@LaunchedEffect
        if (apps.isEmpty()) {
            loading = true
            apps = withContext(Dispatchers.IO) { PermRepo.loadApps(ctx) }
            loading = false
        }
    }

    val shown = remember(apps, query) {
        if (query.isBlank()) apps
        else apps.filter { it.label.contains(query, true) || it.packageName.contains(query, true) }
    }

    if (loading) {
        Loading("读取应用列表…")
        return
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 14.dp)) {
        SectionTitle(template.title)
        Text(template.subtitle, color = c.dim, fontSize = 11.sp)

        // 模板会改动哪些权限，先摊开讲清楚，避免用户盲勾。
        RowBox(mod = Modifier.padding(top = 10.dp)) {
            Text("本模板会调整 ${template.spec.size} 项权限", color = c.fg, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(6.dp))
            template.spec.forEach { (op, mode) ->
                val zh = template.opLabel(op)
                Text(
                    "· $zh → ${mode.label}",
                    color = c.dim,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(vertical = 1.dp)
                )
            }
        }

        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            singleLine = true,
            placeholder = { Text("搜索应用", fontSize = 13.sp) },
            leadingIcon = { Icon(Icons.Filled.Search, null, tint = c.dim, modifier = Modifier.size(18.dp)) },
            modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
        )

        Row(
            Modifier.fillMaxWidth().padding(top = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "已选 ${picked.size} 个应用",
                color = c.dim,
                fontSize = 12.sp,
                modifier = Modifier.weight(1f)
            )
            Text(
                if (picked.isEmpty()) "全选" else "清空",
                color = c.accent,
                fontSize = 12.sp,
                modifier = Modifier
                    .clickable {
                        picked = if (picked.isEmpty()) shown.map { it.packageName }.toSet() else emptySet()
                    }
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            )
        }

        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(shown, key = { it.packageName }) { app ->
                val on = app.packageName in picked
                Surface(
                    color = if (on) c.accent.copy(alpha = 0.14f) else c.card,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().clickable {
                        picked = if (on) picked - app.packageName else picked + app.packageName
                    }
                ) {
                    Row(
                        Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AppIcon(app.icon, app.label.take(1))
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                app.label,
                                color = c.fg,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                app.packageName,
                                color = c.dim,
                                fontSize = 10.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (on) {
                            Icon(Icons.Filled.CheckCircle, null, tint = c.accent, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(8.dp)) }
        }

        // 结果卡：逐条如实展示，不粉饰。
        result?.let { r ->
            Surface(
                color = c.card,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)
            ) {
                Column(Modifier.padding(10.dp)) {
                    Text(r.summary(), color = if (r.allOk) c.green else c.orange, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    r.details.take(6).forEach { (app, msg) ->
                        Text("$app：$msg", color = c.dim, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (r.details.size > 6) {
                        Text("… 另有 ${r.details.size - 6} 条", color = c.dim, fontSize = 11.sp)
                    }
                }
            }
        }

        Button(
            onClick = {
                if (picked.isEmpty() || running) return@Button
                running = true
                result = null
                val map = apps.filter { it.packageName in picked }
                    .associate { it.packageName to it.label }
                val actions = template.build(map)
                scope.launch {
                    val r = AutoRunner.runActions(ctx, actions, "${template.title}模板")
                    result = r
                    running = false
                }
            },
            enabled = picked.isNotEmpty() && !running,
            modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)
        ) {
            Text(if (running) "正在下发…" else "应用模板到 ${picked.size} 个应用", fontSize = 13.sp)
        }
    }
}
