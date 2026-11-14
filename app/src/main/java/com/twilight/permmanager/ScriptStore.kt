package com.twilight.permmanager

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 极客脚本：数据模型 + 本地存储。
 *
 * 存储沿用 Store 的做法（SharedPreferences 存 JSON），不引入 Room，
 * 与本项目其余模块保持一致，也避免注解处理器带来的编译开销。
 *
 * 安全边界（产品立场的一部分，勿擅自放宽）：
 *  - 不支持脚本导入 / 导出，不支持从网络拉取脚本；
 *  - 脚本只来自用户在本机手写。
 * 理由：本模块是全应用唯一「执行任意字符串」的入口，
 * 一旦允许外部来源注入，整个应用的信任模型就变了。
 */

/** 生效模式。 */
enum class ScriptMode(val label: String, val desc: String) {
    /** 开机自启常驻：前台服务 + 开机广播拉起，进程活着就一直挂着。 */
    PERSIST_BOOT("永久生效", "开机自动启动并常驻，重启手机后依然生效"),

    /** 仅生效一次：保存后手动点「运行」，跑完即止。 */
    ONCE("仅生效一次", "手动运行，跑一次即结束，可重复点击"),

    /** 定时生效：分「每 N 分钟循环」与「每天 HH:mm」两档。 */
    SCHEDULED("定时生效", "按间隔循环或每天固定时刻运行")
}

/** 单条脚本。 */
data class GeekScript(
    val id: String,
    val name: String,
    val body: String,
    val mode: ScriptMode = ScriptMode.ONCE,
    /** SCHEDULED 的循环档：间隔分钟数；<=0 表示不用此档。 */
    val intervalMinutes: Int = 0,
    /** SCHEDULED 的每日档："08:00" 形式；空串表示不用此档。 */
    val dailyAt: String = "",
    /** 是否启用（SCHEDULED / PERSIST_BOOT 需要判断；ONCE 忽略）。 */
    val enabled: Boolean = true,
    val lastRunAt: Long = 0L,
    val lastExitCode: Int = Int.MIN_VALUE,
    val lastOutput: String = "",
    /** 写入型脚本的自动回收时刻。0 表示无需回收。 */
    val restoreAt: Long = 0L,
    /**
     * 回收动作（shell 片段）。到点后执行，用来把脚本改过的全局状态还原。
     * 例：脚本禁了某 uid 联网，restore 就写放行。
     */
    val restoreBody: String = ""
) {
    /** 面向用户的一行触发摘要。 */
    fun triggerText(): String = when (mode) {
        ScriptMode.PERSIST_BOOT -> "开机自启常驻"
        ScriptMode.ONCE -> "手动运行"
        ScriptMode.SCHEDULED -> when {
            intervalMinutes > 0 -> "每 $intervalMinutes 分钟"
            dailyAt.isNotBlank() -> "每天 $dailyAt"
            else -> "未设定时间"
        }
    }
}

object ScriptStore {
    private const val PREF = "egg_geek_scripts"
    private const val KEY_LIST = "scripts"
    private const val KEY_SEEDED = "seeded_v1"

    private fun sp(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    // ---------------- 读写 ----------------

    fun load(ctx: Context): List<GeekScript> {
        val raw = sp(ctx).getString(KEY_LIST, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let(::fromJson)
            }
        }.getOrDefault(emptyList())
    }

    fun save(ctx: Context, list: List<GeekScript>) {
        val arr = JSONArray()
        list.forEach { arr.put(toJson(it)) }
        sp(ctx).edit().putString(KEY_LIST, arr.toString()).commit()
    }

    fun add(ctx: Context, s: GeekScript) {
        save(ctx, load(ctx) + s)
    }

    fun update(ctx: Context, s: GeekScript) {
        save(ctx, load(ctx).map { if (it.id == s.id) s else it })
    }

    fun delete(ctx: Context, id: String) {
        save(ctx, load(ctx).filterNot { it.id == id })
    }

    fun find(ctx: Context, id: String): GeekScript? = load(ctx).firstOrNull { it.id == id }

    /** 记录一次运行结果。 */
    fun recordRun(
        ctx: Context,
        id: String,
        exitCode: Int,
        output: String,
        runAt: Long = System.currentTimeMillis()
    ) {
        val list = load(ctx).map { s ->
            if (s.id != id) s else s.copy(
                lastRunAt = runAt,
                lastExitCode = exitCode,
                // 输出可能很长，只留尾部，避免 SharedPreferences 无限膨胀
                lastOutput = if (output.length > 4000) "…" + output.takeLast(4000) else output
            )
        }
        save(ctx, list)
    }

    // ---------------- 需要执行的脚本筛选 ----------------

    /** 开机 / 服务启动时应当立刻执行的脚本：PERSIST_BOOT 且 enabled。 */
    fun bootScripts(ctx: Context): List<GeekScript> =
        load(ctx).filter { it.enabled && it.mode == ScriptMode.PERSIST_BOOT }

    /**
     * 到点需要回收的脚本（restoreAt 已过期且未执行过）。
     * 这是「脚本改了全局状态、进程中途被杀」的自愈路径，
     * 不处理会留下永久性的断网 / 永久关掉的开关。
     */
    fun dueRestores(ctx: Context, now: Long = System.currentTimeMillis()): List<GeekScript> =
        load(ctx).filter { it.restoreAt in 1 until now && it.restoreBody.isNotBlank() }

    fun clearRestore(ctx: Context, id: String) {
        save(ctx, load(ctx).map { if (it.id == id) it.copy(restoreAt = 0L) else it })
    }

    // ---------------- JSON ----------------

    private fun toJson(s: GeekScript) = JSONObject().apply {
        put("id", s.id)
        put("name", s.name)
        put("body", s.body)
        put("mode", s.mode.name)
        put("intervalMinutes", s.intervalMinutes)
        put("dailyAt", s.dailyAt)
        put("enabled", s.enabled)
        put("lastRunAt", s.lastRunAt)
        put("lastExitCode", s.lastExitCode)
        put("lastOutput", s.lastOutput)
        put("restoreAt", s.restoreAt)
        put("restoreBody", s.restoreBody)
    }

    private fun fromJson(o: JSONObject) = GeekScript(
        id = o.optString("id"),
        name = o.optString("name"),
        body = o.optString("body"),
        mode = runCatching { ScriptMode.valueOf(o.optString("mode")) }
            .getOrDefault(ScriptMode.ONCE),
        intervalMinutes = o.optInt("intervalMinutes", 0),
        dailyAt = o.optString("dailyAt"),
        enabled = o.optBoolean("enabled", true),
        lastRunAt = o.optLong("lastRunAt", 0L),
        lastExitCode = o.optInt("lastExitCode", Int.MIN_VALUE),
        lastOutput = o.optString("lastOutput"),
        restoreAt = o.optLong("restoreAt", 0L),
        restoreBody = o.optString("restoreBody")
    )

    // ---------------- 首次种子 ----------------

    /**
     * 首次进入极客页时放一条示例脚本。
     * 只做「查询」，不写入任何状态，用户点运行也不会改变手机任何配置，
     * 目的是让人一眼看懂语法和输出形态，而不是给一个危险的默认动作。
     */
    fun seedIfNeeded(ctx: Context) {
        if (sp(ctx).getBoolean(KEY_SEEDED, false)) return
        if (load(ctx).isNotEmpty()) {
            sp(ctx).edit().putBoolean(KEY_SEEDED, true).apply()
            return
        }
        val demo = GeekScript(
            id = "seed_net_demo",
            name = "示例：查看某应用当前的 AppOps",
            body = "# 把下面的包名换成你要看的应用\n" +
                "# 本示例只读不写，不会改动任何设置\n" +
                "appops get com.mfcloudcalculate.networkdisk | head -20",
            mode = ScriptMode.ONCE
        )
        save(ctx, listOf(demo))
        sp(ctx).edit().putBoolean(KEY_SEEDED, true).apply()
    }
}