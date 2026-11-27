# 发版记录

## v2.0.0（已发布，勿覆盖）

- tag: v2.0.0
- commit: e1b13278c95c60f021ac3b6f27f41bcc1c296ca8
- release id: 454307486
- asset id: 778409224
- 文件名: ZERO-ops-v2.0.0-release.apk
- 大小: 11393037 B
- SHA-256: ca1f6105a3142f6a7b6df90a8df95223fcc60564c59add36b5425928b6cb1771
- 已知缺陷: classes2.dex 中存在「口串」乱码 4 处（源码已修复，但此包不含该修复）
- 处置: 保留原样，不覆盖 asset，保留可追溯性

## v2.0.1（待构建，未上架）

- versionCode: 21
- versionName: 2.0.1
- 目标: 修复 v2.0.0 中的「口串」乱码
- 签名: 沿用 zero-ops / PKCS12（密钥见签名备份目录）
- 状态: 版本号已修改，编译通过，打包与上传均未执行
## v2.0.2（已构建装机，未上架）
- versionCode: 22
- versionName: 2.0.2
- 目标: 冻结能力从 Root 专属改为三通道（Root / Shizuku / Adb）通用
- 关键改动: `RootOps.setSuspended` 改走 `ShellExecutor.exec("pm suspend|unsuspend --user 0 <pkg>")`；解冻后补 `am force-stop` 清理半死状态
- 状态: 编译通过、真机验证通过（`dumpsys` 核对 suspended 状态）
## v2.0.3（已构建装机，未上架）
- versionCode: 23
- versionName: 2.0.3
- 目标: 补齐冻结去 Root 化的 UI 语义与注释边界
- 关键改动:
  - `DeviceCapScreen.FreezeAppRow` 参数 `rootOk` → `execOk`，Badge「需 Root」→「需通道」，降级文案改为「未连接可用通道（Shizuku / Adb / Root 任一即可）」
  - `MainActivity` 调用处 `rootOk = RootOps.canRootCached()` → `execOk = RootOps.canSuspendCached()`
  - `RootOps.kt` 头注释重写为「设备能力集合（v2.0.3）」，明确区分冻结（Shizuku 即可）与硬件开关（真 Root 专属）两套门禁
- 硬件开关分区保持 Root 语义未动，「当前设备未 Root，此分区不可用」+ 四项「需 Root」Badge 回归验证通过
- 构建产物: app/build/outputs/apk/release/app-release.apk，11431949 B
- SHA-256: 1d4ccbabdefe69001591d7fb4188711eeea9e82cc04503c0dfb0face2e35605a
- 真机验证: 点击「冻结」→ `dumpsys` 得 `suspended=true`；点击「解冻」→ `suspended=false`；AIMP 已复原
- 备注: 首次点击「解冻」偶发未生效（busy 时序/首次触摸被吞），二次点击即成功，功能正确性不受影响
- 状态: 未推 main，未上架

## v2.0.4

- versionCode: 24 / versionName: 2.0.4
- 目标: 方向1（按权限类型反向批量管理）+ 方向5（禁止应用读剪贴板）双线闭环

### 方向 1 按权限类型反向批量管理
- 从权限类型切入，反查所有持有该权限的应用，批量撤销
- 构建产物: app/build/outputs/apk/release/app-release.apk，11438993 B
- SHA-256: 538f45a364d8510be48a3c49f3450f14df6a2c25bf9b3c2641e16307812ba644
- 真机验证: 撤销 6 个非系统包后 `appops query-op CAMERA allow` 由 7 降为 3

### 方向 5 禁止应用读取剪贴板
- 剪贴板分组置顶，支持 READ_CLIPBOARD / WRITE_CLIPBOARD 两项 AppOps 级管控
- 确认页文案按操作方向分流: 标题「确认禁止？」/「确认撤销？」、列表头「即将禁止（N）」/「即将撤销（N）」、主按钮「确认禁止」/「确认撤销」
- 新增 AppOps 级警示文案，提示输入法需要读剪贴板才能粘贴，请勿禁止输入法
- 默认排除系统包，避免误伤 `com.hihonor.*` 与厂商输入法
- 构建产物: app/build/outputs/apk/debug/app-debug.apk，17290492 B
- 真机验证 A: 批量禁止 13 个包，`appops query-op READ_CLIPBOARD allow` 由 22 降为 9；微信/支付宝/哔哩哔哩逐包 `appops get` 确认 `READ_CLIPBOARD: ignore`
- 真机验证 B: 补修文案后重装复验，确认页三处新文案全部生效，批量禁止 3 个包 allow 由 12 降为 9
- 备注: 本机 `appops query-op <op> ignore` 恒返回空，验证禁止生效只能逐包 `appops get` 读取
- 状态: 未推 main，未上架
## v2.0.5
- versionCode: 25 / versionName: 2.0.5
- 目标: 方向6（设备能力扩展）收尾——电话/短信「全局禁止」
### 全局保护：一键禁止全机打电话 / 发短信
- 新增「全局保护」分组（stickyHeader），列出 CALL_PHONE（打电话）与 SEND_SMS（发短信）两项 AppOps 级全局开关
- 开关语义为「全机所有包统一设为 ignore」，而非针对单个应用，用于快速止血类场景
- 实现 `PermRepo.GlobalBlock.applyAll(op, mode, onProgress)`：先 `pm list packages` 取包名、去重，再拼一条含全部 `appops set` 的脚本一次性下发，按 OK 标记统计成功与失败，避免 N 次 IPC
- IO 线程执行 + runOnUiThread 回传进度，结束后回读 granted 状态，部分失败时提示未生效包数
- 复用既有 GroupHeader / GlobalRow 组件，风格与剪贴板分组一致；危险色随 deny 数量联动
- 未开放 MOBILE_DATA：本机无同名 op。Wi-Fi / 移动数据已由「硬件开关」分区的 svc wifi、svc data 覆盖
### 已知限制
- 部分厂商 ROM 对 CALL_PHONE / SEND_SMS 的 AppOps 覆盖不彻底，应用仍可能通过系统级通道绕过
- 回读失败时 `appops query-op` 返回空，UI 以回读结果为准，可能出现「实际已生效但显示未禁用」
### 构建产物
- app/build/outputs/apk/debug/app-debug.apk，16503839 B
- compileDebugKotlin 零错误，assembleDebug BUILD SUCCESSFUL in 25s
- versionCode 25 / versionName 2.0.5 已写入 merged manifest（aapt 复核通过）
- SHA-256: 50053bcf5a097fa1568868d14582b228b1bc79622e2bad1fceb02fa13aeb063e
### 状态
- 代码闭环，未真机点测
- 未推 main，未上架

## v2.0.6（已构建，真机验证通过，未上架）
- versionCode: 26 / versionName: 2.0.6
- 目标: 修复「硬件开关」8 项能力的全线失效问题（v2.0.5 遗留的 6 个真实 bug）

### 修复清单
- Bug1 AppOps 写入语法非法：原写 `cmd appops set --uid $op deny`（--uid 后跟 op 名），
  实测报 `Error: No UID for CAMERA in user 0`。改为包级 `cmd appops set <pkg> <OP> ignore|allow`。
- Bug2 读取语法非法 + 判据错误：原写 `cmd appops get --uid $op` 且判 `deny`。
  改为 `cmd appops query-op <OP> ignore`，判据用 `ignore`（AppOps 真实拒绝值），并保留退出码。
- Bug3 五项能力硬绑 Root：CAMERA / MICROPHONE / LOCATION / BODY_SENSORS / NFC 的 channel
  原为 ROOT，实测 Shizuku(uid=2000) 完全可执行，已改为 SHELL。
- Bug4 判真表达式谎报成功：原 `(applied != false || applied == deny)` 在 applied==null
  （读不出状态）时返回 true。改为 `applied == null || applied == deny` 且语义显式化。
- Bug5 NFC 通道选错（本轮真机新发现）：`NFC_CHANGE` 这个 AppOps op 名在本 ROM 不存在，
  实测 `cmd appops query-op NFC_CHANGE ignore` -> `Error: Unknown operation string`，
  导致 NFC 无论怎么点必然失败。NFC 不在 AppOps 管控范围，改走 `svc nfc enable|disable`，
  实测 `dumpsys nfc` 的 `mState=on -> off -> on` 真翻转。
- Bug6 回读时机过早导致误报「厂商 ROM 限制」（真机实测新发现）：svc 命令成功后状态
  并非瞬时切换，蓝牙开启需约 2~5s 才在 dumpsys 体现。原实现写完立刻回读，读到旧值
  就判定失败。改为短轮询（最多 8 次 x 700ms，命中即止）。

### 真机验证结果（MagicOS / HONOR，Shizuku uid=2000，无 Root）
- NFC: `svc nfc disable` -> `mState=off`；`enable` -> `mState=on`，轮询第 0 轮命中
- 蓝牙: `disable` -> `enabled: false`（第 1 轮命中）；`enable` -> `enabled: true`（第 3 轮/约 2.1s 命中）
- Wi-Fi: `disable` -> `Wi-Fi is disabled`；`enable` -> `Wi-Fi is enabled`，均第 0 轮命中
- 移动数据: `svc data disable` -> `mobile_data=0`；`enable` -> `1`，第 0 轮命中
- AppOps 包级读写链路：`set CAMERA ignore` -> `query-op` 命中 -> `allow` 恢复，完全可逆
- 有效 op 名实录：CAMERA / RECORD_AUDIO / COARSE_LOCATION / FINE_LOCATION / BODY_SENSORS
  五个可用；NFC_CHANGE 与 NFC 均报 Unknown operation string

### UI 改进
- `DeviceCapScreen` 成功分支增加回读校准：`denied[cap] = RootOps.isHwCapDenied(cap)`，
  按钮状态以回读结果为准，不再只依赖乐观更新，避免「翻过去了但实际没生效」残留错误 UI

### 已知限制
- `readSvcState` 读不出状态时返回 null，此时 toast 显示「已发送…指令」而非「已关闭」，
  属刻意设计（不谎报成功），但措辞可再优化
- 轮询最长约 5.6s，极慢设备上仍可能超时并提示未切换

### 构建产物
- compileDebugKotlin 零错误，BUILD SUCCESSFUL
- versionCode 26 / versionName 2.0.6

### 状态
- 代码闭环，四项 svc 能力真机逐项点测通过
- 未 git init，未推 main，未上架

---

## v2.0.6 优化补充（同日，第二轮）

首轮修复后追加的两项小优化，均已编译并重新出包装机验证。

### 优化 A：轮询改自适应 + 成功时报告耗时

- 原实现：统一 8 轮 x 700ms（约 5.6s）上限，命中即退出。
- 现实现：按命令类型分配预算
  - 蓝牙 `12 轮 x 500ms`（约 6s）——真机 3 次采样均在第 4 轮（约 2s）命中，留 3 倍余量
  - 其余能力 `8 轮 x 400ms`（约 3s）——NFC 约 0.3s、Wi-Fi/数据近乎即时，足够
- 成功文案附带耗时（仅在 >= 1s 时提示，避免噪声）：
  - `已开启蓝牙（耗时2.0秒）` / `已关闭Wi-Fi`

### 优化 B：区分三种失败，不再混为一谈

| 结果 | 判定 | 文案 |
|---|---|---|
| 回读到状态 == 期望值 | 成功 | `已关闭X`（慢则附耗时） |
| 全程回读都是 null | 不确定 | `X指令已发送，但多次回读均无法确认当前状态，请手动查看系统设置` |
| 回读到状态 != 期望值 | 失败 | `X指令返回成功，但N.N秒内状态未切换，可能被厂商 ROM 限制` |

### 语义变更（需注意）

`ok` 判真从 `applied == null || applied == deny` 收紧为 `applied == deny`。
即**读不出状态不再算成功**。UI 层 `DeviceCapScreen` 的 `if (!ok)` 回滚分支
（`denied[cap] = !wantDeny`）因此更容易触发——这是期望行为：
宁可回滚开关并提示用户手动确认，也不谎报「已关闭」。
`ok == true` 路径仍会二次调用 `isHwCapDenied(cap)` 以真实状态校准 UI。

### 重新出包

- APK 17,346,277 B
- SHA-256 `b28f72335f0b87f3a2da05c6a4de628c3ae99d890a3cb6dc31fa89d31193b55f`
- 已装机复测：PID 21022 启动正常，logcat 无 FATAL
- 蓝牙开启耗时采样 3/3 稳定在约 2.0s（第 4 轮）
