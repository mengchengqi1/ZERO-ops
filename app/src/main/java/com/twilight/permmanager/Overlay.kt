package com.twilight.permmanager

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 快捷功能打开的二级页面。
 *
 * 只列真正需要「占满一屏做事」的页面；危险权限、变更历史这类本来就有 Tab 的
 * 直接 switchTab 过去，不需要覆盖层，也就不会出现两个入口两套返回逻辑。
 */
internal enum class Overlay(val title: String, val sub: String) {
    GAME("游戏模式", "开启摄像头/麦克风，关闭定位"),
    PRIVACY("隐私模式", "摄像头/麦克风/定位/通讯录一并限制"),
    WORK("工作模式", "放开通讯录与日历，关闭相机麦克风"),
    SCRIPT("极客玩法", "自写脚本，按需/定时/常驻执行"),
    TIME_RULE("分时段授权", "到点自动改权限，结束后可恢复")
}

/**
 * 覆盖层容器。
 *
 * 结构上与主界面平级：主界面始终在组合树里（状态不丢），覆盖层叠在上层。
 * 返回键优先关覆盖层而不是退出 App —— 不用 BackHandler 的话，用户按返回会直接
 * 退到桌面，而视觉上他只是在一个二级页面里。
 */
@Composable
internal fun OverlayHost(act: MainActivity) {
    val o = act.overlayState.value ?: return
    val c = LocalEggColors.current
    // 只有覆盖层打开时才拦截返回键；关闭状态下这个 handler 被移除，不会影响正常退出。
    BackHandler(enabled = true) { act.closeOverlay() }
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = c.bg
    ) {
        Column(Modifier.fillMaxSize()) {
            // 自绘标题栏：沿用主界面 Header 的视觉重量，但只保留「返回 + 标题」两件事。
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(c.card)
                        .clickable { act.closeOverlay() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "返回",
                        tint = c.fg,
                        modifier = Modifier.size(19.dp)
                    )
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(o.title, fontSize = 19.sp, fontWeight = FontWeight.SemiBold, color = c.fg)
                    Text(o.sub, fontSize = 11.sp, color = c.dim, maxLines = 1)
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                // 三张页面都接受 visible 参数并遵循「变可见才加载」的约定，
                // 这里恒为 true：覆盖层存在即代表页面正在被看。
                when (o) {
                    Overlay.GAME -> TemplateScreen(act, AutoTemplate.GAME, true)
                    Overlay.PRIVACY -> TemplateScreen(act, AutoTemplate.PRIVACY, true)
                    Overlay.WORK -> TemplateScreen(act, AutoTemplate.WORK, true)
                    Overlay.SCRIPT -> ScriptScreen(act)
                    Overlay.TIME_RULE -> TimeRuleScreen(act, true)
                }
            }
            Spacer(Modifier.height(6.dp))
        }
    }
}
