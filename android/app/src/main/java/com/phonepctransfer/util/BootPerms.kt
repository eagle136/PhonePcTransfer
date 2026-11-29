package com.phonepctransfer.util

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * 启动权限引导的**清单模型**：应用启动时先给用户一张「要哪些权限、各用来干什么」的说明单，
 * 确认后**按这里定义的顺序逐个**申请（运行时权限走系统弹框，特殊权限跳系统设置页）；权限与用途文案集中在这一处，弹窗与申请流程共用同一份数据。
 * 顺序：先运行时权限（系统弹框，能一次点头过），后特殊权限（要跳设置页，打断感强）；
 * 内部按「能不能连上设备 → 基础功能 → 通话」排，用户点取消的临界点越靠后，能用的功能越多。
 */
enum class PermKind {
    /** 运行时权限：`RequestPermission` 系统弹框，能直接授予 */
    RUNTIME,

    /** 特殊权限：无法弹框授予，只能跳系统设置页让用户手动开 */
    SPECIAL
}

/**
 * 一条待申请权限：id=稳定标识（日志 / 抑制旧引导逻辑用，不用来展示）；title=弹窗里的名称（也是 toast 提示里的名字）；
 * purpose=用途说明（弹窗正文，必须写清「用来干什么 / 不给会怎样」）；kind=申请方式；runtime=仅 [PermKind.RUNTIME]：Manifest 里的权限名。
 */
data class BootPerm(
    val id: String,
    val title: String,
    val purpose: String,
    val kind: PermKind,
    val runtime: String? = null
)

object BootPerms {

    /**
     * 引入「本地网络」运行时权限的最低 API = **37（Android 17）**。
     * Android 16（API 36）只是「选择启用」阶段（临时借用 NEARBY_WIFI_DEVICES，现已废弃），且 ACCESS_LOCAL_NETWORK 这条权限在系统里根本不存在：
     * 按 36 就列进启动队列时，checkSelfPermission 永远是 DENIED、requestPermissions 也永远拿不到，
     * 用户怎么点都授予不了 → 每次冷启动都白弹一次（这就是「低版本一直弹」的根因）。
     */
    private const val SDK_LOCAL_NETWORK_GATE = 37

    /**
     * 本地网络（`ACCESS_LOCAL_NETWORK`，**仅 Android 17/API 37+**）。
     * **排在队列最前**：不给它，局域网里的 TCP 会 connect 超时、UDP 双向静默消失，表现就是「一台设备都扫不到 / 连不上」，其它权限再怎么给都没用
     *（实测：同机 shell 用户能连通，App 自己的 uid 被系统丢包）。
     */
    const val ID_LAN = "lan"

    /** 通知（API 33+ 才是运行时权限） */
    const val ID_NOTIF = "notif"

    /**
     * 电池优化白名单（Doze 豁免，API 23+）。
     * 不加白名单：息屏几分钟后系统进 Doze → 后台网络整体掐断、定时器不跑 →
     * 电脑端表现为「连接失败」，剪贴板/消息要等亮屏才恢复。加了白名单：Doze 期间仍可用网络。
     */
    const val ID_BATTERY = "battery"

    /** 图片读取（API 33+ 用 READ_MEDIA_IMAGES；更低版本被存储权限覆盖） */
    const val ID_MEDIA_IMG = "media_img"

    /** 视频读取（API 33+ 独有） */
    const val ID_MEDIA_VIDEO = "media_video"

    /** 音频读取（API 33+ 独有） */
    const val ID_MEDIA_AUDIO = "media_audio"

    /** 低版本（≤32）的整体存储读取 */
    const val ID_STORAGE = "storage"

    /** 麦克风 */
    const val ID_MIC = "mic"

    /** 摄像头 */
    const val ID_CAMERA = "camera"

    /** 显示悬浮窗（锁屏来电弹界面的主路径） */
    const val ID_OVERLAY = "overlay"

    /** 全屏通知（API 34+ 会被系统默认收回） */
    const val ID_FSI = "fsi"

    /** 安装未知来源应用 */
    const val ID_INSTALL = "install"

    /**
     * 后台保活（无障碍服务）。
     * **不在 [list] 里**：它不是任何功能的前提，混在权限队列里强制引导，
     * 等于逼用户在冷启动路上开一个「读屏幕」观感极强的系统开关。现在由启动阶段**独立一问**（两按钮：需要 / 不需要），
     * 拒过就再也不问，随时可在设置页手动开启。这里的 id 同时作为「不需要」在 Prefs.permNeverAsk 里的键。
     */
    const val ID_A11Y = "a11y"

    /**
     * 授予之后**要重启进程一次**的项：本地网络 + 文件读取（API 33+ 的三条 READ_MEDIA_*，低版本是整体存储）。
     * 原因：**授权前建好的 socket 不会随权限变化** —— Android 17+ 未允许本地网络时，28765/28766 已经在「按 uid 丢弃局域网包」的规则下绑好了，
     * 授权后旧进程照样连不上（实测：授权后立刻连仍超时，重启进程才通）；留在原地继续用 = 用户点了允许却还是「功能异常」。
     * 其余项（通知 / 麦克风 / 相机 / 悬浮窗 / 全屏通知 / 装应用）授予后不需要重启，就地继续问答。
     */
    val rebuildOnGrant: Set<String> = setOf(
        ID_LAN, ID_MEDIA_IMG, ID_MEDIA_VIDEO, ID_MEDIA_AUDIO, ID_STORAGE
    )

    /**
     * 当前设备上**全部适用**的权限，按申请顺序排列；会按 SDK 版本与「系统是否真的定义了这条权限」双重裁剪：
     * API 33+ 用三条 READ_MEDIA_*、低版本用一条 READ_EXTERNAL_STORAGE；
     * USE_FULL_SCREEN_INTENT 只在 API 34+ 才存在（低版本列了反而误导）；
     * ACCESS_LOCAL_NETWORK 只在 **API 37+ 且系统确实有这条权限**时才列（低版本/没有该权限时列出来会一直显示「未授予」并反复弹）。
     * 队列里的每一项单独一问（三按钮：前往 / 取消 / 不需要），不再合并成一张说明单；无障碍保活见 [ID_A11Y]，它不在这一列里。
     */
    fun list(ctx: Context): List<BootPerm> {
        val out = mutableListOf<BootPerm>()

        // ---------- 运行时权限：连不上任何设备的那一道坎，放在最前 ----------
        // 只列「本机真的有这条运行时权限 + 系统版本在 Android 17 以上」时才自动问：
        // Android 16 及以下（含系统里根本没这条权限的 ROM）整项不出现，杜绝「每次冷启动白弹一次」；
        // 若个别 ROM 在 Android 16 上回移了这条权限并真的会拦局域网，由主界面常驻提示条 + 设置页手动申请兜底
        //（见 lanPermissionAvailable / lanPermissionMissing），同样不会自动弹。
        if (Build.VERSION.SDK_INT >= SDK_LOCAL_NETWORK_GATE && lanPermissionAvailable(ctx)) {
            out += BootPerm(
                ID_LAN, "本地网络",
                "与同一局域网里的电脑、另一台手机直连互传（Android 17+ 不允许则全部设备都扫不到、也连不上）",
                PermKind.RUNTIME, Manifest.permission.ACCESS_LOCAL_NETWORK
            )
        }

        // ---------- 运行时权限：文件传输的基础 ----------
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            out += BootPerm(
                ID_NOTIF, "通知",
                "显示文件传输进度、接收提醒与来电通知；不授权则退到后台看不到任何提示",
                PermKind.RUNTIME, Manifest.permission.POST_NOTIFICATIONS
            )
            out += BootPerm(
                ID_MEDIA_IMG, "图片",
                "在手机里挑选要发送的图片；只读取你自己选中的文件，不做相册扫描",
                PermKind.RUNTIME, Manifest.permission.READ_MEDIA_IMAGES
            )
            out += BootPerm(
                ID_MEDIA_VIDEO, "视频",
                "在手机里挑选要发送的视频文件",
                PermKind.RUNTIME, Manifest.permission.READ_MEDIA_VIDEO
            )
            out += BootPerm(
                ID_MEDIA_AUDIO, "音频",
                "在手机里挑选要发送的音频/音乐文件",
                PermKind.RUNTIME, Manifest.permission.READ_MEDIA_AUDIO
            )
        } else {
            out += BootPerm(
                ID_STORAGE, "存储",
                "在手机里挑选要发送的文件（图片 / 视频 / 音频）",
                PermKind.RUNTIME, Manifest.permission.READ_EXTERNAL_STORAGE
            )
        }

        // ---------- 特殊权限：息屏后链路不断（Doze 白名单）----------
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            out += BootPerm(
                ID_BATTERY, "电池优化白名单",
                "息屏后保持与电脑的连接：不加白名单时，锁屏几分钟系统就进 Doze、掐断后台网络，" +
                    "电脑端会显示「连接失败」，剪贴板与消息要等亮屏才恢复",
                PermKind.SPECIAL
            )
        }

        // ---------- 运行时权限：通话 ----------
        out += BootPerm(
            ID_MIC, "录音",
            "语音通话与视频通话的麦克风；不授权则无法发起或接听通话",
            PermKind.RUNTIME, Manifest.permission.RECORD_AUDIO
        )
        out += BootPerm(
            ID_CAMERA, "相机",
            "视频通话时采集你的画面；不授权则只能打语音电话",
            PermKind.RUNTIME, Manifest.permission.CAMERA
        )

        // ---------- 特殊权限：跳系统设置页手动开启 ----------
        out += BootPerm(
            ID_OVERLAY, "显示悬浮窗",
            "来电时把接听界面盖到锁屏之上，不用先解锁就能接（系统限制，必须在设置页手动开启）",
            PermKind.SPECIAL
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            out += BootPerm(
                ID_FSI, "全屏通知",
                "来电话时全屏弹出接听界面（Android 14+ 系统会默认收回，需手动允许）",
                PermKind.SPECIAL
            )
        }
        out += BootPerm(
            ID_INSTALL, "安装应用",
            "聊天里点收到的 APK 消息时直接调起安装器，不用再去文件管理器里找",
            PermKind.SPECIAL
        )
        return out
    }

    /**
     * 系统是否真的定义了这条权限（`getPermissionInfo` 找不到 = 当前 ROM/版本没有它）。
     * 只有定义过、且是「运行时（dangerous）权限」的，才可能被系统拦、也才有可能申请到。
     */
    private fun sysHas(ctx: Context, perm: String): Boolean =
        runCatching { ctx.packageManager.getPermissionInfo(perm, 0); true }.getOrDefault(false)

    /** 该权限在系统里是否是运行时（dangerous）权限：只有这种才弹框、才有「已授予/未授予」之分 */
    private fun isRuntimePerm(ctx: Context, perm: String): Boolean = runCatching {
        val info = ctx.packageManager.getPermissionInfo(perm, 0)
        (info.protectionLevel and android.content.pm.PermissionInfo.PROTECTION_MASK_BASE) ==
            android.content.pm.PermissionInfo.PROTECTION_DANGEROUS
    }.getOrDefault(false)

    /**
     * 本机是否**真的存在**「本地网络」运行时权限（需要按运行时权限对待）。
     *
     * 不再只看版本号：Android 17(API 37) 是官方引入版本，但部分 ROM 在 Android 16 上
     * 回移/预置了同名权限（有的还真的会拦局域网并弹系统框），只看 `SDK_INT >= 37`
     * 就会出现「系统在拦、App 却不认这条权限」或「系统根本没有、App 却一直问」两种错配。
     * 判据：系统定义过 + 保护级别是 dangerous（安装期的 normal/signature 权限不需要也不该申请）。
     */
    fun lanPermissionAvailable(ctx: Context): Boolean {
        val perm = Manifest.permission.ACCESS_LOCAL_NETWORK
        if (!sysHas(ctx, perm)) return false
        // Android 17+ 一律按「需要这条运行时权限」对待（即便未来 protectionLevel 语义调整也不会漏判）；
        // Android 16 及以下只有在 ROM 真把它做成运行时权限时才算数，避免对着一条安装期权限空弹。
        return Build.VERSION.SDK_INT >= SDK_LOCAL_NETWORK_GATE || isRuntimePerm(ctx, perm)
    }

    /**
     * 本地网络权限是否处于「系统会拦、但用户没给」的状态（供主界面常驻提示条用）。
     * 本机没有这条权限 / 已授予 → false（不显示任何提示）。
     */
    fun lanPermissionMissing(ctx: Context): Boolean {
        val perm = Manifest.permission.ACCESS_LOCAL_NETWORK
        return lanPermissionAvailable(ctx) &&
            ctx.checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED
    }

    /** 诊断用一行摘要（只在日志里出现，便于真机排查「到底是谁在弹」） */
    fun lanPermissionDebug(ctx: Context): String {
        val perm = Manifest.permission.ACCESS_LOCAL_NETWORK
        val exists = sysHas(ctx, perm)
        val level = runCatching {
            ctx.packageManager.getPermissionInfo(perm, 0).protectionLevel
        }.getOrDefault(-1)
        val granted = ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
        return "sdk=${Build.VERSION.SDK_INT} exists=$exists level=$level runtime=${isRuntimePerm(ctx, perm)} granted=$granted"
    }

    /** 该项当前是否**已授予 / 已开启**（已满足则流程直接跳过，不再打扰） */
    fun granted(ctx: Context, p: BootPerm): Boolean = when (p.id) {
        // 本机没有这条权限（多数 Android 16 及以下）= 没有任何局域网拦截，视作已满足；
        // 有则按真实授权状态判断（同一 NEARBY_DEVICES 组的蓝牙等权限被授予时，系统会自动连带授予它）
        ID_LAN -> !lanPermissionAvailable(ctx) ||
            ctx.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) ==
            PackageManager.PERMISSION_GRANTED

        ID_OVERLAY -> Settings.canDrawOverlays(ctx)

        // 低版本无此开关，视作已满足（list() 里本来也不会列它）
        ID_FSI -> Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
            ctx.getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() == true

        ID_INSTALL -> ctx.packageManager.canRequestPackageInstalls()

        // 已在白名单 = 已满足；低版本系统（<M）没有 Doze，也视作已满足
        ID_BATTERY -> Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
            (ctx.getSystemService(android.os.PowerManager::class.java)
                ?.isIgnoringBatteryOptimizations(ctx.packageName) == true)

        else -> p.runtime?.let {
            ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        } ?: true
    }

    /**
     * 特殊权限对应的系统设置页；返回 null 表示「运行时权限」或本机没有该设置页
     *（调用方应把它当作已满足、继续下一项，而不是卡住整个队列）。
     */
    fun settingsIntent(ctx: Context, p: BootPerm): Intent? {
        val pkg = Uri.parse("package:${ctx.packageName}")
        return when (p.id) {
            ID_OVERLAY -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkg)
            ID_FSI -> Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, pkg)
            ID_INSTALL -> Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, pkg)
            // 直接弹「是否允许不受电池优化限制」；部分 ROM 没有该页 → 退回电池优化总列表
            ID_BATTERY -> runCatching {
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg)
            }.getOrElse { Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS) }
            else -> null
        }
    }
}
