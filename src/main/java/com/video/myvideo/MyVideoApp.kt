package com.video.myvideo

import android.app.Application
import android.content.Context
import androidx.multidex.MultiDex
import org.xwalk.core.XWalkPreferences

// TV 版 minSdk 18：方法数超过 64K，需要在启动时先安装从 dex
class MyVideoApp : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        MultiDex.install(this)
    }

    override fun onCreate() {
        super.onCreate()
        // 必须在创建任何 XWalkView 之前设置：
        // ANIMATABLE_XWALK_VIEW 让内核用 TextureView 渲染，播放层上面的控件/弹层才不会被盖住
        XWalkPreferences.setValue(XWalkPreferences.ANIMATABLE_XWALK_VIEW, true)
        // 允许 chrome://inspect 远程调试页面（排查电视页面问题时很有用）
        XWalkPreferences.setValue(XWalkPreferences.REMOTE_DEBUGGING, true)
        // App 启动时就完成播放链路初始化：
        // 1) 加载央视频解密 so + 三个内存 blob（约 4MB）并跑自检
        // 2) 预热 CCTV-16 的取流地址，点进频道时直接命中缓存
        // 这样进入播放页时不用再等初始化和签名请求。
        Thread({
            val t0 = System.currentTimeMillis()
            try {
                val ok = YangshipinNative.ensureInit(this)
                android.util.Log.i("YSP_NATIVE", "启动预热 解密库就绪=$ok 耗时=${System.currentTimeMillis() - t0}ms")
            } catch (t: Throwable) {
                android.util.Log.w("YSP_NATIVE", "启动预热失败: ${t.message}")
            }
            try {
                // 提前拉起 CCTV-16 的本地代理：解析地址并开始解密分片
                // （预热总开关关闭时不再后台拉流解密）
                if (ChannelPrewarm.ENABLED) YspPrewarm.start(this)
            } catch (_: Throwable) {
            }
        }, "ysp-warm").start()
    }
}
