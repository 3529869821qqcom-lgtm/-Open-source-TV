package com.video.myvideo

import android.content.Context
import android.util.Log
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * App 内的央视直播代理：只在 127.0.0.1 上监听，播放器不需要联网内核。
 *
 * 拉官方 m3u8（先解析主列表选码率）→ 下载 TS → [CctvDecryptor] 原位解密
 * → 以标准 HLS 提供给 MediaPlayer。保留最近 5 段。
 *
 * 各频道的 CDN 主机不同（kcdnvip / myqcloud / bdydns / volcfcdn），见 [SOURCES]。
 */
class LocalHlsServer(
    private val channelId: String = "cctv1",
    /** td=超清 720p, ud=高清 576p, hd=标清 480p, md=流畅 360p；空串=自动取最高 */
    private val quality: String = "td",
    private val requestedPort: Int = 0,
    /** 直接指定的媒体播放列表地址（如央视频动态签名地址）；为空时用 SOURCES 拼 */
    explicitUrl: String? = null,
    /** 央视频 H.264 源：用 wasm 字节码 VM（libysp.so）解密，而不是旧版 TEA */
    private val useYspDecryptor: Boolean = false,
    /** 普通 HLS 直链（齐鲁网/芒果 TV）：分片本身就是明码，不做解密 */
    private val plainHls: Boolean = false,
    /** 上游拉流的自定义 Referer；为空时按央视频/央视的默认规则 */
    private val referer: String? = null,
    private val appContext: Context? = null,
    /** 上游地址过期（签名失效）时重新取流的回调；返回新地址或 null */
    private val urlRefresher: (() -> String?)? = null,
    /** 共享预热实例：播放页退出时不销毁，留给下次进入直接复用 */
    val keepWarm: Boolean = false
) {

    /** 上游媒体列表地址；签名地址会随过期更新，因此用 var */
    @Volatile
    private var sourceUrl: String? = explicitUrl

    data class Seg(val seq: Long, val dur: Double, val data: ByteArray)

    private val segs = HashMap<String, Seg>()
    private val order = ArrayList<String>()
    private val inflight = HashSet<String>()

    @Volatile
    private var targetDur = 4.0

    @Volatile
    private var running = false

    /** 实际监听的端口：传 0 时由系统挑一个空闲端口，避免和残留进程抢 8888 */
    @Volatile
    private var actualPort = 0

    /** 解析主列表后选中的码率列表地址；失败时置空，下次重新解析 */
    @Volatile
    private var mediaUrl: String? = null

    /** 连续失败次数，超过阈值就把码率地址作废重选 */
    private var failCount = 0

    /** 启动时刻与首个分片就绪时刻，用于统计“从点击到可播”的耗时 */
    private var startAt = 0L

    /** 上游最近一次 MEDIA-SEQUENCE，用于识别序号回退 */
    @Volatile
    private var lastSeq = -1L

    @Volatile
    private var firstSegAt = 0L

    /** 播放列表/分片被播放器请求的次数 */
    private var playlistHits = 0
    private var segHits = 0

    /** 最近一次被播放器请求的时刻，用于预热实例空闲回收 */
    @Volatile
    private var lastClientAt = 0L

    /** 预热实例空闲后暂停解密（实例仍保留，有人连进来立刻唤醒） */
    @Volatile
    private var paused = false

    /** 刷新轮次，日志里用来区分每一轮拉流 */
    private var refreshNo = 0

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var scheduler: ScheduledExecutorService? = null
    private var ioPool = Executors.newFixedThreadPool(4)

    val isRunning: Boolean get() = running

    val playlistUrl: String get() = "http://127.0.0.1:$actualPort/$channelId/live.m3u8"

    /** 是否已经有可播的分片 */
    val isReady: Boolean
        get() = synchronized(segs) { segs.isNotEmpty() }

    /** 已解密可分片数（播放页用它等攒够几片再起播） */
    val readyCount: Int
        get() = synchronized(segs) { segs.size }

    fun start() {
        if (running) return
        running = true
        paused = false
        startAt = System.currentTimeMillis()
        firstSegAt = 0L
        playlistHits = 0
        segHits = 0
        if (ioPool.isShutdown) ioPool = Executors.newFixedThreadPool(4)

        try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), requestedPort), 8)
            actualPort = ss.localPort
            serverSocket = ss
        } catch (t: Throwable) {
            running = false
            Log.e(TAG, "本地端口绑定失败: ${t.message}")
            return
        }

        acceptThread = Thread({ acceptLoop() }, "cctv-hls-accept").apply {
            isDaemon = true
            start()
        }

        scheduler = Executors.newSingleThreadScheduledExecutor().also {
            it.scheduleWithFixedDelay({ refresh() }, 0, 1, TimeUnit.SECONDS)
        }
        Log.i(TAG, "$channelId 本地代理已启动 $playlistUrl 上游=${masterUrl()}")
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Throwable) {}
        serverSocket = null
        scheduler?.shutdownNow()
        scheduler = null
        ioPool.shutdownNow()
        synchronized(segs) { segs.clear(); order.clear(); inflight.clear() }
        Log.i(TAG, "$channelId 本地代理已停止")
    }

    // ---------------- 上游拉流 ----------------

    private fun refresh() {
        if (!running) return
        // 预热实例长时间没人连就暂停拉流解密（保留实例），避免在频道列表页一直空转占 CPU；
        // 下次有播放器连进来时自动唤醒，省掉初始化与取流地址解析
        if (keepWarm) {
            val ref = if (lastClientAt > 0) lastClientAt else startAt
            if (!paused && System.currentTimeMillis() - ref > IDLE_PAUSE_MS) {
                paused = true
                Log.i(TAG, "$channelId 预热实例空闲 ${IDLE_PAUSE_MS / 1000}s，暂停解密（保留实例）")
            }
            if (paused) return
        }
        try {
            val tickAt = System.currentTimeMillis()
            val round = ++refreshNo
            val url = resolveMedia()
            val tPlaylist = System.currentTimeMillis()
            val text = String(fetch(url), Charsets.UTF_8)
            val playlistCost = System.currentTimeMillis() - tPlaylist
            if (text.contains("#EXT-X-STREAM-INF")) {
                // 又拿到主列表：说明码率地址选错了，下一轮重选
                mediaUrl = null
                return
            }
            val seq = mediaSequence(text)
            val dur = targetDuration(text)
            if (dur > 0) targetDur = dur
            // 上游序号回退（CDN 切换/直播重启）时清空窗口，避免旧序号占位导致新分片被跳过
            if (lastSeq > 0 && seq + 2 < lastSeq) {
                synchronized(segs) { segs.clear(); order.clear() }
                Log.w(TAG, "$channelId 序号回退 $lastSeq -> $seq，清空分片窗口")
            }
            if (seq > lastSeq) lastSeq = seq

            val items = parseSegments(text, url)
            if (items.isEmpty()) return
            failCount = 0
            if (round <= 3) {
                Log.i(
                    TAG,
                    "$channelId 第${round}轮 媒体列表 ${playlistCost}ms 分片数=${items.size} " +
                            "目标时长=${targetDur}s 首段序号=$seq 刷新总耗时=${System.currentTimeMillis() - tickAt}ms"
                )
            }
            // 首次启动：普通频道把上游现有分片全部解出来（只有 3 片左右，解密几百毫秒），
            // 播放器一次就能拿到足够缓冲；预热实例（CCTV-16）保持原来的「只解最新 2 片」。
            val initialCount = if (keepWarm) 2 else items.size
            val from = if (firstSegAt == 0L) (items.size - initialCount).coerceAtLeast(0) else 0
            for (i in from until items.size) {
                val s = items[i]
                val name = (seq + i).toString()
                val need = synchronized(segs) {
                    if (segs.containsKey(name) || inflight.contains(name)) {
                        false
                    } else {
                        inflight.add(name)
                        true
                    }
                }
                if (!need) continue
                ioPool.execute {
                    try {
                        val tDownload = System.currentTimeMillis()
                        val raw = fetch(s.uri)
                        val downloadCost = System.currentTimeMillis() - tDownload
                        val tDecrypt = System.currentTimeMillis()
                        val r = if (plainHls) {
                            CctvDecryptor.Result(raw, "plain", 0)
                        } else if (useYspDecryptor && appContext != null) {
                            val yr = YspDecryptor.decryptSegment(appContext, raw)
                            Log.i(TAG, "$channelId 解密 $name slices=${yr.slices} ok=${yr.ok}")
                            CctvDecryptor.Result(
                                yr.data,
                                if (yr.ok) "yangshipin" else "yangshipin-fail",
                                yr.slices
                            )
                        } else {
                            CctvDecryptor.decryptSegment(raw)
                        }
                        val decryptCost = System.currentTimeMillis() - tDecrypt
                        synchronized(segs) {
                            segs[name] = Seg(seq + i, s.dur, r.data)
                            if (!order.contains(name)) order.add(name)
                            order.sortBy { it.toLongOrNull() ?: 0L }
                            val minSeq = seq - 12
                            val it2 = order.iterator()
                            while (it2.hasNext()) {
                                val k = it2.next()
                                if ((k.toLongOrNull() ?: 0L) < minSeq) {
                                    it2.remove()
                                    segs.remove(k)
                                }
                            }
                        }
                        val cost = System.currentTimeMillis() - startAt
                        if (firstSegAt == 0L) {
                            firstSegAt = System.currentTimeMillis()
                            Log.i(
                                TAG,
                                "$channelId 首片就绪 $name ${raw.size}B ${r.mode} slices=${r.slices} " +
                                        "下载=${downloadCost}ms 解密=${decryptCost}ms 启动后=${cost}ms"
                            )
                        } else {
                            Log.i(
                                TAG,
                                "$channelId 分片 $name ${raw.size}B ${r.mode} slices=${r.slices} " +
                                        "下载=${downloadCost}ms 解密=${decryptCost}ms 启动后${cost}ms"
                            )
                        }
                    } catch (e: Throwable) {
                        Log.w(TAG, "$channelId 分片 $name 下载失败 ${e.javaClass.simpleName}: ${e.message} url=${s.uri}")
                    } finally {
                        synchronized(segs) { inflight.remove(name) }
                    }
                }
            }
        } catch (e: Throwable) {
            failCount++
            Log.w(TAG, "$channelId 刷新播放列表失败($failCount/5): ${e.javaClass.simpleName}: ${e.message}")
            if (failCount >= 5) {
                mediaUrl = null
                failCount = 0
                // 央视频的地址带签名，长时间播放后可能过期：重新取一次，避免一直 403 导致断流
                val fresh = try { urlRefresher?.invoke() } catch (_: Throwable) { null }
                if (!fresh.isNullOrEmpty()) {
                    sourceUrl = fresh
                    Log.i(TAG, "$channelId 上游地址过期，已重新取流")
                }
            }
        }
    }

    /** 解析主列表，按 quality 选一档；整个失败时退回主地址直接当媒体列表用 */
    private fun resolveMedia(): String {
        mediaUrl?.let { return it }
        val master = masterUrl()
        try {
            val t0 = System.currentTimeMillis()
            val text = String(fetch(master), Charsets.UTF_8)
            val cost = System.currentTimeMillis() - t0
            if (!text.contains("#EXT-X-STREAM-INF")) {
                mediaUrl = master
                Log.i(TAG, "$channelId 主列表直出 耗时=${cost}ms 大小=${text.length}B")
                return master
            }
            val variants = parseVariants(text, master)
            val picked = if (quality.isEmpty()) {
                variants.maxByOrNull { it.bw }
            } else {
                variants.firstOrNull { it.url.contains("BR=$quality") || it.url.contains("_$quality.m3u8") }
                    ?: variants.maxByOrNull { it.bw }
            }
            if (picked != null) {
                mediaUrl = picked.url
                Log.i(TAG, "$channelId 选用码率 ${picked.res} @${picked.bw / 1000}k 主列表耗时=${cost}ms 候选=${variants.size}档")
                return picked.url
            }
        } catch (e: Throwable) {
            Log.w(TAG, "$channelId 主列表解析失败 ${master}: ${e.javaClass.simpleName}: ${e.message}")
        }
        mediaUrl = master
        return master
    }

    private class Variant(val bw: Int, val res: String, val url: String)

    private fun parseVariants(text: String, base: String): List<Variant> {
        val out = ArrayList<Variant>()
        val lines = text.split('\n')
        var i = 0
        while (i < lines.size) {
            val l = lines[i].trim()
            if (!l.startsWith("#EXT-X-STREAM-INF")) { i++; continue }
            val bw = Regex("BANDWIDTH=(\\d+)").find(l)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val res = Regex("RESOLUTION=(\\d+x\\d+)").find(l)?.groupValues?.get(1) ?: "?"
            var j = i + 1
            while (j < lines.size && (lines[j].trim().isEmpty() || lines[j].trim().startsWith("#"))) j++
            if (j < lines.size) {
                out.add(Variant(bw, res, resolve(base, lines[j].trim())))
                i = j
            }
            i++
        }
        return out
    }

    private fun mediaSequence(text: String): Long {
        for (line in text.lineSequence()) {
            val l = line.trim()
            if (l.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                return l.substringAfter(':').trim().toLongOrNull() ?: 0L
            }
        }
        return 0L
    }

    private fun targetDuration(text: String): Double {
        for (line in text.lineSequence()) {
            val l = line.trim()
            if (l.startsWith("#EXT-X-TARGETDURATION:")) {
                return l.substringAfter(':').trim().toDoubleOrNull() ?: 4.0
            }
        }
        return 4.0
    }

    private class Item(val uri: String, val dur: Double)

    private fun parseSegments(text: String, base: String): List<Item> {
        val out = ArrayList<Item>()
        val lines = text.split('\n')
        var i = 0
        while (i < lines.size) {
            val l = lines[i].trim()
            if (l.startsWith("#EXTINF:")) {
                val dur = l.substring(8).substringBefore(',').trim().toDoubleOrNull() ?: targetDur
                // #EXTINF 和分片地址之间可能还夹着 #EXT-X-PROGRAM-DATE-TIME 之类的标签
                var j = i + 1
                while (j < lines.size && (lines[j].trim().isEmpty() || lines[j].trim().startsWith("#"))) j++
                if (j < lines.size) {
                    val uri = lines[j].trim()
                    if (uri.isNotEmpty()) {
                        out.add(Item(resolve(base, uri), dur))
                        i = j
                    }
                }
            }
            i++
        }
        return out
    }

    /** 把 m3u8 里的相对地址解析成绝对地址 */
    private fun resolve(base: String, rel: String): String {
        if (rel.startsWith("http://") || rel.startsWith("https://")) return rel
        val noQuery = base.substringBefore('?')
        val u = URL(base)
        if (rel.startsWith("/")) return "${u.protocol}://${u.authority}$rel"
        return noQuery.substringBeforeLast('/') + "/" + rel
    }

    private fun masterUrl(): String {
        sourceUrl?.let { return it }
        val s = SOURCES[channelId] ?: SOURCES["cctv1"]!!
        return "https://${s.host}${s.path}/index.m3u8?b=200-2100"
    }

    private fun fetch(url: String): ByteArray {
        var current = url
        var redirects = 0
        val startFetchAt = System.currentTimeMillis()
        var redirectAt = startFetchAt
        while (true) {
            val conn = URL(current).openConnection() as HttpURLConnection
            conn.connectTimeout = 15000
            conn.readTimeout = 15000
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("User-Agent", UA)
            if (referer != null) {
                conn.setRequestProperty("Referer", referer)
            } else if (sourceUrl != null) {
                conn.setRequestProperty("Referer", "https://www.yangshipin.cn/")
                conn.setRequestProperty("Origin", "https://www.yangshipin.cn")
            } else {
                conn.setRequestProperty("Referer", "https://tv.cctv.com/")
            }
            // 【改动1】只在 Android 4.x 上放宽证书校验 + 强制 TLS 1.2。
            // 4.3 根证书库太旧，部分 CDN 证书链校验不过（Trust anchor not found）。
            // Android 5.0+ 系统证书库是新的，且原生支持 TLS 1.2/1.3，
            // 这里再套自定义工厂反而会和 TLS 1.3 冲突 → SSLHandshakeException。
            if (conn is HttpsURLConnection && android.os.Build.VERSION.SDK_INT < 21) {
                conn.sslSocketFactory = TRUST_ALL_FACTORY
                conn.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
            }

            val code = conn.responseCode
            val connectCost = System.currentTimeMillis() - (if (redirects == 0) startFetchAt else redirectAt)
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrEmpty() || ++redirects > 3) throw IOException("redirect")
                current = URL(URL(current), loc).toString()
                redirectAt = System.currentTimeMillis()
                continue
            }
            if (code != 200) {
                conn.disconnect()
                Log.w(TAG, "$channelId 上游 HTTP $code url=$current")
                throw IOException("HTTP $code")
            }
            val tRead = System.currentTimeMillis()
            val bytes = conn.inputStream.use { readAll(it) }
            val readCost = System.currentTimeMillis() - tRead
            conn.disconnect()
            Log.i(
                TAG,
                "$channelId 上游下载 连接=${connectCost}ms 读取=${readCost}ms 大小=${bytes.size}B " +
                        current.substringAfter("://").take(60)
            )
            return bytes
        }
    }

    // ---------------- HTTP 服务 ----------------

    private fun acceptLoop() {
        while (running) {
            try {
                val s = serverSocket?.accept() ?: break
                ioPool.execute { handle(s) }
            } catch (e: Throwable) {
                if (running) Log.w(TAG, "accept 结束: ${e.message}")
            }
        }
    }

    private fun handle(socket: Socket) {
        if (paused) {
            paused = false
            // 暂停期间的分片已经过期，清掉后按最新直播位置重新拉起
            synchronized(segs) { segs.clear(); order.clear() }
            Log.i(TAG, "$channelId 预热实例被唤醒，清空过期分片")
        }
        lastClientAt = System.currentTimeMillis()
        try {
            socket.soTimeout = 15000
            val input = BufferedInputStream(socket.getInputStream())
            val head = readHeader(input) ?: return
            val first = head.lineSequence().firstOrNull().orEmpty()
            val parts = first.split(' ')
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1].substringBefore('?')
            val range = headerValue(head, "Range")
            val t0 = System.currentTimeMillis()

            when {
                path == "/live.m3u8" || path == "/$channelId/live.m3u8" || path.endsWith("/index.m3u8") -> {
                    val body = buildPlaylist()
                    val cost = System.currentTimeMillis() - t0
                    val hits = ++playlistHits
                    if (body == null) {
                        Log.w(TAG, "$channelId 播放列表请求#$hits 尚无分片 耗时=${cost}ms")
                        writeResponse(socket.getOutputStream(), method, 503, "text/plain", "warming up".toByteArray(), null)
                    } else {
                        val count = body.split("/seg/").size - 1
                        if (hits <= 2) {
                            // 前两次下发把内容也打出来，排查播放器明明拿到播放列表却不加载下一片的问题
                            Log.i(TAG, "$channelId 播放列表内容#$hits: " + body.replace("\n", "|").take(600))
                        }
                        Log.i(TAG, "$channelId 播放列表下发#$hits 分片=$count 耗时=${cost}ms")
                        writeResponse(
                            socket.getOutputStream(), method, 200,
                            "application/vnd.apple.mpegurl", body.toByteArray(Charsets.UTF_8), null
                        )
                    }
                }
                path.startsWith("/seg/") -> {
                    val name = path.removePrefix("/seg/").removeSuffix(".ts")
                    val seg = synchronized(segs) { segs[name] }
                    val cost = System.currentTimeMillis() - t0
                    val hits = ++segHits
                    if (seg == null) {
                        Log.w(TAG, "$channelId 分片缺失 $name 请求#$hits 耗时=${cost}ms")
                        writeResponse(socket.getOutputStream(), method, 404, "text/plain", "no".toByteArray(), null)
                    } else {
                        Log.i(TAG, "$channelId 分片下发 $name ${seg.data.size}B 请求#$hits 耗时=${cost}ms")
                        writeResponse(socket.getOutputStream(), method, 200, "video/mp2t", seg.data, range)
                        Log.i(TAG, "$channelId 分片写完 $name ${seg.data.size}B 请求#$hits")
                    }
                }
                path == "/status" -> {
                    val body = statusJson()
                    writeResponse(socket.getOutputStream(), method, 200, "application/json", body.toByteArray(), null)
                }
                else -> writeResponse(socket.getOutputStream(), method, 404, "text/plain", "404".toByteArray(), null)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "请求处理失败: ${e.message}")
        } finally {
            try { socket.close() } catch (_: Throwable) {}
        }
    }

    private fun buildPlaylist(): String? {
        val live = synchronized(segs) {
            order.filter { segs.containsKey(it) }
        }
        if (live.isEmpty()) return null
        // 播放滞后：预热实例（CCTV-16）仍保留 2 片余量；
        // 普通频道直接下发全部已解密分片——实测 MediaPlayer 要攒到约 4 片才 prepare 完成，
        // 藏着最新片只会让它多等好几个分片周期（CCTV-1 起播等 12 秒的主因）
        var delay = if (keepWarm && useYspDecryptor) PLAY_DELAY else 0
        // 起播阶段已解密分片很少时，如果还按 PLAY_DELAY 隐藏最新片，
        // 播放列表就只剩 1 片，播放器吃完这一片必然停顿（表现为「刚进台会卡几下」）。
        // 因此尽量保证至少下发 3 片，窗口攒满后仍保持原来的 2 片滞后。
        if (delay > live.size - 3) delay = (live.size - 3).coerceAtLeast(0)
        val end = live.size - delay
        val start = (end - WINDOW).coerceAtLeast(0)
        val tail = live.subList(start, end)
        val firstSeq = tail[0].toLongOrNull() ?: 0L
        // TARGETDURATION 必须不小于实际分片时长，否则严格的播放器（ExoPlayer）会报警告甚至拒播
        val maxDur = tail.mapNotNull { synchronized(segs) { segs[it]?.dur } }
            .maxOrNull() ?: targetDur
        val sb = StringBuilder()
        sb.append("#EXTM3U\n")
        sb.append("#EXT-X-VERSION:3\n")
        sb.append("#EXT-X-TARGETDURATION:")
            .append(kotlin.math.ceil(maxDur - 0.001).toInt().coerceAtLeast(1)).append('\n')
        sb.append("#EXT-X-MEDIA-SEQUENCE:").append(firstSeq).append('\n')
        for (n in tail) {
            val seg = synchronized(segs) { segs[n] } ?: continue
            sb.append("#EXTINF:").append(String.format(java.util.Locale.US, "%.3f", seg.dur)).append(",\n")
            sb.append("/seg/").append(n).append(".ts\n")
        }
        return sb.toString()
    }

    private fun statusJson(): String {
        val ready = synchronized(segs) { order.filter { segs.containsKey(it) } }
        return "{\"channel\":\"$channelId\",\"ready\":[${ready.joinToString(",") { "\"$it\"" }}],\"target\":$targetDur}"
    }

    private fun writeResponse(
        out: OutputStream,
        method: String,
        code: Int,
        contentType: String,
        body: ByteArray,
        range: String?
    ) {
        var start = 0
        var end = body.size - 1
        var status = code
        if (code == 200 && range != null && range.startsWith("bytes=")) {
            val spec = range.removePrefix("bytes=").split('-')
            start = spec.getOrNull(0)?.toIntOrNull() ?: 0
            val e = spec.getOrNull(1)?.toIntOrNull()
            if (e != null && e in start until body.size) end = e
            if (start in 0 until body.size) status = 206
        }
        val len = if (status == 206) end - start + 1 else body.size
        val head = StringBuilder()
        head.append("HTTP/1.1 ").append(status).append(' ')
            .append(if (status == 206) "Partial Content" else if (status == 200) "OK" else "Error").append("\r\n")
        head.append("Content-Type: ").append(contentType).append("\r\n")
        head.append("Content-Length: ").append(len).append("\r\n")
        head.append("Cache-Control: no-cache\r\n")
        head.append("Accept-Ranges: bytes\r\n")
        if (status == 206) head.append("Content-Range: bytes $start-$end/${body.size}\r\n")
        head.append("Connection: close\r\n\r\n")
        out.write(head.toString().toByteArray(Charsets.US_ASCII))
        if (method != "HEAD") {
            if (status == 206) out.write(body, start, len) else out.write(body)
        }
        out.flush()
    }

    private fun readHeader(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var last4 = 0
        while (true) {
            val b = input.read()
            if (b < 0) return null
            buf.write(b)
            last4 = (last4 shl 8) or b
            if (last4 == 0x0d0a0d0a) break
            if (buf.size() > 16384) return null
        }
        return buf.toString("US-ASCII")
    }

    private fun headerValue(head: String, name: String): String? {
        for (line in head.lineSequence()) {
            val idx = line.indexOf(':')
            if (idx > 0 && line.substring(0, idx).trim().equals(name, ignoreCase = true)) {
                return line.substring(idx + 1).trim()
            }
        }
        return null
    }

    private fun readAll(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream(1 shl 20)
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** Android 4.3 默认不开 TLS 1.2，这里强制打开，否则部分 CDN 握手失败 */
    private class Tls12Factory(private val delegate: SSLSocketFactory) : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
            patch(delegate.createSocket(s, host, port, autoClose))

        override fun createSocket(host: String, port: Int): Socket = patch(delegate.createSocket(host, port))
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            patch(delegate.createSocket(host, port, localHost, localPort))

        override fun createSocket(host: InetAddress, port: Int): Socket = patch(delegate.createSocket(host, port))
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            patch(delegate.createSocket(address, port, localAddress, localPort))

        private fun patch(s: Socket): Socket {
            // 【改动2】只在 Android 4.x 强制改写协议和 cipher。
            // 5.0+ 系统默认就支持 TLS 1.2/1.3，手动 lock 协议 + 塞入 TLS 1.3 cipher
            // 会导致协议与 cipher 集合不匹配 → ssl_process_alert / Handshake failed。
            if (s is SSLSocket && android.os.Build.VERSION.SDK_INT < 21) {
                try {
                    // 从 supportedProtocols 里挑：4.3 的 enabledProtocols 默认不含 TLSv1.2，
                    // 从 enabled 过滤会让 1.2 永远打不开（握手失败）
                    val want = s.supportedProtocols.filter { it == "TLSv1.2" }
                    if (want.isNotEmpty()) s.enabledProtocols = want.toTypedArray()
                    val ciphers = s.supportedCipherSuites?.filter {
                        it.startsWith("TLS_") && !it.contains("_NULL_") &&
                                !it.contains("_anon_") && !it.contains("_EXPORT_") && !it.contains("_RC4_")
                    }
                    if (!ciphers.isNullOrEmpty()) s.enabledCipherSuites = ciphers.toTypedArray()
                } catch (_: Throwable) {
                }
            }
            // Android 5.0+ 原样返回，交给系统默认 TLS 配置
            return s
        }
    }

    companion object {
        private const val TAG = "CCTV_LIVE"

        /**
         * 播放列表最多下发的分片数。
         * 以前是 7（约 28 秒），播放器如果起播位置偏旧，播放列表一滑动就会把
         * 正在播的分片挤出去，表现为播放中突然跳几秒；现在放宽到 12 片（约 48 秒），
         * 远超播放器约 12 秒的起播滞后，正常播放不会再被窗口挤掉。
         */
        private const val WINDOW = 12

        /** 播放列表相对已解密前沿的滞后分片数：给解密预留提前量，保证下一片已在准备中 */
        private const val PLAY_DELAY = 2

        /** 预热实例空闲多久后暂停解密（保留实例，下次连上来即唤醒） */
        private const val IDLE_PAUSE_MS = 5 * 60_000L

        private class Source(val host: String, val path: String)

        /** 各频道实际的 CDN 主机和目录（2026-11 抓取） */
        private val SOURCES: Map<String, Source> = mapOf(
            "cctv1" to Source("ldncctvwbcdtxy.liveplay.myqcloud.com", "/ldncctvwbcd/cdrmldcctv1_1"),
            "cctv2" to Source("ldocctvwbcdbd.a.bdydns.com", "/ldocctvwbcd/cdrmldcctv2_1"),
            "cctv3" to Source("ldocctvwbcdbd.a.bdydns.com", "/ldocctvwbcd/cdrmldcctv3_1"),
            "cctv4" to Source("ldocctvwbcdbd.a.bdydns.com", "/ldocctvwbcd/cdrmldcctv4_1"),
            "cctveurope" to Source("ldocctvwbcdbd.a.bdydns.com", "/ldocctvwbcd/cdrmldcctveurope_1"),
            "cctvamerica" to Source("ldocctvwbcdbd.a.bdydns.com", "/ldocctvwbcd/cdrmldcctvamerica_1"),
            "cctv5" to Source("ldcctvwbcdtxy.liveplay.myqcloud.com", "/ldcctvwbcd/cdrmldcctv5_1"),
            "cctv5plus" to Source("ldcctvwbcdbyte.volcfcdn.com", "/ldcctvwbcd/cdrmldcctv5plus_1"),
            "cctv6" to Source("ldocctvwbcdbd.a.bdydns.com", "/ldocctvwbcd/cdrmldcctv6_1"),
            "cctv7" to Source("ldcctvwbcdbyte.volcfcdn.com", "/ldcctvwbcd/cdrmldcctv7_1"),
            "cctv8" to Source("ldocctvwbcdbd.a.bdydns.com", "/ldocctvwbcd/cdrmldcctv8_1"),
            "cctvjilu" to Source("ldocctvwbcdbd.a.bdydns.com", "/ldocctvwbcd/cdrmldcctv9_1"),
            "cctv10" to Source("ldocctvwbcdbd.a.bdydns.com", "/ldocctvwbcd/cdrmldcctv10_1"),
            "cctv11" to Source("ldocctvwbcdbd.a.bdydns.com", "/ldocctvwbcd/cdrmldcctv11_1"),
            "cctv12" to Source("ldocctvwbcdbd.a.bdydns.com", "/ldocctvwbcd/cdrmldcctv12_1"),
            "cctv13" to Source("ldncctvwbcdks.v.kcdnvip.com", "/ldncctvwbcd/cdrmldcctv13_1"),
            "cctvchild" to Source("ldocctvwbcdbd.a.bdydns.com", "/ldocctvwbcd/cdrmldcctv14_1"),
            "cctv15" to Source("ldocctvwbcdbd.a.bdydns.com", "/ldocctvwbcd/cdrmldcctv15_1"),
            "cctv17" to Source("ldocctvwbcdbd.a.bdydns.com", "/ldocctvwbcd/cdrmldcctv17_1")
        )

        fun supports(channelId: String): Boolean = SOURCES.containsKey(channelId)

        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                    "Chrome/157.0.0.0 Safari/537.36"

        private val TLS12_FACTORY: SSLSocketFactory by lazy {
            try {
                Tls12Factory(javax.net.ssl.SSLContext.getInstance("TLS").apply {
                    init(null, null, null)
                }.socketFactory)
            } catch (t: Throwable) {
                Log.w(TAG, "TLS 包装失败: ${t.message}")
                javax.net.ssl.SSLContext.getInstance("TLS").apply { init(null, null, null) }.socketFactory
            }
        }

        /** 不校验证书的 TLS 工厂：只用于拉央视 CDN 的公开视频流（仅 Android 4.x） */
        private val TRUST_ALL_FACTORY: SSLSocketFactory by lazy {
            Tls12Factory(javax.net.ssl.SSLContext.getInstance("TLS").apply {
                init(null, arrayOf<javax.net.ssl.TrustManager>(object : javax.net.ssl.X509TrustManager {
                    override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
                    override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
                    override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = arrayOf()
                }), null)
            }.socketFactory)
        }
    }
}
