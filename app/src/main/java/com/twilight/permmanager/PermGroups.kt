package com.twilight.permmanager

/**
 * 权限大类（group）的权威定义。
 *
 * 为什么不直接用 ROM 的 PermissionGroupInfo：
 * 1) 部分 ROM（如荣耀）的 getAllPermissionGroups() 只返回已使用的组，传感器等大类会整个消失；
 * 2) dumpsys 中甚至 grep 不到 permission-group.* 字符串，分组信息不可靠；
 * 3) 车载类权限（CAR_FUEL / SPEED 等）被系统归入 LOCATION，导致位置类里混进“车速”。
 *
 * 因此这里用本地表做一次强制归位：先按精确权限名匹配，再按前缀规则，最后才回退到系统分组。
 */
object PermGroups {

    /** 大类顺序（也是界面展示顺序） */
    val ORDER = listOf(
        "位置信息", "相机", "麦克风", "通讯录", "日历", "通话记录", "电话",
        "短信", "存储", "图片与视频", "音频", "通知", "身体传感器", "身体活动",
        "健康数据", "消息", "附近的设备", "蓝牙", "网络", "账号", "系统", "车辆", "其他"
    )

    /** ROM 分组名白名单：只有系统标准语义的大类名才允许作为回退结果 */
    val KNOWN: Set<String> = setOf(
        "位置信息", "相机", "麦克风", "通讯录", "日历", "通话记录", "电话",
        "短信", "存储", "图片与视频", "音频", "通知", "身体传感器", "身体活动",
        "附近的设备", "蓝牙", "网络", "账号", "系统", "车辆", "健康数据", "消息", "其他"
    )
    /** 精确权限名 -> 大类 */
    private val EXACT: Map<String, String> = buildMap {
        // ---- 位置 ----
        listOf(
            "android.permission.ACCESS_FINE_LOCATION",
            "android.permission.ACCESS_COARSE_LOCATION",
            "android.permission.ACCESS_BACKGROUND_LOCATION",
            "android.permission.ACCESS_MEDIA_LOCATION",
            "android.permission.ACCESS_LOCATION_EXTRA_COMMANDS"
        ).forEach { put(it, "位置信息") }
        // ---- 相机 ----
        put("android.permission.CAMERA", "相机")
        // ---- 麦克风 ----
        listOf(
            "android.permission.RECORD_AUDIO",
            "android.permission.CAPTURE_AUDIO_OUTPUT",
            "android.permission.MODIFY_AUDIO_SETTINGS"
        ).forEach { put(it, "麦克风") }
        // ---- 通讯录 ----
        listOf(
            "android.permission.READ_CONTACTS",
            "android.permission.WRITE_CONTACTS",
            "android.permission.GET_ACCOUNTS"
        ).forEach { put(it, "通讯录") }
        // ---- 日历 ----
        listOf(
            "android.permission.READ_CALENDAR",
            "android.permission.WRITE_CALENDAR"
        ).forEach { put(it, "日历") }
        // ---- 通话记录 ----
        listOf(
            "android.permission.READ_CALL_LOG",
            "android.permission.WRITE_CALL_LOG",
            "android.permission.PROCESS_OUTGOING_CALLS"
        ).forEach { put(it, "通话记录") }
        // ---- 电话 ----
        listOf(
            "android.permission.READ_PHONE_STATE",
            "android.permission.READ_PHONE_NUMBERS",
            "android.permission.CALL_PHONE",
            "android.permission.ANSWER_PHONE_CALLS",
            "android.permission.ADD_VOICEMAIL",
            "android.permission.USE_SIP",
            "android.permission.ACCEPT_HANDOVER"
        ).forEach { put(it, "电话") }
        // ---- 短信 ----
        listOf(
            "android.permission.SEND_SMS",
            "android.permission.RECEIVE_SMS",
            "android.permission.READ_SMS",
            "android.permission.RECEIVE_MMS",
            "android.permission.RECEIVE_WAP_PUSH"
        ).forEach { put(it, "短信") }
        // ---- 存储 ----
        listOf(
            "android.permission.READ_EXTERNAL_STORAGE",
            "android.permission.WRITE_EXTERNAL_STORAGE",
            "android.permission.MANAGE_EXTERNAL_STORAGE",
            "android.permission.ACCESS_MEDIA_LOCATION_STORAGE"
        ).forEach { put(it, "存储") }
        // ---- 图片与视频 / 音频 ----
        listOf(
            "android.permission.READ_MEDIA_IMAGES",
            "android.permission.READ_MEDIA_VIDEO",
            "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
        ).forEach { put(it, "图片与视频") }
        listOf(
            "android.permission.READ_MEDIA_AUDIO",
            "android.permission.RECORD_AUDIO_HOTWORD"
        ).forEach { put(it, "音频") }
        // ---- 通知 ----
        put("android.permission.POST_NOTIFICATIONS", "通知")
        // ---- 身体传感器（即用户说的“设备方向”所在大类） ----
        listOf(
            "android.permission.BODY_SENSORS",
            "android.permission.BODY_SENSORS_BACKGROUND",
            "android.permission.READ_HEART_RATE",
            "android.permission.READ_BLOOD_PRESSURE",
            "android.permission.READ_BLOOD_GLUCOSE"
        ).forEach { put(it, "身体传感器") }
        // ---- 身体传感器：ROM 私有/生物识别类权限（实测挂在 SENSORS 组下） ----
        listOf(
            "hihonor.permission.MAGN_BRACKET_SENSORS",
            "com.hihonor.permission.USE_FACERECOGNITION",
            "android.permission.USE_FACERECOGNITION",
            "android.permission.USE_FINGERPRINT",
            "android.permission.USE_BIOMETRIC",
            "android.permission.MANAGE_SENSORS"
        ).forEach { put(it, "身体传感器") }
        // ---- 身体活动 ----
        listOf(
            "android.permission.ACTIVITY_RECOGNITION",
            "android.permission.HIGH_SAMPLING_RATE_SENSORS"
        ).forEach { put(it, "身体活动") }
        // ---- 附近的设备 ----
        listOf(
            "android.permission.BLUETOOTH_SCAN",
            "android.permission.BLUETOOTH_ADVERTISE",
            "android.permission.BLUETOOTH_CONNECT",
            "android.permission.NEARBY_WIFI_DEVICES",
            "android.permission.UWB_RANGING"
        ).forEach { put(it, "附近的设备") }
        // ---- 蓝牙（旧版） ----
        listOf(
            "android.permission.BLUETOOTH",
            "android.permission.BLUETOOTH_ADMIN",
            "android.permission.BLUETOOTH_PRIVILEGED"
        ).forEach { put(it, "蓝牙") }
        // ---- 账号 ----
        listOf(
            "android.permission.AUTHENTICATE_ACCOUNTS",
            "android.permission.MANAGE_ACCOUNTS",
            "android.permission.USE_CREDENTIALS"
        ).forEach { put(it, "账号") }
    }

    /** 前缀规则（按顺序匹配，先匹配到者生效） */
    private val PREFIX: List<Pair<String, String>> = listOf(
        // ---- 健康数据（Health Connect，Android 14+ 大量 android.permission.health.*） ----
        "android.permission.health." to "健康数据",
        "com.google.android.gms.permission.health" to "健康数据",
        "android.permission.READ_HEALTH" to "健康数据",
        // ---- 后台敏感类 ----
        "android.permission.RECORD_BACKGROUND_AUDIO" to "麦克风",
        "android.permission.BACKGROUND_CAMERA" to "相机",
        "android.permission.SYSTEM_CAMERA" to "相机",
        // ---- 通话记录（彩信/广播补充） ----
        "android.permission.READ_CELL_BROADCASTS" to "短信",
        "android.permission.READ_BASIC_PHONE_STATE" to "电话",
        "com.android.voicemail.permission.ADD_VOICEMAIL" to "电话",
        // ---- 安装应用列表（隐私敏感，单独归系统） ----
        "com.android.permission.GET_INSTALLED_APPS" to "系统",
        // ---- RCS 融合通信：交给 ROM 分组（hihonor.permission-group.RCS_PERMISSION -> 消息） ----
        // ---- 车载类必须放在最前面，否则会被 LOCATION 抢走 ----
        "android.car.permission." to "车辆",
        "com.google.android.gms.permission.CAR" to "车辆",
        "androidx.car." to "车辆",
        "android.permission.CAR" to "车辆",
        // 位置
        "android.permission.ACCESS_" to "位置信息",
        // 媒体
        "android.permission.READ_MEDIA_IMAGES" to "图片与视频",
        "android.permission.READ_MEDIA_VIDEO" to "图片与视频",
        "android.permission.READ_MEDIA_VISUAL" to "图片与视频",
        "android.permission.READ_MEDIA_AUDIO" to "音频",
        // 传感器 / 运动
        "android.permission.BODY_SENSORS" to "身体传感器",
        "android.permission.ACTIVITY_RECOGNITION" to "身体活动",
        // 存储
        "android.permission.READ_EXTERNAL" to "存储",
        "android.permission.WRITE_EXTERNAL" to "存储",
        // 短信 / 电话
        "android.permission.SEND_SMS" to "短信",
        "android.permission.READ_SMS" to "短信",
        "android.permission.RECEIVE_SMS" to "短信",
        "android.permission.READ_CALL_LOG" to "通话记录",
        "android.permission.WRITE_CALL_LOG" to "通话记录",
        "android.permission.CALL_" to "电话",
        "android.permission.READ_PHONE" to "电话",
        // 通讯录 / 日历
        "android.permission.READ_CONTACTS" to "通讯录",
        "android.permission.WRITE_CONTACTS" to "通讯录",
        "android.permission.READ_CALENDAR" to "日历",
        "android.permission.WRITE_CALENDAR" to "日历",
        // 相机 / 麦克风
        "android.permission.CAMERA" to "相机",
        "android.permission.RECORD_AUDIO" to "麦克风",
        "android.permission.CAPTURE_AUDIO" to "麦克风",
        // 蓝牙 / 附近设备
        "android.permission.BLUETOOTH_SCAN" to "附近的设备",
        "android.permission.BLUETOOTH_CONNECT" to "附近的设备",
        "android.permission.BLUETOOTH_ADVERTISE" to "附近的设备",
        "android.permission.NEARBY_" to "附近的设备",
        "android.permission.BLUETOOTH" to "蓝牙",
        // 网络
        "android.permission.INTERNET" to "网络",
        "android.permission.ACCESS_NETWORK" to "网络",
        "android.permission.ACCESS_WIFI" to "网络",
        "android.permission.CHANGE_NETWORK" to "网络",
        "android.permission.CHANGE_WIFI" to "网络",
        // 通知
        "android.permission.POST_NOTIFICATIONS" to "通知"
    )

    /**
     * 判定某个权限属于哪个大类。
     * @param permName 权限常量名
     * @param romGroup ROM 给出的分组中文名（可能为空或错误）
     */
    fun of(permName: String, romGroup: String? = null): String {
        EXACT[permName]?.let { return it }
        for ((prefix, group) in PREFIX) {
            if (permName.startsWith(prefix)) return group
        }
        // 回退到 ROM 分组，只接受白名单内的大类名。
        // 荣耀等 ROM 会返回「荣耀权限组权限」「权限组获取已安装应用」「活动」「权限组」
        // 这类内部脏分组名，直接透传会在界面上出现一堆莫名其妙的大类，必须过滤。
        val g = romGroup?.trim()
        if (g != null && g in KNOWN) return g
        return "其他"
    }
}
