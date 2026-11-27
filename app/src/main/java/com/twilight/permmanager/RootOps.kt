package com.twilight.permmanager

import android.content.Context
import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * 设备能力集合（v2.0.4）。
 *
 * 本文件里有两类能力，可用通道不同，不要混为一谈：
 *
 *  1) **冻结应用**（[setSuspended] / [isSuspended]）——走 `pm suspend` / `pm unsuspend`。
 *     真机实证：Shizuku 的 ADB 身份（uid=2000 shell）即可执行，**不需要 Root**。
 *     因此这里走 [ShellExecutor.exec]，由它按 Root → Shizuku → Adb 自动降级。
 *     门禁用 [canSuspend] / [canSuspendCached]。
 *
 *  2) **硬件开关**（[setHwCap] / [isHwCapDenied]）——分两条路：
 *     a. **svc 类**（Wi-Fi / 移动数据 / 蓝牙）：命令形如 `svc wifi disable`。
 *        v2.0.4 真机实证：Shizuku 的 shell 身份（uid=2000）即可执行并生效，
 *        **不需要 Root**。所以这类走 [ShellExecutor.exec]，门禁用 [isCapUsable]。
 *     b. **AppOps / settings 类**（摄像头 / 麦克风 / 定位 / 传感器 / NFC）：
 *        改 global/secure 表或 uid 级 AppOps，在 shell 身份下会被拒，是真正的 Root 专属。
 *        命令用 [ChannelRouter.execRoot]，门禁看 [CapChannel.ROOT]。
 *
 * ================== 为什么要有这个文件 ==================
 *
 * 本 app 之前的定位是「三通道任选其一都可用」，因此所有功能都只取三通道的交集
 * （`cmd appops set` + `pm grant/revoke`）。这是有意的取舍，不是能力缺失。
 * 这里的路线是 **能力协商（capability negotiation）**，而不是「Root 按钮亮/灰」：
 *
 *  - 有通道：入口正常显示、可点，功能真的生效；
 *  - 无 Root：入口不隐藏（隐藏会让用户以为 app 没这个功能），而是折叠成一行说明
 *    「当前设备未 Root，此功能不可用」，点不动、不报错、不弹 toast 骂人。
 *
 * 这样 Shizuku 用户不会看到一堆报错按钮，Root 用户也不会被阉割。
 *
 * ================== 一个必须注意的坑 ==================
 *
 * 判断 Root **绝对不能**用 `Runtime.exec("id -u")` 看输出是不是 0 就完事，
 * 也不能用本工程 Linux proot 终端里的 `uid=0` —— 那是 proot 给的假 root。
 * 必须走 [ChannelRouter.probeRoot] / [execRoot]，它是真的 fork 出 `su -c` 并检查返回，
 * 用户在 Magisk 弹窗点「拒绝」时也能正确判成不可用。
 */
object RootOps {

    /** 设备级硬件开关的定义。 */
    /**
     * 能力通道：决定这一项开关到底需要什么权限。
     *
     * v2.0.4 真机实测推翻了旧假设「硬件开关必须 Root」：
     * wifi / mobile data 用 `svc wifi disable` / `svc data disable`，
     * 在 Shizuku（uid=2000 shell）下就完全生效，根本不需要 Root。
     * 把这个事实写进枚举，避免 UI 把所有开关无差别标成「需 Root」。
     */
    enum class CapChannel {
        /** 只要有任一 shell 通道（Shizuku / Adb / Root）即可。 */
        SHELL,
        /** 必须是真 Root。 */
        ROOT,
        /** 应用自身权限（如悬浮窗），不走 shell。 */
        APP
    }

    /** 设备级能力开关的定义。 */
    enum class HwCap(
        val label: String,
        val ops: List<String>,
        /** 全局设置项；非 null 时优先用 `settings put global` 关闭，覆盖面更广。 */
        val globalSetting: String? = null,
        val hint: String,
        /** 执行所需通道。 */
        val channel: CapChannel = CapChannel.ROOT,
        /** 直接执行的 shell 命令模板，%s 会被替换为 on/off 语义。null 表示走 ops 逻辑。 */
        val svcCmd: String? = null
    ) {
        CAMERA(
            label = "摄像头",
            ops = listOf("CAMERA"),
            hint = "关闭后所有应用都无法调用摄像头（含后台扫码、视频通话）",
            channel = CapChannel.SHELL
        ),
        MICROPHONE(
            label = "麦克风",
            ops = listOf("RECORD_AUDIO"),
            hint = "关闭后所有应用都无法录音（含语音助手、通话录音）",
            channel = CapChannel.SHELL
        ),
        LOCATION(
            label = "定位",
            ops = listOf("COARSE_LOCATION", "FINE_LOCATION"),
            globalSetting = "location_mode",
            hint = "关闭后所有应用都无法获取位置（含导航、外卖）",
            channel = CapChannel.SHELL
        ),
        BODY_SENSORS(
            label = "身体传感器",
            ops = listOf("BODY_SENSORS"),
            hint = "关闭后健康类应用读不到心率、步数等传感器数据",
            channel = CapChannel.SHELL
        ),
        // v2.0.6 修复：NFC 原本写成 AppOps op "NFC_CHANGE"，该 op 名在本 ROM 不存在——
        //   实测 `cmd appops query-op NFC_CHANGE ignore` -> Error: Unknown operation string
        // 导致 NFC 开关无论怎么点都必然失败。
        // 正确通道是 svc（实测 svc nfc disable -> dumpsys mState=off，真生效），
        // 与 Wi-Fi/蓝牙/数据同属 svc 类，故 ops 置空、改走 svcCmd。
        NFC(
            label = "NFC",
            ops = emptyList(),
            hint = "关闭后无法刷卡、无法读写 NFC 标签",
            channel = CapChannel.SHELL,
            svcCmd = "svc nfc %s"
        ),
        WIFI(
            label = "Wi-Fi",
            ops = emptyList(),
            hint = "关闭后本机断开所有 Wi-Fi，移动数据不受影响（Shizuku 即可）",
            channel = CapChannel.SHELL,
            svcCmd = "svc wifi %s"
        ),
        MOBILE_DATA(
            label = "移动数据",
            ops = emptyList(),
            hint = "关闭后无法使用蜂窝流量上网，Wi-Fi 不受影响（Shizuku 即可）",
            channel = CapChannel.SHELL,
            svcCmd = "svc data %s"
        ),
        BLUETOOTH(
            label = "蓝牙",
            ops = emptyList(),
            hint = "关闭蓝牙射频（耳机、手表、车机全部断开）",
            channel = CapChannel.SHELL,
            svcCmd = "svc bluetooth %s"
        );
    }

    /** Root 是否可用（走真实 su 探测，非缓存）。 */
    suspend fun canRoot(force: Boolean = false): Boolean =
        runCatching { ChannelRouter.probeRoot(force).available }.getOrDefault(false)

    /**
     * 同步版：只读缓存，绝不 fork 进程，可以在 Composable 里安全调用。
     * 用于决定 UI 要不要「折叠」入口。
     */
    fun canRootCached(): Boolean = runCatching { ChannelRouter.probeRootCached() }.getOrDefault(false)

    /**
     * 这一项能力在当前设备上到底能不能用。
     *
     * v2.0.4 真机实测结论：svc 类（Wi-Fi / 移动数据）在 Shizuku 下就生效，
     * 不能因为它没 Root 就把开关一起禁掉 —— 那是把可用的功能锁死。
     */
    fun isCapUsable(cap: HwCap, rootOk: Boolean): Boolean = when (cap.channel) {
        CapChannel.SHELL -> ShellExecutor.canExec()
        CapChannel.ROOT -> rootOk
        CapChannel.APP -> true
    }

    // ==================== 应用冻结（pm suspend） ====================

    /**
     * 冻结 / 解冻单个应用。
     *
     * 为什么用 `pm suspend` 而不是 `pm disable`：
     *  - `pm disable` 会把包变成 disabled 状态，图标直接从桌面消失、开机也不启动，
     *    用户会以为应用被卸载了，误操作成本极高；
     *  - `pm suspend` 是官方「暂停」语义：应用保留在桌面、保留数据、保留图标，
     *    但 Activity 无法启动、后台任务被掐断、通知被静音。它**可逆、温和、可解释**，
     *    更符合「暂时按住某个应用」这个真实需求。
     *
     * 注意：`pm suspend` 要求 targetSdk >= 24 的系统支持（Android 7.0+），本 app minSdk 已满足。
     * 部分 ROM 需要同时传 `--user 0`，这里统一带上。
     *
     * @return Pair(是否成功, 给用户看的说明)
     */
    suspend fun setSuspended(pkg: String, suspend: Boolean): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            // 注意：**冻结不需要 Root**。
            // `pm suspend` 是 shell(uid=2000) 就能执行的系统包管理命令，
            // 所以 Shizuku / ADB 通道完全够用，只有连 Shizuku 都没有时才真的做不了。
            // 这正是把「冻结」和「全局硬件开关」分开判断的原因。
            if (!canSuspend()) return@withContext false to "未检测到可用的 Shell 通道（需要 Shizuku 或 Root）"
            val sub = if (suspend) "suspend" else "unsuspend"
            // 走 exec 而非 execRoot：优先级 Root > Shizuku > Adb，任何一条能跑通就行。
            val (out, code) = runCatching { ShellExecutor.exec("pm $sub --user 0 $pkg") }
                .getOrElse { e -> return@withContext false to "命令异常：${e.message}" }

            if (code == 0) {
                // 解冻后补一次 force-stop：被 suspend 期间系统可能已经杀掉进程，
                // 不补这一刀，部分 ROM 上应用会停在「半死」状态（进程在但 Activity 起不来）。
                if (!suspend) {
                    runCatching { ShellExecutor.exec("am force-stop $pkg") }
                }
                true to if (suspend) "已冻结" else "已解冻"
            } else {
                // 常见失败原因：ROM 阉割了 pm suspend（部分国产 ROM 会返回 Unknown command）
                false to "系统不支持或执行失败：${out.trim().take(120)}"
            }
        }

    /**
     * 当前是否有任一 Shell 通道能执行 `pm suspend`。
     *
     * 与 [canRoot] 分开：冻结只要 shell 就够，不该因为没 Root 就把入口做成不可用。
     * Shizuku 已授权时 probeRootCached() 可能为 false，但冻结依然可用。
     */
    fun canSuspend(): Boolean = ShellExecutor.canExec()

    /**
     * 供 UI 渲染使用的同步判断（绝不做真 fork，避免卡住 Compose 帧）。
     */
    fun canSuspendCached(): Boolean = ShellExecutor.canExec()

    /**
     * 查询某个包当前是否处于 suspended 状态。
     *
     * 判据：`dumpsys package <pkg>` 里出现 `suspended=true`。
     * 这里用 `grep` 落地判断，避免在 Kotlin 里跑正则处理几万行 dumpsys 输出。
     */
    suspend fun isSuspended(pkg: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val (out, _) = ShellExecutor.exec("dumpsys package $pkg | grep -i 'suspended='")
            out.contains("suspended=true")
        }.getOrDefault(false)
    }

    // ==================== 设备级硬件开关 ====================

    /**
     * 全局开启/关闭某个硬件能力。
     *
     * 实现策略两层：
     *  1. 若该能力有 `globalSettings` 项（目前只有定位），先写 settings —— 这是系统级总闸，
     *     覆盖面最广，连系统 UI 的快捷开关都会同步变灰；
     *  2. 无论有没有总闸，都对相关 AppOps 做 `--uid` 批量限制。
     *     注意用 `cmd appops set --uid <op> deny` 的 **uid 模式**，影响的是整个 uid，
     *     才能做到「全局」；如果只 `cmd appops set <pkg> <op> deny` 就只影响单个包。
     *
     * @param deny true = 禁用该硬件；false = 恢复为 default（交还系统默认策略）
     * @return Pair(是否成功, 说明)
     */
    suspend fun setHwCap(cap: HwCap, deny: Boolean): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            // ===== 分支 A：走 svc 命令的能力（Wi-Fi / 移动数据 / 蓝牙） =====
            // 真机实测：svc wifi disable / svc data disable 在 Shizuku（uid=2000 shell）
            // 下就完全生效，不需要 Root。所以这里走 ShellExecutor 的降级链，而不是 execRoot。
            val tpl = cap.svcCmd
            if (tpl != null) {
                val arg = if (deny) "disable" else "enable"
                val cmd = tpl.format(arg)
                val (out, code) = runCatching { ShellExecutor.exec(cmd) }
                    .getOrElse { "ERR" to -1 }
                if (code != 0) {
                    return@withContext false to "命令失败：${out.trim().take(120)}"
                }
                // v2.0.6：svc 命令成功后状态切换并非瞬时完成——真机实测蓝牙开启需约 2.1s
                //   （最慢一次等过 5s）才在 dumpsys 里体现，NFC 约 0.3s，Wi-Fi/数据近乎即时。
                //   原实现在写入后立刻回读，读到旧状态就误报「厂商 ROM 限制」。
                //
                // 轮询策略（自适应）：蓝牙状态机最慢，给 12 轮 x 500ms（约 6s）；
                //   其余能力 8 轮 x 400ms（约 3s）。命中期望值立刻 break，不做无谓等待。
                val maxRound = if (cap == HwCap.BLUETOOTH) 12 else 8
                val gapMs = if (cap == HwCap.BLUETOOTH) 500L else 400L
                var applied: Boolean? = null
                var rounds = 0
                for (i in 0 until maxRound) {
                    rounds = i + 1
                    val v = readSvcState(cap)
                    if (v != null) applied = v
                    if (v == deny) break
                    if (i < maxRound - 1) delay(gapMs)
                }
                val costMs = (rounds - 1) * gapMs
                // 三种结果分别措辞，避免「读不出」和「真没切换」被混为一谈：
                //   applied == deny        -> 确认为成功，附带耗时（>1s 才提，避免噪声）
                //   applied == null        -> 全程读不出状态，如实说「无法确认」，但命令确实发出去了
                //   applied == !deny       -> 查到状态且与期望相反，才是真的没切换
                val msg = when {
                    applied == deny -> {
                        val act = if (deny) "已关闭" else "已开启"
                        if (costMs >= 1000) "$act${cap.label}（耗时${costMs / 1000.0f}秒）" else "$act${cap.label}"
                    }
                    applied == null ->
                        "${cap.label}指令已发送，但多次回读均无法确认当前状态，请手动查看系统设置"
                    else ->
                        "${cap.label}指令返回成功，但${costMs / 1000.0f}秒内状态未切换，可能被厂商 ROM 限制"
                }
                // 判真语义：只有回读到状态且等于期望值才算成功。
                //   读不出（null）不算成功——宁可提示用户手动确认，也不谎报「已关闭」。
                val ok = applied == deny
                return@withContext ok to msg
            }
            // ===== 分支 B：AppOps 路线（摄像头/麦克风/定位/传感器/NFC） =====
            //
            // v2.0.6 修复（本节原来的实现全线失效，历史坑记在这里防止被改回去）：
            //
            //  坑1：原代码写 `cmd appops set --uid $op deny`，把 op 名（CAMERA）当 uid 传。
            //       实测：`cmd appops set --uid CAMERA deny`
            //             -> Error: Unknown operation string: deny
            //       --uid 后面**必须跟数字 UID**，不能跟 op 名。
            //
            //  坑2：原代码硬性要求 Root（if (!canRoot()) return ...）。
            //       实测 shell(uid=2000) 即可执行 `cmd appops set <pkg> <OP> ignore`，
            //       Shizuku 通道完全够用。绑 Root 等于把可用功能在无 Root 机器上锁死，
            //       而绝大多数用户（含当前测试机）恰恰没有 Root。
            //
            //  坑3：AppOps 的「拒绝」在 UID 模式下的取值是 **ignore**，不是 deny。
            //       实测输出 `CAMERA: ignore` / `Uid mode: CAMERA: ignore`。
            //
            // 采用**包级**作用域（cmd appops set <pkg> <OP> ignore），刻意不用 --uid：
            // 包级只动这个包，可解释、可回滚；uid 模式会连带同 uid 的所有包，
            // 属于「一刀切」型操作，与本项目「影响面必须可控」的原则冲突。
            if (!ShellExecutor.canExec()) {
                return@withContext false to "未检测到可用的 Shell 通道（需要 Shizuku 或 Root）"
            }

            // 1) 有系统级总闸的先写总闸（目前只有定位），覆盖面最广。
            val errs = mutableListOf<String>()
            cap.globalSetting?.let { key ->
                val g = if (cap == HwCap.LOCATION) {
                    "settings put secure location_mode ${if (deny) 0 else 3}"
                } else {
                    "settings put global $key ${if (deny) 0 else 1}"
                }
                val (out, code) = runCatching { ShellExecutor.exec(g) }.getOrElse { "ERR" to -1 }
                if (code != 0) errs += out.trim().take(60)
            }

            // 2) 逐包写 AppOps，并统计真正成功的包数。
            val pkgUids = packageUids()
            if (pkgUids.isEmpty()) {
                return@withContext false to "无法枚举应用列表（pm 通道异常）"
            }
            val mode = if (deny) "ignore" else "allow"
            var okPkgs = 0
            cap.ops.forEach { op ->
                pkgUids.forEach { pkg ->
                    val (_, code) = runCatching {
                        ShellExecutor.exec("cmd appops set $pkg $op $mode")
                    }.getOrElse { "ERR" to -1 }
                    if (code == 0) okPkgs++
                }
            }

            // 3) 回读校验：不能只看命令退出码，要看真实生效数量。
            val hit = countOpDenied(cap)

            val total = pkgUids.size * cap.ops.size
            when {
                okPkgs == 0 -> false to "全部失败：${errs.joinToString("; ").take(140)}"
                // 期望关闭却一个都没关成 -> 是真失败，不能报成功
                deny && hit == 0 -> false to "命令已执行但${cap.label}未被限制（可能缺少权限）"
                // 期望开启却仍有大量包处于 ignore -> 也是失败
                !deny && hit > 0 -> false to "${cap.label}仍有 $hit 个应用处于限制状态"
                deny -> true to "已限制${cap.label}（影响 $hit/${pkgUids.size} 个应用）"
                else -> true to "已恢复${cap.label}（所有应用已解除限制）"
            }
        }

    /**
     * 枚举「包名 -> UID」。
     *
     * 用 `pm list packages -U` 一次拿全，输出形如：
     *   package:com.twilight.permmanager uid:10409
     * 比逐个 `stat /data/data/<pkg>` 快一个数量级（387 个包不会 fork 387 次进程）。
     */
    private suspend fun packageUids(): Map<String, Int> = withContext(Dispatchers.IO) {
        runCatching {
            val (out, code) = ShellExecutor.exec("pm list packages -U")
            if (code != 0) return@runCatching emptyMap<String, Int>()
            out.lineSequence().mapNotNull { line ->
                val pkg = line.substringAfter("package:", "").substringBefore(" uid:").trim()
                val uid = line.substringAfter("uid:", "").trim().toIntOrNull()
                if (pkg.isNotEmpty() && uid != null) pkg to uid else null
            }.toMap()
        }.getOrDefault(emptyMap())
    }

    /**
     * 统计当前有多少个包被限制在该能力的任一 op 上。
     *
     * 判据用 **ignore**（AppOps 在包级/UID 模式下的拒绝值），不是 deny。
     * 逐个包 `cmd appops get <pkg> <OP>` 太慢，直接用 `appops query-op <OP> ignore`
     * 由系统侧过滤，一次一条命令拿到全量列表。
     */
    private suspend fun countOpDenied(cap: HwCap): Int = withContext(Dispatchers.IO) {
        cap.ops.sumOf { op ->
            runCatching {
                val (out, code) = ShellExecutor.exec("appops query-op $op ignore 2>/dev/null")
                if (code != 0) 0 else out.lineSequence().count { it.isNotBlank() }
            }.getOrDefault(0)
        }
    }

    /**
     * 回读 svc 类能力的真实状态。
     *
     * 返回 null 表示「读不出来」（命令不可用/输出格式不符），调用方要当作未知处理，
     * 绝不能把未知当成功，也不能当失败 —— 荣耀蓝牙就是这种「命令说 Success 但状态不变」的典型。
     * 返回 true 表示该能力当前处于「关闭」状态。
     */
    suspend fun readSvcState(cap: HwCap): Boolean? = withContext(Dispatchers.IO) {
        runCatching {
            when (cap) {
                HwCap.WIFI -> {
                    val (out, code) = ShellExecutor.exec("dumpsys wifi 2>/dev/null | grep -m1 'Wi-Fi is'")
                    if (code != 0) return@withContext null
                    when {
                        out.contains("Wi-Fi is disabled") -> true
                        out.contains("Wi-Fi is enabled") -> false
                        else -> null
                    }
                }
                HwCap.MOBILE_DATA -> {
                    val (out, code) = ShellExecutor.exec("settings get global mobile_data")
                    if (code != 0) return@withContext null
                    when (out.trim()) {
                        "0" -> true
                        "1" -> false
                        else -> null
                    }
                }
                HwCap.BLUETOOTH -> {
                    val (out, code) = ShellExecutor.exec(
                        "dumpsys bluetooth_manager 2>/dev/null | grep -m1 -E 'enabled: '"
                    )
                    if (code != 0) return@withContext null
                    when {
                        out.contains("enabled: true") -> false
                        out.contains("enabled: false") -> true
                        else -> null
                    }
                }
                HwCap.NFC -> {
                    val (out, code) = ShellExecutor.exec(
                        "dumpsys nfc 2>/dev/null | grep -m1 -E 'mState='"
                    )
                    when {
                        out.contains("mState=off") -> true
                        out.contains("mState=on") -> false
                        else -> null
                    }
                }
                else -> null
            }
        }.getOrNull()
    }
    /**
     * 查询该能力当前是否处于「被限制」状态。
     *
     * v2.0.6 修复（原实现三重错误）：
     *  1. 用 [ChannelRouter.execRoot] 执行，无 Root 的机器上必然失败 -> 永远返回 false。
     *  2. 命令写 `cmd appops get --uid $op`，--uid 后面必须跟数字 UID，不能跟 op 名，
     *     实测报错：Error: No UID for CAMERA in user 0。
     *  3. 判据写 `contains("$op: deny")`，但 AppOps 的拒绝值是 **ignore** 而非 deny，
     *     实测输出 `CAMERA: ignore` / `Uid mode: CAMERA: ignore`，两边都对不上。
     *
     * 现在改为：走 ShellExecutor 通道 + 包级查询 + 判据用 ignore。
     * 读不出时返回 false（UI 上表现为「未限制」），但绝不据此谎报操作成功。
     */
    suspend fun isHwCapDenied(cap: HwCap): Boolean = withContext(Dispatchers.IO) {
        // svc 类能力（Wi-Fi / 移动数据 / 蓝牙）直接读真实状态
        if (cap.svcCmd != null) {
            return@withContext readSvcState(cap) ?: false
        }
        if (!ShellExecutor.canExec()) return@withContext false
        // 定位有系统级总闸，优先看总闸（location_mode == 0 即关闭）
        if (cap.globalSetting != null && cap == HwCap.LOCATION) {
            val (out, code) = runCatching { ShellExecutor.exec("settings get secure location_mode") }
                .getOrElse { "" to -1 }
            if (code == 0 && out.trim().toIntOrNull() == 0) return@withContext true
        }
        // 存在性判断：任意一个 op 下有 ignore 记录即视为限制中。
        // 只查第一个 op 就够（同一次开关操作对所有 op 一起写），避免进页面时多次 fork。
        val op = cap.ops.firstOrNull() ?: return@withContext false
        runCatching {
            val (out, code) = ShellExecutor.exec("appops query-op $op ignore 2>/dev/null")
            code == 0 && out.isNotBlank()
        }.getOrDefault(false)
    }

    /**
     * 统计「会被这个开关影响多少个应用」。
     *
     * 为什么必须有这个数字：
     * 一个「全局关闭摄像头」的开关，用户在没有提示的情况下点下去，
     * 后面三天都在纳闷为什么微信扫不了码 —— 这是最典型的「工具把人坑了」。
     * 把「影响 62 个应用」直接写在开关旁边，用户下手前就知道后果范围。
     */
    suspend fun affectedAppCount(ctx: Context, cap: HwCap): Int = withContext(Dispatchers.IO) {
        runCatching {
            val pm = ctx.packageManager
            val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
            val permNames = cap.ops.map { "android.permission.$it" }
            apps.count { ai ->
                runCatching {
                    val pi = pm.getPackageInfo(ai.packageName, PackageManager.GET_PERMISSIONS)
                    pi.requestedPermissions?.any { it in permNames } == true
                }.getOrDefault(false)
            }
        }.getOrDefault(0)
    }

    // ==================== 变更历史写入 ====================

    /**
     * 往变更历史写一条冻结/开关记录。
     *
     * 与 [PermRepo] 的自动 diff 不同，这里是**用户主动操作后立刻写**，
     * 不等下一次扫描。原因：用户点完「冻结」按钮后马上就想在历史里看到它，
     * 如果等下次扫描，中间可能隔几个小时，体验上像没生效。
     */
    fun recordChange(
        ctx: Context,
        pkg: String,
        appLabel: String,
        itemLabel: String
    ) {
        runCatching {
            Store.appendHistory(
                ctx,
                listOf(
                    HistoryItem(
                        packageName = pkg,
                        appLabel = appLabel,
                        permission = "suspend",
                        permLabel = itemLabel,
                        type = ChangeType.SUSPEND,
                        timeMillis = System.currentTimeMillis()
                    )
                )
            )
        }
    }
}
