package com.twilight.permmanager

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 自动化规则数据层：分时段授权与权限模板共用。
 *
 * 设计原则：
 *  1. 只存“意图”，不存执行结果。规则是「在某个时段把某些 app 的某些 op 设为某模式」，
 *     具体能不能生效由 [AutoRunner] 执行时用读回校验判定，ROM 拒绝会如实汇报，不假装成功。
 *  2. 规则落盘用 SharedPreferences + JSON，与 Store 同风格，不引入 Room。
 */
object AutoRuleStore {

    private const val PREF = "auto_rules"
    private const val KEY_RULES = "rules"
    private const val KEY_LOG = "run_log"
    private const val MAX_LOG = 100

    private fun sp(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    /** AppOps 模式，对应 `appops set <pkg> <op> <mode>` 的第三个参数。 */
    enum class OpMode(val cmd: String, val label: String) {
        ALLOW("allow", "允许"),
        IGNORE("ignore", "禁止"),
        DEFAULT("default", "默认");

        companion object {
            fun of(name: String?): OpMode =
                entries.firstOrNull { it.name == name } ?: DEFAULT
        }
    }

    /** 一条「目标应用 + 权限 op + 目标模式」的指令。 */
    data class OpAction(
        val pkg: String,
        val appLabel: String,
        val op: String,
        val opLabel: String,
        val mode: OpMode
    )

    /** 一条分时段规则：在 [startMin] ~ [endMin]（当天零点起的分钟数）内套用 [actions]。 */
    data class TimeRule(
        val id: String,
        val name: String,
        val enabled: Boolean,
        val startMin: Int,
        val endMin: Int,
        val actions: List<OpAction>,
        /** 时段结束后是否把改动过的 op 恢复为 default。 */
        val restoreOnEnd: Boolean = true
    ) {
        /** 是否覆盖当前时刻；start > end 视为跨零点（例如 23:00–07:00）。 */
        fun covers(nowMin: Int): Boolean =
            if (startMin <= endMin) nowMin in startMin..endMin
            else nowMin >= startMin || nowMin <= endMin

        fun rangeText(): String = "${fmt(startMin)} – ${fmt(endMin)}"

        private fun fmt(m: Int): String = "%02d:%02d".format(m / 60, m % 60)
    }

    /** 一次执行的记录，用于在界面上如实展示成败。 */
    data class RunLog(
        val time: Long,
        val ruleName: String,
        val total: Int,
        val ok: Int,
        val rejected: Int,
        val message: String
    )

    // ---------- 读写 ----------

    fun loadRules(ctx: Context): List<TimeRule> {
        val s = sp(ctx).getString(KEY_RULES, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(s)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val acts = o.optJSONArray("actions") ?: JSONArray()
                val actions = (0 until acts.length()).mapNotNull { j ->
                    val a = acts.optJSONObject(j) ?: return@mapNotNull null
                    OpAction(
                        pkg = a.optString("pkg"),
                        appLabel = a.optString("appLabel"),
                        op = a.optString("op"),
                        opLabel = a.optString("opLabel"),
                        mode = OpMode.of(a.optString("mode"))
                    )
                }
                TimeRule(
                    id = o.optString("id"),
                    name = o.optString("name"),
                    enabled = o.optBoolean("enabled", true),
                    startMin = o.optInt("startMin", 0),
                    endMin = o.optInt("endMin", 0),
                    actions = actions,
                    restoreOnEnd = o.optBoolean("restoreOnEnd", true)
                )
            }
        }.getOrDefault(emptyList())
    }

    fun saveRules(ctx: Context, rules: List<TimeRule>) {
        val arr = JSONArray()
        rules.forEach { r ->
            val acts = JSONArray()
            r.actions.forEach { a ->
                acts.put(
                    JSONObject().apply {
                        put("pkg", a.pkg)
                        put("appLabel", a.appLabel)
                        put("op", a.op)
                        put("opLabel", a.opLabel)
                        put("mode", a.mode.name)
                    }
                )
            }
            arr.put(
                JSONObject().apply {
                    put("id", r.id)
                    put("name", r.name)
                    put("enabled", r.enabled)
                    put("startMin", r.startMin)
                    put("endMin", r.endMin)
                    put("restoreOnEnd", r.restoreOnEnd)
                    put("actions", acts)
                }
            )
        }
        sp(ctx).edit().putString(KEY_RULES, arr.toString()).apply()
    }

    fun upsertRule(ctx: Context, rule: TimeRule) {
        val all = loadRules(ctx).toMutableList()
        val idx = all.indexOfFirst { it.id == rule.id }
        if (idx >= 0) all[idx] = rule else all.add(rule)
        saveRules(ctx, all)
    }

    fun deleteRule(ctx: Context, id: String) {
        saveRules(ctx, loadRules(ctx).filterNot { it.id == id })
    }

    // ---------- 执行日志 ----------

    fun loadLogs(ctx: Context): List<RunLog> {
        val s = sp(ctx).getString(KEY_LOG, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(s)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                RunLog(
                    time = o.optLong("time"),
                    ruleName = o.optString("rule"),
                    total = o.optInt("total"),
                    ok = o.optInt("ok"),
                    rejected = o.optInt("rejected"),
                    message = o.optString("msg")
                )
            }
        }.getOrDefault(emptyList())
    }

    fun appendLog(ctx: Context, log: RunLog) {
        val all = loadLogs(ctx).toMutableList()
        all.add(0, log)
        val arr = JSONArray()
        all.take(MAX_LOG).forEach { l ->
            arr.put(
                JSONObject().apply {
                    put("time", l.time)
                    put("rule", l.ruleName)
                    put("total", l.total)
                    put("ok", l.ok)
                    put("rejected", l.rejected)
                    put("msg", l.message)
                }
            )
        }
        sp(ctx).edit().putString(KEY_LOG, arr.toString()).apply()
    }

    fun clearLogs(ctx: Context) {
        sp(ctx).edit().remove(KEY_LOG).apply()
    }
}
