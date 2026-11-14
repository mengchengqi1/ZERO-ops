# ZERO-ops

> **最低支持 Android 8.0（API 26）**，上限为 Android 14（targetSdk 34）。低于 8.0 的系统会直接拒绝安装。全架构通用（纯 dex，无 native 库，32/64 位均可装）。

**直接下载 APK：** 前往 [Releases](https://github.com/mengchengqi1/ZERO-ops/releases) 下载 ZERO-ops-v1.5.apk 安装即可。

| 项目 | 值 |
| --- | --- |
| 体积 | 3.52 MB（release，已混淆＋资源裁剪） |
| 签名 | v2 + v3，RSA 4096 |
| 证书 SHA-256 | a5c7beaefd035f838d5372409fd77b191431349c72a482725edde3818edd67cd |
| 版本 | versionName 1.5 / versionCode 6 |

**把安卓 AppOps 里 3000+ 条权限项，全部翻译成人话。**

安卓的权限不止「相机」和「位置」两项。系统底层有一个叫 **AppOps** 的机制，它记录每一次敏感调用：读剪贴板、后台定位、读传感器、发通知、静默安装。但普通用户看不到它——系统设置只暴露约 20 项，名字还全是 `OPSTR_READ_CLIPBOARD` 这种常量。于是出现了一个荒诞局面：你被要求授权，却不知道授权了什么。

ZERO-ops 就是在解决这件事。

---

## 它做了什么

### 1. 把 op 翻译成中文

内置 129 条 AppOps 汉化条目，不是机翻，是按 Android 实际语义逐条对齐。你看到的是「读取剪贴板」「后台启动」「修改系统设置」，不是一串英文常量。

### 2. 按语义分成 23 大类

3309 个权限项被归入 23 个可理解的分类。实测归类准确率：健康数据 72 项、消息 6 项、车辆 6 项、身体传感器 8 项。分类依据来自系统服务前缀与权限组定义，不靠关键词猜测。

### 3. 真的能改，而且改完会回读验证

这只是展示层面。更关键的是写入链路：AppOps 直连写入 + 写后读回校验——只有读回来的值等于你设的值，才判定为生效。读写不一致时不会假装成功，这是这类工具最常出问题的地方。

### 4. 双通道提权，不依赖 root

- **Shizuku 通道**：装了 Shizuku 就直接复用它的授权
- **shell 通道**：通过 ADB 授予后以 shell uid 执行

两条通道都只是执行层，能做什么完全取决于你授予了什么。App 无法自提升权限。

### 5. 零 dumpsys 依赖

同类工具常用 `dumpsys package` 取数据，一条命令动辄 10MB，低配机上卡成幻灯片。ZERO-ops 走 `pm list permissions -g -f`（598KB）与 `pm path` 路线，冷启动 **1676ms**，加载全过程 `dumpsys package` 调用次数为 **0**。

---

## 功能一览

| 模块 | 说明 |
|---|---|
| 总览 | 权限风险概览、通道状态、快捷入口 |
| 权限视图 | 23 大类 3309 项 op 全量展示与切换 |
| 应用 | 按应用查看已授权项与危险权限聚合 |
| 重要权限 | 单独筛出高敏感 op，便于快速处置 |
| 权限体检 | 一次性扫出异常授权，生成报告 |
| 权限变更历史 | 谁在什么时候被改了什么，有据可查 |
| 联网管理 | 通过 `RUN_IN_BACKGROUND` 冻结后台，等效抑制后台联网 |
| 极客脚本 | 内嵌 `egg_fw.dex`，支持超时 kill 与 `restoreAt` 自愈 |
| 通道 | Shizuku / shell 双通道状态与授权引导 |
| 设置 | 主题模式、动态取色、字体大小、缓存管理 |

---

## 关于数据

**没有服务器，没有账号，没有上传通道。**

所有数据存在本地。备份使用 AES-GCM 加密，密钥由 Android Keystore 托管，文件格式为 `MAGIC(6B) + IV(12B) + 密文`，覆盖账户、设置、权限记录、自动化规则、定时任务、极客脚本、联网规则共 7 个模块。备份文件换台设备也能还原。

---

## 界面

Material 3 / Material You。支持动态取色（从壁纸取色）、深浅双主题、10 个语义色槽、自选主题色。视觉这边不将就——**好看的软件，才有人愿意用。**

---

## 性能

性能不是感觉，是量出来的：

- 冷启动 **1676ms**
- 滚动态主线程 CPU **0.18%**
- 帧时间 p50 **7ms**，GPU **2ms**

也做过一次失败的优化，写在这里：给列表加 `graphicsLayer` 本想让滚动更顺，结果 Draw→Completed 从 5.08ms 涨到 6~12ms，当天回退。后来定位到 janky 17.35% 的根因是 120Hz 输入分发延迟，不是应用计算——所以不改了，这是对的。

---

## 运行要求

- Android 8.0（API 26）及以上
- 需要 ADB 或 Shizuku 授予高权限，**无 root 也能用**
- 未授权时可正常浏览，只是不能写入

---

## 构建

需要 JDK 17 与 Android SDK 34。仓库未附带 Gradle Wrapper，用本机已有的 Gradle 8.7 构建：

```bash
export ANDROID_HOME=/path/to/android-sdk
echo "sdk.dir=$ANDROID_HOME" > local.properties
gradle assembleDebug
```

如果你想用 wrapper，先执行一次 `gradle wrapper --gradle-version 8.7` 生成即可。

版本：`versionName 1.5` / `versionCode 6`
技术栈：Kotlin 1.9.24 · Jetpack Compose · Material 3 · AGP 8.5.2 · minSdk 26 / targetSdk 34

---

## 下载渠道

| 渠道 | 状态 |
|---|---|
| GitHub | 已发布 |
| B 站个人主页（南常岭） | 已发布 |
| 蓝奏云 | 已发布 |
| Google Play | 筹备中 |

**除此之外的任何来源都不是正版。** 发现换皮包、山寨包，App 内直接提供举报电话与邮箱，不用你再去别处找。

---

## 关于作者

南常岭 · B 站主页 <https://space.bilibili.com/3537109757462941>

这个项目的每一次改动都来自具体反馈，而不是功能清单。**你说哪里不好，我就改哪里。**

---

## 许可证

[GPL-3.0](LICENSE)
