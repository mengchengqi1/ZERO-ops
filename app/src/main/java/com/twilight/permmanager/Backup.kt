package com.twilight.permmanager

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 备份与恢复。
 *
 * == 加密方案 v2（EGGBK2）：密钥随备份走 ==
 *  - 密钥由用户口令经 PBKDF2-HMAC-SHA256 派生（迭代 120000，盐 16B 随机）。
 *  - 备份文件头：魔数 "EGGBK2"(6B) + salt(16B) + IV(12B) + 密文(AES-256-GCM, tag 128b)。
 *  - 不依赖 Android Keystore，因此：卸载重装、换设备、刷机后都能导入。
 *  - 代价：恢复时必须输入导出时设置的口令；口令丢失则数据不可恢复（这正是“可迁移”的前提）。
 *
 * == 旧格式 v1（EGGBK1）兼容读取 ==
 *  - 老版本用 Android Keystore 托管的 `egg_backup_key` 加密，密钥与应用 UID 绑定。
 *  - 只要旧应用尚未卸载（Keystore 条目还在），仍可解出并自动转存为 v2。
 *  - 若已卸载或换机，KEystore 条目已销毁，给出明确提示而不是笼统报错。
 *
 * 备份内容：PREF_FILES 中列出的全部 SharedPreferences。
 */
object Backup {
    private const val MAGIC_V1 = "EGGBK1"
    private const val MAGIC_V2 = "EGGBK2"
    private const val KEY_ALIAS = "egg_backup_key"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val GCM_TAG_BITS = 128
    private const val IV_LEN = 12
    private const val SALT_LEN = 16
    private const val PBKDF2_ITER = 120_000
    private const val PBKDF2_BITS = 256
    const val MIN_PASS_LEN = 6

    /**
     * 备份涵盖的 SharedPreferences 名称，与各模块写入时使用的一致。
     * 新增模块若有自己的 SP，必须同步补进本列表，否则还原后会丢数据。
     */
    private val PREF_FILES = listOf(
        "egg_account",       // 账户、积分、使用历史
        "egg_settings",      // 主题与各项设置（含 onboarding_done）
        "perm_store",        // 权限配置（快照 + 变更历史）
        "auto_rules",        // 定时授权规则
        "auto_sched",        // 定时调度运行时状态
        "egg_geek_scripts",  // 极客脚本
        "egg_netguard",      // 禁网辅助状态（deny_pkgs / deployed_for 等）
    )

    data class Result(val ok: Boolean, val message: String)

    // ==================== v1 旧密钥（仅用于向后兼容解密） ====================

    /**
     * 取（或创建）v1 密钥。
     * 仅用于解密旧备份；v2 已完全不依赖它。
     * 注意：该函数会“创建”密钥，因此在旧数据不存在时不应被调用（见 v1KeyIfExists）。
     */
    private fun secretKeyV1(ctx: Context): SecretKey {
        runCatching {
            val ks = java.security.KeyStore.getInstance(ANDROID_KEYSTORE)
            ks.load(null)
            if (ks.containsAlias(KEY_ALIAS)) {
                val entry = ks.getKey(KEY_ALIAS, null) as javax.crypto.SecretKey
                return entry
            }
            val gen = javax.crypto.KeyGenerator.getInstance("AES", ANDROID_KEYSTORE)
            gen.init(
                android.security.keystore.KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or
                            android.security.keystore.KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            return gen.generateKey()
        }
        val sp = ctx.getSharedPreferences("egg_backup_key", Context.MODE_PRIVATE)
        val saved = sp.getString("k", null)
        if (saved != null && saved.isNotEmpty()) {
            return SecretKeySpec(android.util.Base64.decode(saved, android.util.Base64.NO_WRAP), "AES")
        }
        val raw = ByteArray(32).also { SecureRandom().nextBytes(it) }
        sp.edit()
            .putString("k", android.util.Base64.encodeToString(raw, android.util.Base64.NO_WRAP))
            .commit()
        return SecretKeySpec(raw, "AES")
    }

    /** 只取已存在的 v1 密钥，不存在返回 null（绝不新建）。 */
    private fun v1KeyIfExists(ctx: Context): SecretKey? {
        runCatching {
            val ks = java.security.KeyStore.getInstance(ANDROID_KEYSTORE)
            ks.load(null)
            if (ks.containsAlias(KEY_ALIAS)) {
                return ks.getKey(KEY_ALIAS, null) as javax.crypto.SecretKey
            }
        }
        val sp = ctx.getSharedPreferences("egg_backup_key", Context.MODE_PRIVATE)
        val saved = sp.getString("k", null)
        if (!saved.isNullOrEmpty()) {
            return runCatching {
                SecretKeySpec(android.util.Base64.decode(saved, android.util.Base64.NO_WRAP), "AES")
            }.getOrNull()
        }
        return null
    }

    // ==================== v2 口令派生密钥 ====================

    private fun deriveKey(pass: String, salt: ByteArray): SecretKey {
        val spec = PBEKeySpec(pass.toCharArray(), salt, PBKDF2_ITER, PBKDF2_BITS)
        val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return SecretKeySpec(raw, "AES")
    }

    // ==================== 打包 ====================

    /** 把所有需要备份的数据序列化成 JSON 字节。 */
    private fun collect(ctx: Context): ByteArray {
        val root = JSONObject()
        root.put("format", 2)
        root.put("version", 1)
        root.put("createdAt", System.currentTimeMillis())
        root.put("accountId", Account.accountId(ctx))
        val prefs = JSONObject()
        PREF_FILES.forEach { name ->
            val sp = ctx.getSharedPreferences(name, Context.MODE_PRIVATE)
            val one = JSONObject()
            sp.all.forEach { (k, v) ->
                when (v) {
                    is String -> one.put(k, JSONObject().put("s", v))
                    is Int -> one.put(k, JSONObject().put("i", v))
                    is Long -> one.put(k, JSONObject().put("l", v))
                    is Boolean -> one.put(k, JSONObject().put("b", v))
                    is Float -> one.put(k, JSONObject().put("f", v.toDouble()))
                    is Set<*> -> {
                        val arr = org.json.JSONArray()
                        v.forEach { if (it is String) arr.put(it) }
                        one.put(k, JSONObject().put("a", arr))
                    }
                    else -> { /* 不支持的类型跳过 */ }
                }
            }
            prefs.put(name, one)
        }
        root.put("prefs", prefs)
        return root.toString().toByteArray(Charsets.UTF_8)
    }

    /** 加密并写入目标文件（v2，需要口令）。 */
    fun writeTo(ctx: Context, target: File, pass: String): Result {
        if (pass.length < MIN_PASS_LEN) {
            return Result(false, "口令至少 $MIN_PASS_LEN 位，否则备份无保护意义")
        }
        return runCatching {
            val plain = collect(ctx)
            val salt = ByteArray(SALT_LEN).also { SecureRandom().nextBytes(it) }
            val key = deriveKey(pass, salt)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val enc = cipher.doFinal(plain)
            target.outputStream().use { out ->
                out.write(MAGIC_V2.toByteArray(Charsets.US_ASCII))
                out.write(salt)
                out.write(iv)
                out.write(enc)
            }
            Result(true, "备份成功（${target.length()} 字节）")
        }.getOrElse {
            Result(false, "备份失败：" + (it.message ?: it.javaClass.simpleName))
        }
    }

    /**
     * 旧签名兼容：无口令导出。
     * 仅为让未改造的调用方仍能编译，内部强制要求口令——直接拒绝，避免生成不可迁移的备份。
     */
    @Deprecated("备份必须设置口令，否则无法跨设备恢复", ReplaceWith("writeTo(ctx, target, pass)"))
    fun writeTo(ctx: Context, target: File): Result =
        Result(false, "请先设置备份口令再导出")

    // ==================== 解包 ====================

    /** 把解出的 JSON 写入各 SharedPreferences。 */
    private fun applyPlain(ctx: Context, plain: ByteArray): Result {
        val root = JSONObject(String(plain, Charsets.UTF_8))
        val prefs = root.optJSONObject("prefs") ?: return Result(false, "备份内容缺少数据段")
        var restored = 0
        prefs.keys().forEach { name ->
            val one = prefs.optJSONObject(name) ?: return@forEach
            val sp = ctx.getSharedPreferences(name, Context.MODE_PRIVATE)
            val ed = sp.edit()
            one.keys().forEach { k ->
                val v = one.optJSONObject(k) ?: return@forEach
                when {
                    v.has("s") -> ed.putString(k, v.optString("s"))
                    v.has("i") -> ed.putInt(k, v.optInt("i"))
                    v.has("l") -> ed.putLong(k, v.optLong("l"))
                    v.has("b") -> ed.putBoolean(k, v.optBoolean("b"))
                    v.has("f") -> ed.putFloat(k, v.optDouble("f").toFloat())
                    v.has("a") -> {
                        val arr = v.optJSONArray("a") ?: return@forEach
                        val set = LinkedHashSet<String>()
                        for (i in 0 until arr.length()) set.add(arr.optString(i))
                        ed.putStringSet(k, set)
                    }
                }
            }
            ed.commit()
            restored++
        }
        Account.addUsage(ctx, "恢复", "从备份文件恢复数据，覆盖 $restored 组配置")
        return Result(true, "恢复成功，共 $restored 组数据")
    }

    /** 从 v2 文件读取并解密。 */
    fun restoreFrom(ctx: Context, src: File, pass: String): Result {
        return runCatching {
            val bytes = src.readBytes()
            val head = MAGIC_V2.length + SALT_LEN + IV_LEN + 16
            if (bytes.size < head) return Result(false, "文件不完整或已损坏")
            val magic = String(bytes.copyOfRange(0, MAGIC_V2.length), Charsets.US_ASCII)
            if (magic != MAGIC_V2) {
                return if (magic == MAGIC_V1) Result(false, "这是旧版备份，请用“旧版备份恢复”入口")
                else Result(false, "不是 ZERO-ops 的备份文件")
            }
            val salt = bytes.copyOfRange(MAGIC_V2.length, MAGIC_V2.length + SALT_LEN)
            val ivStart = MAGIC_V2.length + SALT_LEN
            val iv = bytes.copyOfRange(ivStart, ivStart + IV_LEN)
            val enc = bytes.copyOfRange(ivStart + IV_LEN, bytes.size)
            val key = deriveKey(pass, salt)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            val plain = cipher.doFinal(enc)
            applyPlain(ctx, plain)
        }.getOrElse { e ->
            val msg = when {
                e is javax.crypto.AEADBadTagException || e.cause is javax.crypto.AEADBadTagException ->
                    "恢复失败：口令错误，或文件已损坏"
                else -> "恢复失败：${e.message ?: e.javaClass.simpleName}"
            }
            Result(false, msg)
        }
    }

    /**
     * 旧格式 v1 恢复（EGGBK1，Keystore 密钥）。
     * 仅在旧应用未卸载、Keystore 条目仍存在时可用。成功后可立即用新口令重导一份 v2。
     */
    fun restoreFromV1(ctx: Context, src: File): Result {
        return runCatching {
            val bytes = src.readBytes()
            if (bytes.size < MAGIC_V1.length + IV_LEN + 16) return Result(false, "文件不完整或已损坏")
            val magic = String(bytes.copyOfRange(0, MAGIC_V1.length), Charsets.US_ASCII)
            if (magic != MAGIC_V1) return Result(false, "不是旧版备份文件")
            val key = v1KeyIfExists(ctx)
                ?: return Result(
                    false,
                    "这是 v1 旧格式备份，解密密钥随旧安装一起被删除了，现在无法恢复。" +
                        "v1 格式已停用，请不要再用旧方式导出。" +
                        "请在仍能正常打开的新版本里，用「备份与恢复 → 导出」重新导出一份新格式（.zops）文件，" +
                        "之后换设备或重装都用这份新文件恢复——它是自包含的，不依赖设备密钥，长期有效。"
                )
            val iv = bytes.copyOfRange(MAGIC_V1.length, MAGIC_V1.length + IV_LEN)
            val enc = bytes.copyOfRange(MAGIC_V1.length + IV_LEN, bytes.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            val plain = cipher.doFinal(enc)
            applyPlain(ctx, plain)
        }.getOrElse { e ->
            val msg = when {
                e is javax.crypto.AEADBadTagException || e.cause is javax.crypto.AEADBadTagException ->
                    "恢复失败：该备份不属于本设备或本应用，无法解密"
                else -> "恢复失败：${e.message ?: e.javaClass.simpleName}"
            }
            Result(false, msg)
        }
    }

    /** 探测备份文件格式，供 UI 决定走哪个恢复入口。返回 1 / 2 / 0(未知)。 */
    fun detectFormat(src: File): Int = runCatching {
        val buf = ByteArray(6)
        src.inputStream().use { ins ->
            if (ins.read(buf) < 6) return 0
        }
        when (String(buf, Charsets.US_ASCII)) {
            MAGIC_V2 -> 2
            MAGIC_V1 -> 1
            else -> 0
        }
    }.getOrDefault(0)

    /** 建议的默认备份文件名。 */
    fun suggestFileName(ctx: Context): String {
        val id = Account.accountId(ctx).removePrefix("EGG-").removePrefix("ZERO-")
        val df = java.text.SimpleDateFormat("yyyyMMdd_HHmm", java.util.Locale.US)
        return "ZERO-ops_${id}_${df.format(java.util.Date())}.zops"
    }

    /** 生成一条备份记录到使用历史（在选择路径成功后调用）。 */
    fun noteBackup(ctx: Context, fileName: String) {
        Account.addUsage(ctx, "备份", "导出备份文件 $fileName")
    }
}
