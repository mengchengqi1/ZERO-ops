package com.twilight.permmanager

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 自动化执行层。
 *
 * 设计原则（与 [AutoRuleStore] 的分工）：
 *  - [AutoRuleStore] 只存「意图」：谁、在什么时段、把哪个 op 设成什么模式；
 *  - [AutoRunner] 负责真正下发并**读回校验**，把 Ok / Rejected / Failed 如实统计后写日志。
 *
 * 为什么不用 ShellExecutor.exec 直接下发：
 * `PermRepo.setOpModeVerified` 会在 appops set 之后读回实际模式再比对。
 * 部分 ROM 对不支持写入的 op 会静默返回 0（退出码 0 但实际没改），
 * 只看退出码会把失败当成功，日志就成了假的。
 */
object AutoRunner {

    /** 一次执行的结果汇总。 */
    data class Result(
        val total: Int,
        val ok: Int,
        val rejected: Int,
        val failed: Int,
        val details: List<Pair<String, String>>  // appLabel/opLabel -> 说明
    ) {
        val allOk: Boolean get() = total > 0 && ok == total
        /** 给 toast / 日志用的一句话摘要。 */
        fun summary(): String = when {
            total == 0 -> "没有需要执行的项目"
            ok == total -> "全部成功（$ok/$total）"
            else -> "成功 $ok/$total" +
                (if (rejected > 0) "，被系统拒绝 $rejected" else "") +
                (if (failed > 0) "，失败 $failed" else "")
        }
    }

    /**
     * 按下发动作逐条执行。
     *
     * @param actions 待下发的 op 动作列表
     * @param ruleName 日志里显示的名字（模板名或规则名）
     * @param log 是否写执行日志（时段结束时的自动恢复可以不写，避免刷屏）
     */
    suspend fun runActions(
        ctx: Context,
        actions: List<AutoRuleStore.OpAction>,
        ruleName: String,
        log: Boolean = true
    ): Result = withContext(Dispatchers.IO) {
        var ok = 0
        var rejected = 0
        var failed = 0
        val details = mutableListOf<Pair<String, String>>()

        for (a in actions) {
            val r = runCatching { PermRepo.setOpModeVerified(a.pkg, a.op, a.mode.cmd) }
                .getOrElse { OpSetResult.Failed(it.message ?: it.javaClass.simpleName) }
            when (r) {
                is OpSetResult.Ok -> {
                    ok++
                    details += (a.appLabel to "${a.opLabel} → ${a.mode.label} 已生效")
                }
                is OpSetResult.Rejected -> {
                    rejected++
                    // 如实记录系统给的实际值，不粉饰成成功。
                    details += (a.appLabel to "${a.opLabel} 被拒绝（系统实际为 ${r.actual}）")
                }
                is OpSetResult.Failed -> {
                    failed++
                    details += (a.appLabel to "${a.opLabel} 失败：${r.reason}")
                }
            }
        }

        val res = Result(actions.size, ok, rejected, failed, details)
        if (log && actions.isNotEmpty()) {
            AutoRuleStore.appendLog(
                ctx,
                AutoRuleStore.RunLog(
                    time = System.currentTimeMillis(),
                    ruleName = ruleName,
                    total = res.total,
                    ok = res.ok,
                    rejected = res.rejected,
                    message = res.summary()
                )
            )
        }
        res
    }

    /** 执行一条分时段规则（进入时段）。 */
    suspend fun enterRule(ctx: Context, rule: AutoRuleStore.TimeRule): Result =
        runActions(ctx, rule.actions, "时段开始 · ${rule.name}")

    /** 时段结束时把该规则涉及的 op 全部恢复为默认。 */
    suspend fun leaveRule(ctx: Context, rule: AutoRuleStore.TimeRule): Result {
        if (!rule.restoreOnEnd) return Result(0, 0, 0, 0, emptyList())
        val restore = rule.actions.map { it.copy(mode = AutoRuleStore.OpMode.DEFAULT) }
        return runActions(ctx, restore, "时段结束 · ${rule.name}")
    }

    /**
     * 判断规则当前应处于「生效中」还是「已结束」。
     * [AutoRuleStore.TimeRule.covers] 已处理跨零点（如 23:00–07:00）。
     */
    fun isActive(rule: AutoRuleStore.TimeRule, nowMin: Int): Boolean =
        rule.enabled && rule.covers(nowMin)

    /** 当前分钟数（0..1439），用于时段判断。 */
    fun nowMinute(): Int {
        val cal = java.util.Calendar.getInstance()
        return cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
    }
}

/**
 * 一键权限模板：游戏 / 隐私 / 工作。
 *
 * 每个模板是一个「op 目标模式」的集合，用户在每个模板页里勾选要作用的应用，
 * 执行时按 [AutoTemplate.build] 展开成具体的 [AutoRuleStore.OpAction]。
 *
 * op 名全部取自 [PermRepo.PERM_TO_OP] 或经 [PermRepo.readOpMode] 实测存在于 Android 14
 * 的 appops 列表，避免写出 ROM 不认的 op 导致整批被拒。
 */
enum class AutoTemplate(
    val title: String,
    val subtitle: String,
    /** op 名 -> 目标模式，按顺序作为展示顺序 */
    val spec: List<Pair<String, AutoRuleStore.OpMode>>
) {
    GAME(
        title = "游戏模式",
        subtitle = "放开游戏必需的相机/麦克风，收紧后台定位",
        spec = listOf(
            "CAMERA" to AutoRuleStore.OpMode.ALLOW,
            "RECORD_AUDIO" to AutoRuleStore.OpMode.ALLOW,
            "FINE_LOCATION" to AutoRuleStore.OpMode.IGNORE,
            "COARSE_LOCATION" to AutoRuleStore.OpMode.IGNORE
        )
    ),
    PRIVACY(
        title = "隐私模式",
        subtitle = "禁用相机、麦克风、定位与通讯录",
        spec = listOf(
            "CAMERA" to AutoRuleStore.OpMode.IGNORE,
            "RECORD_AUDIO" to AutoRuleStore.OpMode.IGNORE,
            "FINE_LOCATION" to AutoRuleStore.OpMode.IGNORE,
            "COARSE_LOCATION" to AutoRuleStore.OpMode.IGNORE,
            "READ_CONTACTS" to AutoRuleStore.OpMode.IGNORE,
            "WRITE_CONTACTS" to AutoRuleStore.OpMode.IGNORE
        )
    ),
    WORK(
        title = "工作模式",
        subtitle = "放开通讯录与日历，收紧影音娱乐权限",
        spec = listOf(
            "READ_CONTACTS" to AutoRuleStore.OpMode.ALLOW,
            "WRITE_CONTACTS" to AutoRuleStore.OpMode.ALLOW,
            "READ_CALENDAR" to AutoRuleStore.OpMode.ALLOW,
            "WRITE_CALENDAR" to AutoRuleStore.OpMode.ALLOW,
            "CAMERA" to AutoRuleStore.OpMode.IGNORE,
            "RECORD_AUDIO" to AutoRuleStore.OpMode.IGNORE
        )
    );

    /** op 名 -> 中文名，优先用 PermZh 的权限名反查，没有则显示原 op 名。 */
    fun opLabel(op: String): String {
        val perm = PermRepo.PERM_TO_OP.entries.firstOrNull { it.value == op }?.key
        return if (perm != null) PermZh.permName(perm) else op
    }

    /** 把选中的应用展开成可下发的动作列表。 */
    fun build(pkgToLabel: Map<String, String>): List<AutoRuleStore.OpAction> =
        pkgToLabel.flatMap { (pkg, label) ->
            spec.map { (op, mode) ->
                AutoRuleStore.OpAction(
                    pkg = pkg,
                    appLabel = label,
                    op = op,
                    opLabel = opLabel(op),
                    mode = mode
                )
            }
        }

    companion object {
        fun of(name: String?): AutoTemplate? = entries.firstOrNull { it.name == name }
    }
}
