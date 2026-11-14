package com.twilight.permmanager

import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.ConnectivityManager
import android.os.Build
import java.io.File

/**
 * WiFi 联网管理（禁止指定应用联网）核心实现。
 *
 * 原理：connectivity 服务的 setUidFirewallRule(chain=9, uid, rule)
 *   chain 9 = OEM_DENY_3，rule 2 = deny / 1 = allow
 * 前置：必须 setFirewallChainEnabled(9, true)，否则规则不生效。
 *
 * 本文件不内嵌辅助程序源码，唯一事实来源为 tools/EggFw.java，
 * 编译产物放入 app/src/main/assets/egg_fw.dex。
 */
object NetGuard {

    const val CHAIN = 9
    const val RULE_DENY = 2
    const val RULE_ALLOW = 1

    private const val PREFS = "egg_netguard"
    private const val KEY_PKGS = "deny_pkgs"
    private const val KEY_CHAIN_AT = "chain_enabled_at"

    private const val HELPER_CLASS = "EggFw"
    private const val HELPER_DEX = "egg_fw.dex"
    private const val HELPER_DIR = "/data/local/tmp/egg_netguard"
    /** 辅助程序源码唯一事实来源（相对项目根目录）。 */
    const val HELPER_SOURCE_REF = "tools/EggFw.java"

    // ---------------- 部署 ----------------

    private fun prefsOf(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun versionOf(ctx: Context): Long = try {
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else info.versionCode.toLong()
    } catch (e: Throwable) {
        -1L
    }

    /** 把 assets/egg_fw.dex 推送到 /data/local/tmp/egg_netguard/，按应用版本号幂等。 */
    suspend fun ensureDeployed(ctx: Context): String? {
        val p = prefsOf(ctx)
        val ver = versionOf(ctx)
        val target = "$HELPER_DIR/$HELPER_DEX"
        val deployedFor = p.getLong("deployed_for", -1L)
        if (deployedFor == ver && File(target).length() > 0L) {
            val (chk, _) = ShellExecutor.exec("test -f $target && echo YES || echo NO")
            if (chk.contains("YES")) return null
        }
        ShellExecutor.exec("mkdir -p $HELPER_DIR")

        // 通过 Shizuku 的 shell 通道无法直接读 assets，改用 base64 分块下发。
        val bytes = try {
            ctx.assets.open(HELPER_DEX).use { it.readBytes() }
        } catch (e: Throwable) {
            return "缺少 assets/$HELPER_DEX，请先编译 ${HELPER_SOURCE_REF}"
        }
        if (bytes.isEmpty()) return "assets/$HELPER_DEX 为空"

        val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        ShellExecutor.exec("rm -f $target.part")
        val chunk = 6000
        var i = 0
        while (i < b64.length) {
            val seg = b64.substring(i, minOf(i + chunk, b64.length))
            val (o, c) = ShellExecutor.exec("echo '$seg' >> $target.part")
            if (c != 0) return errOf(o).ifBlank { "下发辅助程序失败" }
            i += chunk
        }
        // 分块写入的是 base64 文本，必须解码后才是可加载的 dex。
        val (dcOut, dc) = ShellExecutor.exec("base64 -d $target.part > $target && rm -f $target.part && echo DEOK || echo DEND")
        if (dc != 0 || !dcOut.contains("DEOK")) {
            ShellExecutor.exec("rm -f $target.part $target")
            return "辅助程序解码失败：" + errOf(dcOut)
        }
        addReadExec(target)
        val (_, cc) = ShellExecutor.exec("chmod 644 $target")
        if (cc != 0) { /* chmod 失败不影响可读性，继续校验 */ }
        val (ok, _) = ShellExecutor.exec("test -f $target && echo OK || echo NO")
        if (!ok.contains("OK")) return "辅助程序落盘校验失败"
        // 长度比对，杜绝「文件在但内容损坏」的静默失败。
        val (szOut, _) = ShellExecutor.exec("stat -c %s $target 2>/dev/null || echo 0")
        val sz = szOut.trim().toLongOrNull() ?: 0L
        if (sz != bytes.size.toLong()) {
            ShellExecutor.exec("rm -f $target")
            return "辅助程序大小不符（$sz / ${bytes.size}），已清理"
        }
        p.edit().putLong("deployed_for", ver).apply()
        return null
    }

    private suspend fun addReadExec(path: String) {
        ShellExecutor.exec("chmod 755 $HELPER_DIR 2>/dev/null; chmod 644 $path 2>/dev/null; true")
    }

    // ---------------- 执行辅助程序 ----------------

    private suspend fun run(ctx: Context, args: String): Pair<String, Int> {
        ensureDeployed(ctx)?.let { return Pair("FAIL:$it", 1) }
        val cmd = "CLASSPATH=$HELPER_DIR/$HELPER_DEX app_process /system/bin $HELPER_CLASS $args"
        return ShellExecutor.exec(cmd)
    }

    private fun errOf(out: String): String {
        val t = out.trim()
        if (t.isEmpty()) return "未知错误"
        if (t.contains("SHIZUKU_UNAVAILABLE") || t.contains("binder haven't been received")) {
            return "Shizuku 未授权或未运行"
        }
        val f = t.indexOf("FAIL:")
        val body = if (f >= 0) t.substring(f + 5).trim() else t
        return body.take(160)
    }

    private fun isOk(out: String): Boolean =
        out.contains("OK") || out.contains("MISS")

    // ---------------- 链控制 ----------------

    /** 幂等确保 chain9 启用；返回 null 表示成功。 */
    suspend fun ensureChain(ctx: Context): String? {
        val (out, _) = run(ctx, "ensure")
        if (out.contains("OK")) {
            prefsOf(ctx).edit().putLong(KEY_CHAIN_AT, System.currentTimeMillis()).apply()
            return null
        }
        return errOf(out)
    }

    /** 查询 chain9 当前是否启用；null 表示查询失败。 */
    suspend fun chainState(ctx: Context): Boolean? {
        val (out, _) = run(ctx, "chain")
        // 注意：helper 输出是小写 CHAIN9=on / CHAIN9=off，统一转大写再判。
        val u = out.uppercase()
        return when {
            u.contains("CHAIN9=ON") -> true
            u.contains("CHAIN9=OFF") -> false
            u.contains("ON") && !u.contains("OFF") -> true
            u.contains("OFF") -> false
            else -> null
        }
    }

    /** 幂等关闭 chain9。 */
    suspend fun disableChain(ctx: Context): String? {
        val (out, _) = run(ctx, "disable")
        prefsOf(ctx).edit().remove(KEY_CHAIN_AT).apply()
        return if (out.contains("OK")) null else errOf(out)
    }

    // ---------------- UID 解析 ----------------

    fun uidOf(ctx: Context, pkg: String): Int? = try {
        val ai = ctx.packageManager.getApplicationInfo(pkg, 0)
        ai.uid
    } catch (e: Throwable) {
        null
    }

    // ---------------- 记录持久化 ----------------

    fun blockedPackages(ctx: Context): Set<String> {
        val raw = prefsOf(ctx).getString(KEY_PKGS, "") ?: ""
        return raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    private fun savePackages(ctx: Context, pkgs: Set<String>) {
        prefsOf(ctx).edit().putString(KEY_PKGS, pkgs.joinToString("\n")).apply()
    }

    fun isBlocked(ctx: Context, pkg: String): Boolean = blockedPackages(ctx).contains(pkg)

    // ---------------- 单应用开关 ----------------

    /** 禁止该应用联网；返回 null 表示成功。 */
    suspend fun block(ctx: Context, pkg: String): String? {
        val uid = uidOf(ctx, pkg) ?: return "已卸载或无法获取 UID"
        ensureChain(ctx)?.let { return it }
        val (out, _) = run(ctx, "set $uid $RULE_DENY")
        if (!isOk(out)) return errOf(out)
        savePackages(ctx, blockedPackages(ctx) + pkg)
        return null
    }

    /** 允许该应用联网；返回 null 表示成功。 */
    suspend fun unblock(ctx: Context, pkg: String): String? {
        val uid = uidOf(ctx, pkg) ?: return "已卸载或无法获取 UID"
        val (out, _) = run(ctx, "set $uid $RULE_ALLOW")
        if (!isOk(out)) return errOf(out)
        savePackages(ctx, blockedPackages(ctx) - pkg)
        return null
    }

    // ---------------- 批量 ----------------

    /** 重建全部规则（重装/重启后调用）。 */
    suspend fun restoreAll(ctx: Context): Int {
        val pkgs = blockedPackages(ctx)
        if (pkgs.isEmpty()) return 0
        ensureChain(ctx) ?: return 0
        var n = 0
        for (p in pkgs) {
            val uid = uidOf(ctx, p) ?: continue
            val (out, _) = run(ctx, "set $uid $RULE_DENY")
            if (isOk(out)) n++
        }
        return n
    }

    /** 一键全部放行：清规则 + 清记录 + 关闭 chain9。 */
    suspend fun releaseAll(ctx: Context): String? {
        val pkgs = blockedPackages(ctx)
        var failed: String? = null
        for (p in pkgs) {
            val uid = uidOf(ctx, p) ?: continue
            val (out, _) = run(ctx, "set $uid $RULE_ALLOW")
            if (!isOk(out)) failed = errOf(out)
        }
        savePackages(ctx, emptySet())
        disableChain(ctx)
        return failed
    }

    // ---------------- 环境提示 ----------------

    /** Clash 等 tun 型 VPN 会接管全量流量，可能导致管控被绕过。 */
    fun vpnNotice(ctx: Context): String? {
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val hasVpn = runCatching {
                @Suppress("DEPRECATION")
                val nets = cm.allNetworks
                nets.any { n ->
                    @Suppress("DEPRECATION")
                    val info = cm.getNetworkInfo(n)
                    @Suppress("DEPRECATION")
                    (info?.type == ConnectivityManager.TYPE_VPN) ||
                        (n.toString().contains("VPN"))
                }
            }.getOrDefault(false)
            if (hasVpn) "检测到 VPN 正在运行，其 tun 通道可能绕过本管控，建议关闭后使用。" else null
        } catch (e: Throwable) {
            null
        }
    }

    // ---------------- 状态快照 ----------------

    suspend fun snapshot(ctx: Context): String {
        val pkgs = blockedPackages(ctx)
        val chain = when (chainState(ctx)) {
            true -> "已启用"
            false -> "未启用"
            null -> "查询失败"
        }
        return "chain9=$chain / 已管控 ${pkgs.size} 个应用"
    }

    /** 供 UI 显示的应用信息。 */
    data class Target(val pkg: String, val label: String, val uid: Int, val blocked: Boolean)

    fun targets(ctx: Context): List<Target> {
        val pm = ctx.packageManager
        val blocked = blockedPackages(ctx)
        val out = ArrayList<Target>()
        for (p in blocked) {
            val ai: ApplicationInfo? = try {
                pm.getApplicationInfo(p, 0)
            } catch (e: Throwable) {
                null
            }
            val label = ai?.let { pm.getApplicationLabel(it).toString() } ?: p
            val uid = ai?.uid ?: -1
            out.add(Target(p, label, uid, true))
        }
        return out.sortedBy { it.label }
    }
}
