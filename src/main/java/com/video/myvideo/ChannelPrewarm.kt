package com.video.myvideo

import android.util.Log

/**
 * 首页停留时的本地代理预热（目前只预热 CCTV-1）。
 *
 * 和 CCTV-16 的 [YspPrewarm] 是两套互不影响的实例：
 * 这里复用普通 [LocalHlsServer] 的 keepWarm 能力，先在后台把上游分片拉到并解密好，
 * 点进 CCTV-1 时直接拿出来用，省掉取流 + 等分片的 2 秒多，
 * 播放器一上来拿到的播放列表也是满窗的，prepare 会快很多。
 *
 * 只预热一个频道，单路约 1.8Mbps；切到别的频道或播放时调用 [shutdown] 停掉。
 */
object ChannelPrewarm {

    /**
     * 预热总开关：先整体关闭。
     * 后台预热会在盒子空闲时一直拉流/解密，占用 CPU、带宽和内存，
     * 排查卡顿、重连、解码器被占住等问题时先关掉，按需再打开。
     */
    const val ENABLED = false

    private const val TAG = "CH_PREWARM"
    private val lock = Any()

    @Volatile
    private var server: LocalHlsServer? = null

    @Volatile
    private var slug: String? = null

    /** 后台启动某个频道的预热；已在预热同一个频道时直接返回 */
    fun start(channelId: String) {
        if (!ENABLED) return
        synchronized(lock) {
            if (server?.isRunning == true && slug == channelId) return
            server?.let { if (it.isRunning) it.stop() }
            val s = LocalHlsServer(channelId = channelId, keepWarm = true)
            server = s
            slug = channelId
            s.start()
            Log.i(TAG, "$channelId 预热已启动 ${s.playlistUrl}")
        }
    }

    /** 播放页取用预热实例；频道不匹配或没启动时返回 null */
    fun take(channelId: String): LocalHlsServer? = if (!ENABLED) null else synchronized(lock) {
        server?.takeIf { it.isRunning && slug == channelId }
    }

    /** 停止预热（切到其他频道 / 开始播放其他内容时） */
    fun shutdown() {
        synchronized(lock) {
            val s = server ?: return
            server = null
            slug = null
            if (s.isRunning) {
                s.stop()
                Log.i(TAG, "预热已停止")
            }
        }
    }
}
