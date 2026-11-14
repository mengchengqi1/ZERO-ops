package com.twilight.permmanager

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * 备份与恢复。
 *
 * 加密方案：AES-256-GCM，密钥由 Android Keystore 托管。
 *  - 若 Keystore 可用，密钥永不离开 TEE/StrongBox，导出的备份文件拷到别的设备或别的应用都解不开。
 *  - 若 Keystore 不可用（极少数定制 ROM），退化为「密钥存于应用私有 SharedPreferences」，
 *    仍保证其它应用读不到（私有目录权限 0700），但安全性弱于 Keystore。
 *  - 文件格式：魔数 "EGGBK1" (6B) + IV (12B) + 密文。
 *
 * 备份内容：账户 ID、设置项、使用历史、签到与积分数据。
 */
object Backup {

    private const val MAGIC = "EGGBK1"
    private const val KEY_ALIAS = "egg_backup_key"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val GCM_TAG_BITS = 128
    private const val IV_LEN = 12

    /**
     * 备份涵盖的 SharedPreferences 名称，与各模块写入时使用的一致。
     * 新增模块若有自己的 SP，必须同步补进本列表，否则还原后会丢数据。
     */
    private val PREF_FILES = listOf(
        "egg_account",       // 账户、积分、使用历史
        "egg_settings",      // 主题与各项设置（含 onboarding_done）
        "perm_store",        // 权限配置
        "auto_rules",        // 定时授权规则
        "auto_sched",        // 定时调度运行时状态
        "egg_geek_scripts",  // 极客脚本
        "egg_netguard",      // 禁网辅助状态
    )

    data class Result(val ok: Boolean, val message: String)

    // ==================== 密钥 ====================

    /**
     * 取（或创建）AES 密钥。
     * 优先走 Android Keystore；不可用时回落为私有 SP 中的随机 32 字节。
     */
    private fun secretKey(ctx: Context): SecretKey {
        // 1) 尝试 Keystore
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
            val k = gen.generateKey()
            return k
        }

        // 2) 回落：私有 SP 保存随机密钥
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

    // ==================== 打包 / 解包 ====================

    /** 把所有需要备份的数据序列化成 JSON 字节。 */
    private fun collect(ctx: Context): ByteArray {
        val root = JSONObject()
        root.put("version", 1)
        root.put("createdAt", System.currentTimeMillis())
        root.put("accountId", Account.accountId(ctx))

        // 逐个 SP 全文导出（键值对）。只导出应用私有目录里的这几个文件，不碰系统数据。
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
                    else -> { /* 不支持的类型跳过 */ }
                }
            }
            prefs.put(name, one)
        }
        root.put("prefs", prefs)
        return root.toString().toByteArray(Charsets.UTF_8)
    }

    /** 加密并写入目标文件。 */
    fun writeTo(ctx: Context, target: File): Result {
        return runCatching {
            val plain = collect(ctx)
            val key = secretKey(ctx)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            // 不要自己传 IV：Keystore 密钥默认 setRandomizedEncryptionRequired(true)，
            // 由调用方指定 IV 会被抛 java.security.InvalidKeyException:
            //   Caller-provided IV not permitted
            // 正确做法是让 Keystore 在 init 时自行生成随机 IV，再用 cipher.iv 取回。
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val enc = cipher.doFinal(plain)

            target.outputStream().use { out ->
                out.write(MAGIC.toByteArray(Charsets.US_ASCII))
                out.write(iv)
                out.write(enc)
            }
            android.util.Log.d("EGGBK", "writeTo ok plain=" + plain.size + " file=" + target.length()); Result(true, "备份成功（${target.length()} 字节）")
        }.getOrElse { android.util.Log.e("EGGBK", "writeTo failed", it); Result(false, "备份失败：" + (it.message ?: it.javaClass.simpleName)) }
    }

    /** 从文件读取并解密，然后把数据写回各 SharedPreferences。 */
    fun restoreFrom(ctx: Context, src: File): Result {
        return runCatching {
            val bytes = src.readBytes()
            if (bytes.size < MAGIC.length + IV_LEN + 16) return Result(false, "文件不完整或已损坏")
            val magic = String(bytes.copyOfRange(0, MAGIC.length), Charsets.US_ASCII)
            if (magic != MAGIC) return Result(false, "不是 ZERO-ops 的备份文件")

            val iv = bytes.copyOfRange(MAGIC.length, MAGIC.length + IV_LEN)
            val enc = bytes.copyOfRange(MAGIC.length + IV_LEN, bytes.size)

            val key = secretKey(ctx)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            // 密钥不匹配（换了设备/重装过）或文件被篡改都会在这里抛 AEADBadTagException。
            val plain = cipher.doFinal(enc)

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
                    }
                }
                ed.commit()
                restored++
            }
            Account.addUsage(ctx, "恢复", "从备份文件恢复数据，覆盖 $restored 组配置")
            Result(true, "恢复成功，共 $restored 组数据")
        }.getOrElse { e ->
            val msg = if (e is javax.crypto.AEADBadTagException || e.cause is javax.crypto.AEADBadTagException) {
                "恢复失败：该备份不属于本设备或本应用，无法解密"
            } else {
                "恢复失败：${e.message}"
            }
            Result(false, msg)
        }
    }

    /** 建议的默认备份文件名。 */
    fun suggestFileName(ctx: Context): String {
        // 老账号存的是 EGG- 前缀，统一剥离，避免文件名出现 ZERO-ops_EGG-xxx
        val id = Account.accountId(ctx).removePrefix("EGG-").removePrefix("ZERO-")
        val df = java.text.SimpleDateFormat("yyyyMMdd_HHmm", java.util.Locale.US)
        return "ZERO-ops_${id}_${df.format(java.util.Date())}.zops"
    }

    /** 生成一条备份记录到使用历史（在选择路径成功后调用）。 */
    fun noteBackup(ctx: Context, fileName: String) {
        Account.addUsage(ctx, "备份", "导出备份文件 $fileName")
    }
}
