package com.twilight.permmanager

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 本地账户与积分体系。
 *
 * 设计约束（按用户要求）：
 *  - 无账户登录、无云端服务器，全部数据仅存活于本机 SharedPreferences。
 *  - 首次启动生成一个大小写字母 + 数字混合的账户 ID，之后固定不变。
 *  - 签到按「北京时间自然日」判重；断签则连续天数归 1。
 *  - 积分（点数）用于解锁两项进阶功能：5 分 → 权限体检，10 分 → 权限变更历史。
 *  - 使用历史只记录「非权限修改类」的操作（设置变更、体检、备份、恢复、签到）。
 */
object Account {

    private const val PREF = "egg_account"

    // ---- 键名 ----
    private const val K_ID = "account_id"
    private const val K_POINTS = "points"
    private const val K_EXP = "exp"
    private const val K_SIGN_STREAK = "sign_streak"
    private const val K_SIGN_TOTAL = "sign_total"
    private const val K_LAST_SIGN = "last_sign_day"      // yyyy-MM-dd（北京时间）
    private const val K_SIGN_DAYS = "sign_days"           // JSONArray，记录签到过的日期
    private const val K_USAGE = "usage_history"           // JSONArray
    private const val K_PRIVACY_ACCEPTED = "privacy_accepted"

    // ---- 积分解锁门槛 ----
    const val UNLOCK_HEALTH_CHECK = 5
    const val UNLOCK_CHANGE_HISTORY = 10

    // ---- 单次签到奖励（与设计图一致）----
    const val SIGN_REWARD_POINTS = 10
    const val SIGN_REWARD_EXP = 5

    /** 一次签到的结果。 */
    data class SignResult(
        val ok: Boolean,
        val reason: String,
        val streak: Int,
        val total: Int,
        val points: Int,
        val exp: Int
    )

    /** 使用历史条目。 */
    data class UsageEvent(
        val timeMillis: Long,
        val category: String,   // 签到 / 设置 / 体检 / 备份 / 恢复 / 其他
        val detail: String
    )

    private fun sp(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    // ==================== 账户 ID ====================

    /**
     * 取账户 ID；不存在则现场生成一个并持久化。
     * 格式：EGG- 前缀 + 12 位大小写字母与数字混合。
     * 字符集刻意去掉了易混淆的 0/O/1/I/l，降低用户口述/抄写错误率。
     */
    fun accountId(ctx: Context): String {
        val p = sp(ctx)
        val cached = p.getString(K_ID, null)
        if (!cached.isNullOrEmpty()) return cached
        val generated = "EGG-" + randomCode(12)
        p.edit().putString(K_ID, generated).commit()
        return generated
    }

    /**
     * 展示用账户号：统一以 ZERO- 开头。
     * 底层存储的历史账号可能带 EGG- 旧前缀，这里剥离后重新加 ZERO- 前缀，
     * 保证界面展示一致，同时不改动已落盘的 account_id（备份、迁移均依赖原值）。
     */
    fun displayId(ctx: Context): String {
        val raw = accountId(ctx)
        val body = raw.removePrefix("EGG-").removePrefix("ZERO-")
        return "ZERO-" + body
    }

    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789"

    private fun randomCode(len: Int): String {
        val sb = StringBuilder(len)
        val rnd = java.security.SecureRandom()
        repeat(len) { sb.append(ALPHABET[rnd.nextInt(ALPHABET.length)]) }
        return sb.toString()
    }

    // ==================== 积分 / 经验 ====================

    fun points(ctx: Context): Int = sp(ctx).getInt(K_POINTS, 0)
    fun exp(ctx: Context): Int = sp(ctx).getInt(K_EXP, 0)

    /** 等级：每 100 经验升一级，从 Lv.1 起算。 */
    fun level(ctx: Context): Int = exp(ctx) / 100 + 1
    /** 当前等级内的经验进度。 */
    fun expInLevel(ctx: Context): Int = exp(ctx) % 100
    /** 距离下一级还需要的经验。 */
    fun expToNext(ctx: Context): Int = 100 - expInLevel(ctx)

    // 积分解锁门槛已取消：两项进阶功能对所有用户无条件开放。
    // 常量与函数保留，避免其它调用点编译失败，同时兼容旧备份数据。
    fun canUseHealthCheck(ctx: Context): Boolean = true
    fun canUseChangeHistory(ctx: Context): Boolean = true

    /**
     * 直接加积分/经验（供签到与其它奖励使用）。
     * 返回加完后的 (points, exp)。
     */
    private fun addPoints(ctx: Context, dp: Int, de: Int): Pair<Int, Int> {
        val p = sp(ctx)
        val np = (p.getInt(K_POINTS, 0) + dp).coerceAtLeast(0)
        val ne = (p.getInt(K_EXP, 0) + de).coerceAtLeast(0)
        p.edit().putInt(K_POINTS, np).putInt(K_EXP, ne).commit()
        return np to ne
    }

    // ==================== 签到 ====================

    private fun todayKey(): String {
        // 北京时间（UTC+8）自然日，不依赖设备时区设置。
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("GMT+8")
        return fmt.format(Date())
    }

    private fun yesterdayKey(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("GMT+8")
        return fmt.format(Date(System.currentTimeMillis() - 24L * 60 * 60 * 1000))
    }

    fun signStreak(ctx: Context): Int = sp(ctx).getInt(K_SIGN_STREAK, 0)
    fun signTotal(ctx: Context): Int = sp(ctx).getInt(K_SIGN_TOTAL, 0)
    fun lastSignDay(ctx: Context): String? = sp(ctx).getString(K_LAST_SIGN, null)

    /** 今天是否已经签到（按北京时间自然日）。 */
    fun signedToday(ctx: Context): Boolean = lastSignDay(ctx) == todayKey()

    /** 本周（周一至周日）每天是否已签到，返回长度 7 的布尔数组。 */
    fun weekSigned(ctx: Context): BooleanArray {
        val signed = signDaysSet(ctx)
        val res = BooleanArray(7)
        val cal = Calendar.getInstance(java.util.TimeZone.getTimeZone("GMT+8"), Locale.US)
        // Android Calendar：SUNDAY=1 ... SATURDAY=7。转换为周一=0 … 周日=6
        val dow = cal.get(Calendar.DAY_OF_WEEK)
        val mondayOffset = (dow + 5) % 7          // 周一 0，周二 1 … 周日 6
        val monday = Calendar.getInstance(java.util.TimeZone.getTimeZone("GMT+8"), Locale.US).apply {
            timeInMillis = cal.timeInMillis
            add(Calendar.DAY_OF_MONTH, -mondayOffset)
        }
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("GMT+8")
        for (i in 0 until 7) {
            res[i] = signed.contains(fmt.format(monday.time))
            monday.add(Calendar.DAY_OF_MONTH, 1)
        }
        return res
    }

    /** 本周每一天对应的日期数字（用于日历显示），长度 7。 */
    fun weekDates(): IntArray {
        val cal = Calendar.getInstance(java.util.TimeZone.getTimeZone("GMT+8"), Locale.US)
        val dow = cal.get(Calendar.DAY_OF_WEEK)
        val mondayOffset = (dow + 5) % 7
        val monday = Calendar.getInstance(java.util.TimeZone.getTimeZone("GMT+8"), Locale.US).apply {
            timeInMillis = cal.timeInMillis
            add(Calendar.DAY_OF_MONTH, -mondayOffset)
        }
        val res = IntArray(7)
        for (i in 0 until 7) {
            res[i] = monday.get(Calendar.DAY_OF_MONTH)
            monday.add(Calendar.DAY_OF_MONTH, 1)
        }
        return res
    }

    private fun signDaysSet(ctx: Context): Set<String> {
        val s = sp(ctx).getString(K_SIGN_DAYS, null) ?: return emptySet()
        return runCatching {
            val arr = JSONArray(s)
            (0 until arr.length()).map { arr.getString(it) }.toSet()
        }.getOrDefault(emptySet())
    }

    /**
     * 执行签到。
     * 判重规则：同一北京时间自然日只能签一次。
     * 连续规则：昨天签过 → 连续天数 +1；否则归 1（断签）。
     */
    fun signIn(ctx: Context): SignResult {
        val p = sp(ctx)
        val today = todayKey()
        val last = p.getString(K_LAST_SIGN, null)
        if (last == today) {
            return SignResult(
                ok = false,
                reason = "今天已经签到过了，明天再来吧",
                streak = p.getInt(K_SIGN_STREAK, 0),
                total = p.getInt(K_SIGN_TOTAL, 0),
                points = p.getInt(K_POINTS, 0),
                exp = p.getInt(K_EXP, 0)
            )
        }
        // 连续天数：仅当上次签到是「昨天」时累加，否则从 1 重新开始。
        val prevStreak = p.getInt(K_SIGN_STREAK, 0)
        val newStreak = if (last == yesterdayKey()) prevStreak + 1 else 1
        val newTotal = p.getInt(K_SIGN_TOTAL, 0) + 1

        // 记录签到日期集合（用于周历回显），做一次裁剪避免无限增长。
        val days = signDaysSet(ctx).toMutableSet()
        days.add(today)
        val sorted = days.sorted().takeLast(400)
        val arr = JSONArray()
        sorted.forEach { arr.put(it) }

        p.edit()
            .putString(K_LAST_SIGN, today)
            .putInt(K_SIGN_STREAK, newStreak)
            .putInt(K_SIGN_TOTAL, newTotal)
            .putString(K_SIGN_DAYS, arr.toString())
            .commit()

        val (np, ne) = addPoints(ctx, SIGN_REWARD_POINTS, SIGN_REWARD_EXP)
        addUsage(ctx, "签到", "签到成功，连续 $newStreak 天，累计 $newTotal 天，+$SIGN_REWARD_POINTS 点数、+$SIGN_REWARD_EXP 经验")
        return SignResult(true, "签到成功", newStreak, newTotal, np, ne)
    }

    // ==================== 使用历史 ====================

    /** 追加一条使用历史。注意：权限修改类操作不在此记录（按用户要求排除）。 */
    fun addUsage(ctx: Context, category: String, detail: String) {
        val list = readUsage(ctx).toMutableList()
        list.add(0, UsageEvent(System.currentTimeMillis(), category, detail))
        val trimmed = list.take(300)
        val arr = JSONArray()
        trimmed.forEach { e ->
            arr.put(
                JSONObject().apply {
                    put("t", e.timeMillis)
                    put("c", e.category)
                    put("d", e.detail)
                }
            )
        }
        sp(ctx).edit().putString(K_USAGE, arr.toString()).commit()
    }

    fun readUsage(ctx: Context): List<UsageEvent> {
        val s = sp(ctx).getString(K_USAGE, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(s)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                UsageEvent(o.optLong("t"), o.optString("c"), o.optString("d"))
            }
        }.getOrDefault(emptyList())
    }

    fun clearUsage(ctx: Context) {
        sp(ctx).edit().remove(K_USAGE).commit()
    }

    // ==================== 隐私政策 ====================

    fun privacyAccepted(ctx: Context): Boolean = sp(ctx).getBoolean(K_PRIVACY_ACCEPTED, false)

    fun acceptPrivacy(ctx: Context) {
        sp(ctx).edit().putBoolean(K_PRIVACY_ACCEPTED, true).commit()
    }
}
