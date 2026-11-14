package com.twilight.permmanager

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 本地存储：用 SharedPreferences 存 JSON，避免引入 Room 带来的注解处理器与编译开销。
 * 存两类数据：
 *  1. 每个包的权限快照（用于对比与变更历史）
 *  2. 变更历史列表（最多保留 500 条）
 */
object Store {

    private const val PREF = "perm_store"
    private const val KEY_SNAPSHOT = "snapshot_"   // + packageName
    private const val KEY_HISTORY = "history"
    private const val MAX_HISTORY = 500

    private fun sp(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    // ---------- 权限快照 ----------

    /** 保存某包当前的已授权权限集合 */
    fun saveSnapshot(ctx: Context, pkg: String, perms: Set<String>) {
        sp(ctx).edit().putString(KEY_SNAPSHOT + pkg, JSONArray(perms.toList()).toString()).commit()
    }

    /** 读取某包上次保存的权限集合，没有则返回 null */
    fun loadSnapshot(ctx: Context, pkg: String): Set<String>? {
        val s = sp(ctx).getString(KEY_SNAPSHOT + pkg, null) ?: return null
        return runCatching {
            val arr = JSONArray(s)
            (0 until arr.length()).map { arr.getString(it) }.toSet()
        }.getOrNull()
    }

    /** 列出所有有快照的包名 */
    fun snapshotPackages(ctx: Context): List<String> =
        sp(ctx).all.keys.filter { it.startsWith(KEY_SNAPSHOT) }.map { it.removePrefix(KEY_SNAPSHOT) }

    // ---------- 变更历史 ----------

    fun appendHistory(ctx: Context, items: List<HistoryItem>) {
        if (items.isEmpty()) return
        val all = readHistory(ctx).toMutableList()
        all.addAll(0, items)   // 新的在前
        val trimmed = all.take(MAX_HISTORY)
        val arr = JSONArray()
        trimmed.forEach { h ->
            arr.put(
                JSONObject().apply {
                    put("pkg", h.packageName)
                    put("app", h.appLabel)
                    put("perm", h.permission)
                    put("permLabel", h.permLabel)
                    put("type", h.type.name)
                    put("time", h.timeMillis)
                }
            )
        }
        sp(ctx).edit().putString(KEY_HISTORY, arr.toString()).commit()
    }

    fun readHistory(ctx: Context): List<HistoryItem> {
        val s = sp(ctx).getString(KEY_HISTORY, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(s)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                HistoryItem(
                    packageName = o.optString("pkg"),
                    appLabel = o.optString("app"),
                    permission = o.optString("perm"),
                    permLabel = o.optString("permLabel"),
                    type = runCatching { ChangeType.valueOf(o.optString("type")) }.getOrDefault(ChangeType.GRANTED),
                    timeMillis = o.optLong("time")
                )
            }
        }.getOrDefault(emptyList())
    }

    fun clearHistory(ctx: Context) {
        sp(ctx).edit().remove(KEY_HISTORY).apply()
    }

    // ---------- 偏好 ----------

    fun bool(ctx: Context, key: String, def: Boolean = false): Boolean =
        sp(ctx).getBoolean(key, def)

    fun setBool(ctx: Context, key: String, v: Boolean) {
        sp(ctx).edit().putBoolean(key, v).apply()
    }
}