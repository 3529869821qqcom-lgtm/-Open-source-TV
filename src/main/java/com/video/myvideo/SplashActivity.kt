package com.video.myvideo

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * 启动页：显示启动图，随后进入主界面。
 * 主界面首帧画出来之前启动页不关闭（由 MainActivity 通知），
 * 主界面的窗口背景也是同一张图，切换过程完全无缝，不会闪白屏。
 */
class SplashActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        instance = this
        setContentView(R.layout.activity_splash)
        // 停留一小会儿让启动图铺开，然后启动主界面
        window.decorView.postDelayed({
            startActivity(Intent(this, MainActivity::class.java))
        }, 300)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        private var instance: SplashActivity? = null

        // 主界面首帧即将绘制时调用：这时再关掉启动页，中间不会露出空白窗口
        fun dismissIfShowing() {
            val a = instance ?: return
            instance = null
            a.runOnUiThread { a.finish() }
        }
    }
}
