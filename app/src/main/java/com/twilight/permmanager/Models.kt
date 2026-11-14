package com.twilight.permmanager

import androidx.compose.ui.graphics.ImageBitmap

/** 权限类型 */
data class PermType(
    val name: String,
    val label: String,
    val group: String,
    val desc: String,
    val isDangerous: Boolean,
    val isRuntime: Boolean
)

/** 应用信息 */
data class AppItem(
    val packageName: String,
    val label: String,
    val isSystem: Boolean,
    val icon: ImageBitmap? = null
)

/** 应用风险画像 */
data class AppRisk(
    val packageName: String,
    val label: String,
    val dangerousCount: Int,
    val dangerousPerms: List<String>,
    val level: RiskLevel
)

enum class RiskLevel(val label: String) {
    HIGH("高危"), MEDIUM("注意"), LOW("正常");
}

/** 体检项：长期不用却仍持有危险权限 */
data class HealthItem(
    val packageName: String,
    val label: String,
    val lastUsedDays: Long,      // 距上次使用天数，-1 表示无数据
    val dangerousPerms: List<String>,
    val icon: ImageBitmap? = null
)

/** 权限变更历史 */
data class HistoryItem(
    val packageName: String,
    val appLabel: String,
    val permission: String,
    val permLabel: String,
    val type: ChangeType,
    val timeMillis: Long
)

enum class ChangeType(val label: String) {
    GRANTED("新增"), REVOKED("撤销");
}

/** 权限对比结果 */
data class PermDiff(
    val added: List<String>,
    val removed: List<String>
)
/** AppOps 操作条目（应用维度全量） */
data class AppOpEntry(
    val op: String,               // 原始 op 名，如 CAMERA
    val label: String,            // 中文名，缺失时回落原名
    val mode: String,             // allow / ignore / deny / foreground / default
    val isUidMode: Boolean,       // 来自 "Uid mode:" 段落
    val timeAgo: String,          // 上次使用，已格式化为 "1天2小时前"
    val rejectAgo: String,        // 上次被拒
    val duration: String          // 持续时长
) {
    val isRestrictive: Boolean get() = mode == "ignore" || mode == "deny"
    val isPermissive: Boolean get() = mode == "allow" || mode == "foreground"
}

/** mode 设置结果 */
sealed class OpSetResult {
    object Ok : OpSetResult()
    /** 命令成功但读回不一致：该 op 在本机不可写 */
    data class Rejected(val actual: String) : OpSetResult()
    data class Failed(val reason: String) : OpSetResult()
}
