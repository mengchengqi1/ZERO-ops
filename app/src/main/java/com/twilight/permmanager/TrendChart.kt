package com.twilight.permmanager

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/* ============================ 权限趋势图 ============================ */

/**
 * 某一天的聚合数据。
 * [granted] 当天新增（授予）数量，[revoked] 当天减少（撤销等）数量。
 */
internal data class DayPoint(
    val dayStart: Long,
    val granted: Int,
    val revoked: Int
) {
    /** 当天变动总量。 */
    val total: Int get() = granted + revoked
}

private val DAY_KEY_FMT = SimpleDateFormat("yyyyMMdd", Locale.CHINA)
private val DAY_FMT = SimpleDateFormat("M月d日 EEEE", Locale.CHINA)
private val SHORT_FMT = SimpleDateFormat("MM-dd", Locale.CHINA)

/**
 * 把权限变更历史按自然日聚合成 [maxDays] 天的时间序列（含今天）。
 * 缺失的日期补 0，保证横轴连续、折线不跳变。
 */
internal fun aggregateHistory(
    items: List<HistoryItem>,
    maxDays: Int = 14
): List<DayPoint> {
    val grantedMap = HashMap<String, Int>()
    val revokedMap = HashMap<String, Int>()
    for (it in items) {
        val key = DAY_KEY_FMT.format(Date(it.timeMillis))
        if (it.type == ChangeType.GRANTED) {
            grantedMap[key] = (grantedMap[key] ?: 0) + 1
        } else {
            revokedMap[key] = (revokedMap[key] ?: 0) + 1
        }
    }
    val cal = Calendar.getInstance()
    cal.set(Calendar.HOUR_OF_DAY, 0)
    cal.set(Calendar.MINUTE, 0)
    cal.set(Calendar.SECOND, 0)
    cal.set(Calendar.MILLISECOND, 0)
    val todayStart = cal.timeInMillis

    val out = ArrayList<DayPoint>(maxDays)
    for (offset in (maxDays - 1) downTo 0) {
        cal.timeInMillis = todayStart
        cal.add(Calendar.DAY_OF_YEAR, -offset)
        val dayStart = cal.timeInMillis
        val key = DAY_KEY_FMT.format(Date(dayStart))
        out.add(
            DayPoint(
                dayStart = dayStart,
                granted = grantedMap[key] ?: 0,
                revoked = revokedMap[key] ?: 0
            )
        )
    }
    return out
}

/** 完整日期文案。 */
internal fun formatDay(dayStart: Long): String = DAY_FMT.format(Date(dayStart))

/** 简短日期，横轴刻度用。 */
internal fun formatShortDay(dayStart: Long): String = SHORT_FMT.format(Date(dayStart))

/**
 * 大尺寸权限趋势折线图。
 * 按住并左右滑动时出现竖向细虚线，顶部显示该天日期与增减数量。
 */
@Composable
internal fun TrendChart(
    points: List<DayPoint>,
    modifier: Modifier = Modifier,
    height: Dp = 240.dp
) {
    val c = LocalEggColors.current
    var selected by remember { mutableStateOf<Int?>(null) }

    val peak = points.maxOfOrNull { max(it.granted, it.revoked) } ?: 0
    val axisMax = if (peak <= 0) 4f else peak * 1.25f + 1f

    Column(modifier = modifier.fillMaxWidth()) {
        // 顶部读数区
        Row(
            Modifier.fillMaxWidth().height(28.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val sel = selected
            if (sel == null) {
                LegendDot(c.accent)
                Text("新增", fontSize = 12.sp, color = c.dim)
                Spacer(Modifier.width(10.dp))
                LegendDot(c.orange)
                Text("减少", fontSize = 12.sp, color = c.dim)
                Spacer(Modifier.width(12.dp))
                Text(
                    "按住图表左右滑动查看每日明细",
                    fontSize = 11.sp,
                    color = c.dim.copy(alpha = 0.75f)
                )
            } else {
                val p = points.getOrNull(sel)
                if (p != null) {
                    Text(
                        formatDay(p.dayStart),
                    fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = c.fg
                    )
                    Spacer(Modifier.width(10.dp))
                    Text("+${p.granted}", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = c.accent)
                    Spacer(Modifier.width(8.dp))
                    Text("-${p.revoked}", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = c.orange)
                }
            }
        }
        Spacer(Modifier.height(6.dp))

        Box(
            Modifier
                .fillMaxWidth()
                .height(height)
                .clip(RoundedCornerShape(16.dp))
                .background(c.bg.copy(alpha = 0.55f))
                .pointerInput(points.size) {
                    detectTapGestures(
                        onPress = {
                            selected = nearestIndex(it.x, size.width.toFloat(), points.size)
                            tryAwaitRelease()
                            selected = null
                        }
                    )
                }
                .pointerInput(points.size) {
                    detectHorizontalDragGestures(
                        onDragStart = { off ->
                            selected = nearestIndex(off.x, size.width.toFloat(), points.size)
                        },
                        onHorizontalDrag = { change, _ ->
                            selected = nearestIndex(
                                change.position.x,
                                size.width.toFloat(),
                                points.size
                            )
                        },
                        onDragEnd = { selected = null },
                        onDragCancel = { selected = null }
                    )
                }
        ) {
            Canvas(Modifier.fillMaxWidth().height(height)) {
                if (points.size < 2) return@Canvas
                val padL = 34.dp.toPx()
                val padR = 10.dp.toPx()
                val padT = 12.dp.toPx()
                val padB = 22.dp.toPx()
                val plotW = size.width - padL - padR
                val plotH = size.height - padT - padB
                if (plotW <= 0f || plotH <= 0f) return@Canvas

                fun xOf(i: Int): Float = padL + plotW * i / (points.size - 1).toFloat()
                fun yOf(v: Int): Float = padT + plotH * (1f - v / axisMax)

                // 横向网格
                for (g in 0..4) {
                    val y = padT + plotH * g / 4f
                    drawLine(
                        color = c.divider.copy(alpha = 0.55f),
                        start = Offset(padL, y),
                        end = Offset(size.width - padR, y),
                        strokeWidth = 1f
                    )
                }

                // 新增面积渐变
                val fillPath = Path()
                fillPath.moveTo(xOf(0), padT + plotH)
                points.forEachIndexed { i, p -> fillPath.lineTo(xOf(i), yOf(p.granted)) }
                fillPath.lineTo(xOf(points.lastIndex), padT + plotH)
                fillPath.close()
                drawPath(
                    path = fillPath,
                    brush = Brush.verticalGradient(
                        listOf(c.accent.copy(alpha = 0.22f), Color.Transparent),
                        startY = padT,
                        endY = padT + plotH
                    )
                )

                // 新增折线
                val grantedPath = Path()
                points.forEachIndexed { i, p ->
                    val x = xOf(i)
                    val y = yOf(p.granted)
                    if (i == 0) grantedPath.moveTo(x, y) else grantedPath.lineTo(x, y)
                }
                drawPath(
                    path = grantedPath,
                    color = c.accent,
                    style = Stroke(width = 2.6.dp.toPx(), cap = StrokeCap.Round)
                )

                // 减少折线
                val revokedPath = Path()
                points.forEachIndexed { i, p ->
                    val x = xOf(i)
                    val y = yOf(p.revoked)
                    if (i == 0) revokedPath.moveTo(x, y) else revokedPath.lineTo(x, y)
                }
                drawPath(
                    path = revokedPath,
                    color = c.orange,
                    style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
                )

                // 数据点
                points.forEachIndexed { i, p ->
                    drawCircle(
                        c.accent,
                        radius = 2.4.dp.toPx(),
                        center = Offset(xOf(i), yOf(p.granted))
                    )
                    drawCircle(
                        c.orange,
                        radius = 2.dp.toPx(),
                        center = Offset(xOf(i), yOf(p.revoked))
                    )
                }

                // 选中态虚线 + 高亮点
                val sel = selected
                if (sel != null && sel in points.indices) {
                    val p = points[sel]
                    val x = xOf(sel)
                    drawLine(
                        color = c.fg.copy(alpha = 0.55f),
                        start = Offset(x, padT),
                        end = Offset(x, padT + plotH),
                        strokeWidth = 1.2.dp.toPx(),
                        pathEffect = PathEffect.dashPathEffect(
                            floatArrayOf(4.dp.toPx(), 4.dp.toPx()),
                            0f
                        )
                    )
                    drawCircle(c.accent, radius = 4.5.dp.toPx(), center = Offset(x, yOf(p.granted)))
                    drawCircle(c.bg, radius = 2.dp.toPx(), center = Offset(x, yOf(p.granted)))
                    drawCircle(c.orange, radius = 4.dp.toPx(), center = Offset(x, yOf(p.revoked)))
                    drawCircle(c.bg, radius = 1.8.dp.toPx(), center = Offset(x, yOf(p.revoked)))
                }
            }
        }

        // 横轴首尾
        Spacer(Modifier.height(4.dp))
        if (points.isNotEmpty()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(formatShortDay(points.first().dayStart), fontSize = 10.sp, color = c.dim)
                Text(formatShortDay(points.last().dayStart), fontSize = 10.sp, color = c.dim)
            }
        }
    }
}

/** 图例小圆点。 */
@Composable
private fun LegendDot(color: Color) {
    Box(
        Modifier
            .size(7.dp)
            .clip(RoundedCornerShape(50))
            .background(color)
    )
    Spacer(Modifier.width(4.dp))
}

/** 触点横坐标换算成最近日期索引，与 Canvas 内边距比例保持一致。 */
private fun nearestIndex(x: Float, width: Float, count: Int): Int {
    if (count <= 1 || width <= 0f) return 0
    val padL = width * 0.06f
    val padR = width * 0.02f
    val plotW = width - padL - padR
    if (plotW <= 0f) return 0
    var ratio = (x - padL) / plotW
    if (ratio < 0f) ratio = 0f
    if (ratio > 1f) ratio = 1f
    return (ratio * (count - 1)).roundToInt().coerceIn(0, count - 1)
}