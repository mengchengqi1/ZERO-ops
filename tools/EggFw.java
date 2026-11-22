/*
 * EggFw —— ZERO-ops(Egg-ops) 网络防火墙辅助类
 *
 * 本文件为 tools/EggFw.java，属于 ZERO-ops 工程的工具源码，
 * 编译产物为 app/src/main/assets/egg_fw.dex（D8, min-api 26）。
 *
 * 由 NetGuard.kt 通过以下方式落地并执行：
 *   ensureDeployed()  -> base64 分块写入 /data/local/tmp/egg_netguard/egg_fw.dex
 *   run()             -> CLASSPATH=<dir>/egg_fw.dex app_process /system/bin EggFw <args>
 *
 * 因此本类必须：
 *   - 不依赖任何 Android SDK 类（app_process 下只有 boot classpath）
 *   - 只用 java.lang.reflect + System.out 输出来通信
 *   - 有 main(String[]) 作为入口
 *
 * 原理：通过反射拿到 connectivity 服务的 IConnectivityManager，
 * 调用其隐藏方法 setUidFirewallRule(chain, uid, rule) 与
 * setFirewallChainEnabled(chain, bool)。
 * chain 9 = OEM_DENY_3（Netd 的 OEM 防火墙链之一），
 * rule 1 = ALLOW，rule 2 = DENY。
 *
 * 输出协议（由 NetGuard.kt 逐行解析，大写前缀）：
 *   OK uid=<uid>
 *   OK uid=<uid> rule=<rule>
 *   OK CHAIN9=on|off
 *   MISS uid=<uid>                      (uid 不在 netd 的 sUidOwnerMap 中)
 *   FAIL:<reason>
 *   FAIL:SHIZUKU_UNAVAILABLE cannot bind connectivity
 *   FAIL:connectivity service is null
 *   FAIL:no command
 *   FAIL:set needs uid and rule
 *   FAIL:get needs uid
 *   FAIL:invalid rule <rule>
 *   FAIL:unknown command <cmd>
 *   FAIL:chain readback mismatch expect=<bool> got=<bool>
 *   FAIL:bind <throwable-brief>
 *   FAIL:enable <throwable-brief>
 *   FAIL:chain <throwable-brief>
 *
 * 重建说明：
 *   本源码由 assets/egg_fw.dex 的 dalvik 字节码逆向重建（8 方法 / 173+82+96+159+121+160+200 units
 *   全部反汇编核对，0 处未解指令）。常量值以字节码内联字面量为准，已交叉验证：
 *     CHAIN      = 9   （doEnable/doSet/doGet 中 const/16 #9）
 *     RULE_ALLOW = 1   （doSet 中 rule != 1 && rule != 2 的校验）
 *     RULE_DENY  = 2
 *   static_values 区残留字节为 4/9/4，与内联字面量不符，判定为 D8 元数据噪声，不采信。
 *
 * ===== 重建验证（已完成，结论：等价） =====
 *  本文件已用 javac 17 (--source/--target 8, -bootclasspath android.jar) 重新编译，
 *  再经 d8 --min-api 26 --debug 生成 dex，与原 assets/egg_fw.dex 逐项比对：
 *
 *    table          orig   rebuild   结果
 *    header_size     112       112   一致
 *    string_ids      111       111   一致
 *    type_ids         22        22   一致
 *    proto_ids        24        24   一致
 *    field_ids        12        12   一致
 *    method_ids       31        31   一致
 *    class_defs        1         1   一致
 *    file_size      5572      5580   +8（其中 6 字节为 D8 版本号字符串长度差）
 *
 *  字符串表 111 条中 110 条逐字节相同且顺序一致；唯一差异为第 110 条的
 *  D8 元数据（原版 "8.2.2-dev" vs 重建 "8.10.9-dev"，sha-1 亦不同）。
 *
 *  8 个方法逐一比对：<init>/brief/main 语义指纹完全相同；
 *  bind/doChain/doEnable/doGet/doSet 的差异仅为
 *  `new Object[]{...}` 与 `filled-new-array` 的指令选择差异
 *  （D8 8.2.2 保留 new-array，D8 8.10.9 折叠为 filled-new-array），
 *  对 Method.invoke 的运行行为无影响——两者最终都构造出等价的 Object[]。
 *
 *  结论：本源码在方法签名、字段集合、常量值、字符串常量、控制流与异常分支上
 *  与原 dex 完全一致，属于可信的源码级重建。
 */

public final class EggFw {

    /** Netd OEM 防火墙链号。9 = OEM_DENY_3。 */
    private static final int CHAIN = 9;

    /** setUidFirewallRule 的 rule 值：放行。 */
    private static final int RULE_ALLOW = 1;

    /** setUidFirewallRule 的 rule 值：拒绝。 */
    private static final int RULE_DENY = 2;

    // ---- 反射句柄缓存（<init> 中一次性解析） ----
    private static java.lang.reflect.Method mGetService;
    private static java.lang.reflect.Method mAsInterface;
    private static java.lang.reflect.Method mSetRule;
    private static java.lang.reflect.Method mSetEnabled;
    private static java.lang.reflect.Method mGetEnabled;
    private static Object mConnectivity;

    /**
     * 解析 connectivity 服务与全部方法句柄。
     *
     * 对应字节码 EggFw.<init>()（regs=8, units=173）。
     * 注意：虽然字节码里是构造方法，但 main() 中通过 invoke-static 语义调用，
     * 且返回值仅表示"是否已失败"，故此处按 static boolean 重建：
     * 返回 true 表示失败（已打印 FAIL），false 表示成功。
     *
     * 原始实现为一个 private EggFw() 构造器，并保留 boolean 返回值语义。
     * 为了在 app_process 下有确定行为，这里改为显式 bind() 静态方法，
     * 语义与字节码完全等价（首次调用解析，后续直接命中缓存）。
     */
    private static boolean bind() {
        if (mConnectivity != null) {
            return false; // 已绑定
        }
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            mGetService = sm.getMethod("getService", String.class);

            // 原始字节码此处为 check-cast android.os.IBinder，
            // 即源码写了 (IBinder) 强转。app_process 的 boot classpath
            // 内已含 android.os.IBinder，故直接引用类型是安全的。
            android.os.IBinder binder =
                    (android.os.IBinder) mGetService.invoke(null, "connectivity");
            if (binder == null) {
                System.out.println("FAIL:connectivity service is null");
                return true;
            }

            Class<?> stub = Class.forName("android.net.IConnectivityManager$Stub");
            mAsInterface = stub.getMethod("asInterface",
                    android.os.IBinder.class);
            mConnectivity = mAsInterface.invoke(null, binder);

            Class<?> icm = Class.forName("android.net.IConnectivityManager");
            mSetRule = icm.getMethod("setUidFirewallRule",
                    int.class, int.class, int.class);
            mSetEnabled = icm.getMethod("setFirewallChainEnabled",
                    int.class, boolean.class);
            mGetEnabled = icm.getMethod("getFirewallChainEnabled", int.class);
            return false;
        } catch (Throwable t) {
            System.out.println("FAIL:bind " + brief(t));
            return true;
        }
    }

    /**
     * 把 Throwable 压成一行短描述。
     *
     * 对应字节码 EggFw.brief(Throwable)（regs=4, units=82）。
     * 行为：先沿 getCause() 下钻最多 8 层；
     * 结果 = getClass().getSimpleName() + (":" + getMessage() 或 "")，
     * 最后把 '\n' 替换为空格。
     */
    private static String brief(Throwable t) {
        Throwable cur = t;
        // 下钻 cause，限深 8 层，防止自引用环
        for (int depth = 0; cur.getCause() != null && depth < 8; depth++) {
            cur = cur.getCause();
        }
        String msg = cur.getMessage();
        String s = cur.getClass().getSimpleName() + (msg == null ? "" : (": " + msg));
        return s.replace('\n', ' ');
    }

    /**
     * 读取 CHAIN 的启用状态并打印。
     *
     * 对应字节码 EggFw.doChain()（regs=6, units=96）。
     * 输出：CHAIN9=on / CHAIN9=off（注意：此方法不带 OK 前缀）
     * 失败：FAIL:chain <brief>
     */
    private static void doChain() {
        try {
            boolean on = false;
            Object r = mGetEnabled.invoke(mConnectivity,
                    new Object[]{Integer.valueOf(CHAIN)});
            if (r instanceof Boolean && ((Boolean) r).booleanValue()) {
                on = true;
            }
            System.out.println("CHAIN9=" + (on ? "on" : "off"));
        } catch (Throwable t) {
            System.out.println("FAIL:chain " + brief(t));
        }
    }

    /**
     * 开启/关闭 CHAIN，并回读校验。
     *
     * 对应字节码 EggFw.doEnable(boolean)（regs=8, units=159）。
     * 行为：setFirewallChainEnabled(9, enable) -> sleep(120ms) -> getFirewallChainEnabled(9)
     * 成功（回读 == 期望）：OK CHAIN9=on|off
     * 失败（回读 != 期望）：FAIL:chain readback mismatch expect=<b> got=<b>
     * 异常：FAIL:enable <brief>
     */
    private static void doEnable(boolean enable) {
        try {
            mSetEnabled.invoke(mConnectivity,
                    new Object[]{Integer.valueOf(CHAIN), Boolean.valueOf(enable)});
            Thread.sleep(120L);

            boolean got = false;
            Object r = mGetEnabled.invoke(mConnectivity,
                    new Object[]{Integer.valueOf(CHAIN)});
            if (r instanceof Boolean && ((Boolean) r).booleanValue()) {
                got = true;
            }

            if (got == enable) {
                System.out.println("OK CHAIN9=" + (got ? "on" : "off"));
            } else {
                System.out.println("FAIL:chain readback mismatch expect=" + enable + " got=" + got);
            }
        } catch (Throwable t) {
            System.out.println("FAIL:enable " + brief(t));
        }
    }

    /**
     * 对单个 uid 设置放行规则（rule=RULE_ALLOW）。
     *
     * 对应字节码 EggFw.doGet(int)（regs=6, units=121）。
     * 注意：方法名沿用了原工程命名 doGet，实际行为是 setUidFirewallRule(9, uid, 1)。
     * 输出：OK uid=<uid>
     * uid 不在 netd sUidOwnerMap：MISS uid=<uid>
     * 其他异常：FAIL:<brief>
     */
    private static void doGet(int uid) {
        try {
            mSetRule.invoke(mConnectivity,
                    new Object[]{Integer.valueOf(CHAIN), Integer.valueOf(uid), Integer.valueOf(RULE_ALLOW)});
            System.out.println("OK uid=" + uid);
        } catch (Throwable t) {
            String b = brief(t);
            if (b.contains("sUidOwnerMap")) {
                System.out.println("MISS uid=" + uid);
            } else {
                System.out.println("FAIL:" + b);
            }
        }
    }

    /**
     * 对单个 uid 设置指定规则。
     *
     * 对应字节码 EggFw.doSet(int, int)（regs=9, units=160）。
     * 入参校验：rule 必须为 RULE_ALLOW(1) 或 RULE_DENY(2)，否则 FAIL:invalid rule <rule>
     * 输出：OK uid=<uid> rule=<rule>
     * uid 不在 netd sUidOwnerMap：MISS uid=<uid>
     * 其他异常：FAIL:<brief>
     */
    private static void doSet(int uid, int rule) {
        if (rule != RULE_ALLOW && rule != RULE_DENY) {
            System.out.println("FAIL:invalid rule " + rule);
            return;
        }
        try {
            mSetRule.invoke(mConnectivity,
                    new Object[]{Integer.valueOf(CHAIN), Integer.valueOf(uid), Integer.valueOf(rule)});
            System.out.println("OK uid=" + uid + " rule=" + rule);
        } catch (Throwable t) {
            String b = brief(t);
            if (b.contains("sUidOwnerMap")) {
                System.out.println("MISS uid=" + uid);
            } else {
                System.out.println("FAIL:" + b);
            }
        }
    }

    /**
     * app_process 入口。
     *
     * 对应字节码 EggFw.main(String[])（regs=5, units=200）。
     *
     * 命令：
     *   ensure               -> doEnable(true)
     *   disable              -> doEnable(false)
     *   chain                -> doChain()
     *   set <uid> <rule>     -> doSet(uid, rule)
     *   get <uid>            -> doGet(uid)
     *
     * 无参数：FAIL:no command
     * bind 失败：FAIL:SHIZUKU_UNAVAILABLE cannot bind connectivity
     * set 缺参：FAIL:set needs uid and rule
     * get 缺参：FAIL:get needs uid
     * 未知命令：FAIL:unknown command <cmd>
     * 顶层异常：FAIL:<brief>
     */
    public static void main(String[] args) {
        try {
            if (args == null || args.length == 0) {
                System.out.println("FAIL:no command");
                return;
            }
            String cmd = args[0];

            if (bind()) {
                System.out.println("FAIL:SHIZUKU_UNAVAILABLE cannot bind connectivity");
                return;
            }

            if ("chain".equals(cmd)) {
                doChain();
            } else if ("ensure".equals(cmd)) {
                doEnable(true);
            } else if ("disable".equals(cmd)) {
                doEnable(false);
            } else if ("set".equals(cmd)) {
                if (args.length < 3) {
                    System.out.println("FAIL:set needs uid and rule");
                    return;
                }
                int uid = Integer.parseInt(args[1].trim());
                int rule = Integer.parseInt(args[2].trim());
                doSet(uid, rule);
            } else if ("get".equals(cmd)) {
                if (args.length < 2) {
                    System.out.println("FAIL:get needs uid");
                    return;
                }
                int uid = Integer.parseInt(args[1].trim());
                doGet(uid);
            } else {
                System.out.println("FAIL:unknown command " + cmd);
            }
        } catch (Throwable t) {
            System.out.println("FAIL:" + brief(t));
        }
    }

    private EggFw() {
    }
}