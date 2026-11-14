package com.twilight.permmanager

import android.content.Context
import android.util.Log
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey

/**
 * 内置 adb 客户端（classic TCP 模式，非 TLS 配对）。
 *
 * 为什么自己实现协议而不是塞一个 adb 二进制：
 *  - AOSP platform-tools 的 adb 是 x86_64 + 动态链接 lib64，aarch64 手机上无法执行；
 *  - 系统内只有 adbd（设备端守护），没有 adb 客户端；
 *  - 一次激活只需要 CNXN 握手 + AUTH 签名 + 一个 shell 通道，协议面很小，
 *    纯 Kotlin 实现零分发负担，还能保证行为可审计。
 *
 * 包结构（24 字节头，后续三字段小端）：
 *   command(4) arg0(4) arg1(4) data_length(4) data_checksum(4) magic(4)
 *   magic = command xor 0xFFFFFFFF，checksum = 数据字节简单求和。
 */
object AdbClient {

    private const val TAG = "AdbClient"

    private const val A_CNXN = 0x4e584e43
    private const val A_AUTH = 0x48545541
    private const val A_OPEN = 0x4e45504f
    private const val A_OKAY = 0x59414b4f
    private const val A_CLSE = 0x45534c43
    private const val A_WRTE = 0x45545257

    private const val A_VERSION = 0x01000001
    private const val MAX_DATA = 256 * 1024

    private const val AUTH_TOKEN = 1
    private const val AUTH_SIGNATURE = 2
    private const val AUTH_RSAPUBLICKEY = 3

    /** 私钥 / 公钥存储文件名（应用私有目录） */
    private const val KEY_FILE = "adb_key_pk8"
    private const val KEY_PUB_FILE = "adb_key_pub"

    data class Result(val ok: Boolean, val output: String)

    /** 常见的无线调试端口：classic 模式固定 5555；Android 11+ 无线调试是随机高位端口 */
    fun localIp(): String {
        return runCatching {
            java.net.NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && it.name.startsWith("wlan") }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is java.net.Inet4Address }
                ?.hostAddress
        }.getOrNull() ?: "127.0.0.1"
    }

    /**
     * 读取/生成 RSA 密钥对。
     * 私钥与公钥分别用 PKCS8 / X509 编码存进私有目录，权限 0600。
     * 注意：绝对不能"从私钥重建公钥时把指数硬编码成 65537"——
     * privateExponent 是私钥指数，不是公钥指数，那样重建出来是错的密钥。
     */
    private fun loadOrCreateKey(ctx: Context): KeyPair {
        val privFile = java.io.File(ctx.filesDir, KEY_FILE)
        val pubFile = java.io.File(ctx.filesDir, KEY_PUB_FILE)
        if (privFile.exists() && pubFile.exists()) {
            runCatching {
                val kf = java.security.KeyFactory.getInstance("RSA")
                val priv = kf.generatePrivate(
                    java.security.spec.PKCS8EncodedKeySpec(privFile.readBytes())
                ) as RSAPrivateKey
                val pub = kf.generatePublic(
                    java.security.spec.X509EncodedKeySpec(pubFile.readBytes())
                ) as RSAPublicKey
                return KeyPair(pub, priv)
            }
        }
        val gen = KeyPairGenerator.getInstance("RSA")
        gen.initialize(2048)
        val kp = gen.generateKeyPair()
        runCatching {
            privFile.writeBytes(kp.private.encoded)
            privFile.setReadable(false, false)
            privFile.setReadable(true, true)
            pubFile.writeBytes(kp.public.encoded)
        }
        return kp
    }

    /** adb 公钥格式：base64("struct RSAPublicKey + user@host") */
    private fun encodePublicKey(pub: RSAPublicKey): String {
        val eStr = pub.publicExponent.toByteArray()
        val nStr = pub.modulus.toByteArray()
        // AOSP 用 little-endian uint32 表示长度
        val out = java.io.ByteArrayOutputStream()
        fun putIntLE(v: Int) {
            out.write(v and 0xff)
            out.write((v shr 8) and 0xff)
            out.write((v shr 16) and 0xff)
            out.write((v shr 24) and 0xff)
        }
        putIntLE(eStr.size); out.write(eStr)
        putIntLE(nStr.size); out.write(nStr)
        val body = android.util.Base64.encodeToString(
            out.toByteArray(), android.util.Base64.NO_WRAP
        )
        return body + " EGG-ops@android"
    }

    private fun checksum(data: ByteArray): Int {
        var s = 0
        for (b in data) s += b.toInt() and 0xff
        return s
    }

    private fun send(out: OutputStream, cmd: Int, arg0: Int, arg1: Int, data: ByteArray) {
        val len = data.size
        val buf = ByteBuffer.allocate(24 + len).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(cmd)
        buf.putInt(arg0)
        buf.putInt(arg1)
        buf.putInt(len)
        buf.putInt(checksum(data))
        buf.putInt(cmd xor 0xffffffff.toInt())
        buf.put(data)
        out.write(buf.array())
        out.flush()
    }

    private class Packet(val cmd: Int, val arg0: Int, val arg1: Int, val data: ByteArray)

    private fun read(inp: DataInputStream): Packet {
        val head = ByteArray(24)
        inp.readFully(head)
        val b = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = b.int
        val arg0 = b.int
        val arg1 = b.int
        val len = b.int
        b.int // checksum
        val magic = b.int
        if ((cmd xor 0xffffffff.toInt()) != magic) {
            throw IllegalStateException("包 magic 校验失败 cmd=$cmd")
        }
        val data = if (len > 0) {
            ByteArray(len).also { inp.readFully(it) }
        } else ByteArray(0)
        return Packet(cmd, arg0, arg1, data)
    }

    private fun cmdName(c: Int): String = when (c) {
        A_CNXN -> "CNXN"; A_AUTH -> "AUTH"; A_OPEN -> "OPEN"
        A_OKAY -> "OKAY"; A_CLSE -> "CLSE"; A_WRTE -> "WRTE"
        else -> "0x" + Integer.toHexString(c)
    }

    /**
     * 连接并完成握手，返回已认证的 socket。
     *
     * @param onNeedAuth 需要用户在手机屏幕上点「允许」时回调（用于提示 UI）
     */
    private fun handshake(
        host: String,
        port: Int,
        ctx: Context,
        onNeedAuth: (() -> Unit)? = null
    ): Socket {
        val socket = Socket()
        socket.connect(InetSocketAddress(host, port), 5000)
        socket.soTimeout = 15000
        val out = socket.getOutputStream()
        val inp = DataInputStream(socket.getInputStream())

        val banner = "host::\u0000".toByteArray(Charsets.UTF_8)
        send(out, A_CNXN, A_VERSION, MAX_DATA, banner)

        val kp = loadOrCreateKey(ctx)
        var publishedKey = false
        // 发过签名的次数。adbd 的语义差异：
        //  - 标准实现：签名无效 → 回 AUTH_SIGNATURE(2) 要求发公钥；
        //  - 部分实现（实测荣耀 MagicOS 的 adbd）：签名无效 → 直接重发 AUTH_TOKEN(1)。
        //    若只认 AUTH_SIGNATURE，公钥永远发不出去，握手死锁。
        // 因此这里同时兼容两条路径：第二次收到 TOKEN 就认为签名不被信任，改发公钥。
        var signedCount = 0

        while (true) {
            val p = read(inp)
            Log.d(TAG, "recv " + cmdName(p.cmd) + " arg0=" + p.arg0)
            when (p.cmd) {
                A_CNXN -> {
                    // 认证通过（或本来就不需要认证）
                    return socket
                }
                A_AUTH -> {
                    when (p.arg0) {
                        AUTH_TOKEN -> {
                            if (signedCount == 0) {
                                // 首次：用私钥对 token 做 SHA1withRSA 签名
                                val sig = Signature.getInstance("SHA1withRSA")
                                sig.initSign(kp.private)
                                sig.update(p.data)
                                send(out, A_AUTH, AUTH_SIGNATURE, 0, sig.sign())
                                signedCount++
                            } else {
                                // 已签过名仍收到新 token → 密钥未被信任，交公钥等用户点允许
                                if (publishedKey) {
                                    socket.close()
                                    throw IllegalStateException("授权被拒绝：请在手机屏幕弹窗中允许调试")
                                }
                                publishPublicKey(out, kp, onNeedAuth)
                                publishedKey = true
                                socket.soTimeout = 60000
                            }
                        }
                        AUTH_SIGNATURE -> {
                            // 标准路径：服务端明确要求公钥
                            if (publishedKey) {
                                socket.close()
                                throw IllegalStateException("授权被拒绝：请在手机屏幕弹窗中允许调试")
                            }
                            publishPublicKey(out, kp, onNeedAuth)
                            publishedKey = true
                            // 等用户点允许，放宽超时
                            socket.soTimeout = 60000
                        }
                        else -> throw IllegalStateException("未知 AUTH 类型 " + p.arg0)
                    }
                }
                else -> throw IllegalStateException("握手期间收到意外包 " + cmdName(p.cmd))
            }
        }
    }

    /** 发公钥给 adbd，并回调提示 UI（用户需在手机上点允许）。 */
    private fun publishPublicKey(
        out: OutputStream,
        kp: KeyPair,
        onNeedAuth: (() -> Unit)?
    ) {
        onNeedAuth?.invoke()
        val pub = encodePublicKey(kp.public as RSAPublicKey)
        send(out, A_AUTH, AUTH_RSAPUBLICKEY, 0, (pub + "\u0000").toByteArray(Charsets.UTF_8))
    }

    /**
     * 在已认证连接上执行一条 shell 命令，收集 stdout+stderr。
     * adb 的 shell 服务会把命令输出合并成一路流返回。
     */
    fun shell(host: String, port: Int, command: String, ctx: Context, onNeedAuth: (() -> Unit)? = null): Result {
        return runCatching {
            val socket = handshake(host, port, ctx, onNeedAuth)
            socket.use { s ->
                val out = s.getOutputStream()
                val inp = DataInputStream(s.getInputStream())
                val localId = 1
                send(out, A_OPEN, localId, 0, ("shell:" + command + "\u0000").toByteArray(Charsets.UTF_8))

                val sb = StringBuilder()
                var remoteId = 0
                var opened = false

                while (true) {
                    val p = read(inp)
                    when (p.cmd) {
                        A_OKAY -> {
                            if (!opened) { opened = true; remoteId = p.arg0 }
                        }
                        A_WRTE -> {
                            remoteId = p.arg0
                            sb.append(String(p.data, Charsets.UTF_8))
                            // 必须回 OKAY 才能继续收数据（流控）
                            send(out, A_OKAY, localId, remoteId, ByteArray(0))
                        }
                        A_CLSE -> {
                            send(out, A_CLSE, localId, p.arg0, ByteArray(0))
                            return@use Result(true, sb.toString())
                        }
                        else -> Log.d(TAG, "shell 期间忽略 " + cmdName(p.cmd))
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                Result(true, sb.toString())
            }
        }.getOrElse { e ->
            Log.w(TAG, "shell 失败: " + e.message, e)
            Result(false, (e.message ?: "adb 连接失败"))
        }
    }

    /** 探测端口是否可连，返回耗时 ms；失败返回 -1 */
    fun probe(host: String, port: Int): Long {
        val t0 = System.currentTimeMillis()
        return runCatching {
            Socket().use { s ->
                s.connect(InetSocketAddress(host, port), 1500)
            }
            System.currentTimeMillis() - t0
        }.getOrDefault(-1L)
    }
}
