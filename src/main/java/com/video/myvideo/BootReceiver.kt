package com.video.myvideo

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 开机自启：收到 BOOT_COMPLETED 后拉起启动页。
 * 简洁模式下会直接进 CCTV-1；原生模式进入首页。
 * 注意部分电视盒子厂商会限制自启，需要在系统设置里给本 App 打开「自启动」权限。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != "android.intent.action.QUICKBOOT_POWERON" &&
            action != "com.htc.intent.action.QUICKBOOT_POWERON"
        ) {
            return
        }
        Log.i(TAG, "开机自启 action=$action")
        try {
            context.startActivity(
                Intent(context, SplashActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (t: Throwable) {
            Log.w(TAG, "开机自启失败 ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    companion object {
        private const val TAG = "CCTV_BOOT"
    }
}
