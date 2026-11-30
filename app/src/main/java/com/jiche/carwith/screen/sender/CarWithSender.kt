// SPDX-License-Identifier: AGPL-3.0-or-later
package com.jiche.carwith.screen.sender

import android.content.ComponentName
import android.content.Context
import android.content.Intent

/**
 * 小米 CarWith（com.miui.carlink）发送端。CarWith 的「CarLife 组件」在
 * 「CarLife → 无线连接」页面会暴露标准 CarLife 车机端协议（7240/8240/9240/
 * 9241/9340），接收端与其他发送端一致。小米/Redmi 机型（HyperOS）自带
 * CarWith，无需另装百度 CarLife+。
 */
object CarWithSender : Sender {
    override val id = "carwith"
    override val displayName = "小米 CarWith"
    override val wirelessHint = "请在小米 CarWith 中进入「CarLife → 无线连接」"

    private const val PKG = "com.miui.carlink"

    /**
     * 先打开 CarWith 自己导出的连接/屏幕设置页；无线连接 Activity 本身是 private，
     * 外部应用直接启动会被 MIUI 拒绝（SecurityException）。
     */
    private val exportedEntries = listOf(
        "com.carwith.launcher.settings.phone.UCarConnectInfoActivity",
        "com.carwith.launcher.settings.phone.UCarScreenSettingsActivity",
    )

    /** 旧版本或部分固件里可能可用的无线连接页；失败后再走通用入口。 */
    private val wirelessEntries = listOf(
        "com.carwith.launcher.settings.phone.carlife.CarLifeWirelessConnectActivity",
        "com.carwith.launcher.settings.phone.carlife.CarLifeWlanConnectActivity",
        "com.carwith.launcher.settings.phone.carlife.CarLifeConnectActivity",
    )

    override fun isInstalled(context: Context): Boolean =
        isSenderPackageInstalled(context, PKG)

    override fun launch(context: Context, log: (String) -> Unit): Boolean {
        if (!isSenderPackageInstalled(context, PKG)) {
            log("[SENDER] 小米 CarWith（$PKG）未安装")
            return false
        }
        val version = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(PKG, 0).versionName
        }.getOrNull() ?: "?"
        log("[SENDER] installed CarWith package: $PKG version=$version")
        for (activity in exportedEntries) {
            try {
                context.startActivity(
                    Intent().apply {
                        component = ComponentName(PKG, activity)
                        addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED,
                        )
                    },
                )
                log("[SENDER] launched CarWith connection page: $activity")
                return true
            } catch (error: Exception) {
                log(
                    "[SENDER] CarWith connection page rejected: $activity " +
                        error.javaClass.simpleName,
                )
            }
        }
        for (activity in wirelessEntries) {
            try {
                context.startActivity(
                    Intent().apply {
                        component = ComponentName(PKG, activity)
                        addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED,
                        )
                    },
                )
                log("[SENDER] launched CarWith wireless page: $activity")
                return true
            } catch (error: Exception) {
                log(
                    "[SENDER] CarWith wireless page rejected: $activity " +
                        error.javaClass.simpleName,
                )
            }
        }
        val ok = launchSenderApp(context, PKG, "小米 CarWith", log)
        if (ok) {
            log("[SENDER] 小米 CarWith 已拉起，请在其界面进入「CarLife → 无线连接」")
        } else {
            log("[SENDER] 小米 CarWith（$PKG）无法拉起")
        }
        return ok
    }
}
