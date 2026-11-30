package com.video.myvideo

import android.content.Context
import android.util.Log

/**
 * App 启动时就预热 CCTV-16 的本地代理：先解析取流地址，然后持续解密分片。
 *
 * 用户点进频道时直接复用这个实例，播放器一上来就能拿到已经解好的分片；
 * 退出播放页后实例保留（[LocalHlsServer.keepWarm]），空闲 90 秒后自动回收。
 */
object YspPrewarm {

    private const val TAG = "YSP_PREWARM"
    private val lock = Any()

    @Volatile
    private var server: LocalHlsServer? = null

    /** 当前的预热实例；没启动或已停止时返回 null */
    fun get(): LocalHlsServer? = synchronized(lock) {
        server?.takeIf { it.isRunning }
    }

    /** App 启动时后台拉起预热 */
    fun start(ctx: Context) {
        synchronized(lock) {
            if (server?.isRunning == true) return
        }
        Thread({
            val url = YangshipinApi.resolveLiveUrl(YangshipinApi.CCTV16_PID)
            if (url.isNullOrEmpty()) {
                Log.w(TAG, "预热失败：取流地址为空")
                return@Thread
            }
            synchronized(lock) {
                if (server?.isRunning == true) return@Thread
                val s = build(ctx, url)
                server = s
                s.start()
                Log.i(TAG, "预热实例已启动 ${s.playlistUrl}")
            }
        }, "ysp-prewarm").start()
    }

    /** 播放页取用预热实例；没有就按传入的上游地址新建一个 */
    fun obtain(ctx: Context, url: String): LocalHlsServer = synchronized(lock) {
        server?.takeIf { it.isRunning }?.let { return it }
        val s = build(ctx, url)
        server = s
        s.start()
        s
    }

    /** 开始播放其他频道时立刻停掉预热，避免后台解密和别的频道抢 CPU */
    fun shutdown() {
        synchronized(lock) {
            val s = server ?: return
            server = null
            if (s.isRunning) {
                s.stop()
                Log.i(TAG, "已停止预热（切换到其他频道）")
            }
        }
    }

    private fun build(ctx: Context, url: String?) = LocalHlsServer(
        channelId = "cctv16",
        explicitUrl = url,
        useYspDecryptor = true,
        appContext = ctx.applicationContext,
        urlRefresher = { YangshipinApi.resolveLiveUrl(YangshipinApi.CCTV16_PID, force = true) },
        keepWarm = true
    )
}
