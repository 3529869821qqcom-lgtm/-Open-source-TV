package com.video.myvideo

import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * 央视频直播「纯原生」取流：token → auth → get_live_info → playurl(m3u8)。
 *
 * 这套签名参数来自播放器 web 端的实际流程：
 *  - openapi token：md5('token_rnd;appid;v1;guid;ts;')
 *  - auth：md5(排序后的表单 + AC)
 *  - get_live_info：cKey（AES-128-CBC）、yspsdksign（多层 md5）、signature（md5 + TC）
 *
 * 拿到 playurl 后交给 [LocalHlsServer]（useYspDecryptor = true）逐片解密。
 */
object YangshipinApi {

    private const val TAG = "YSP_API"

    private const val AC = "n@7QKk%YeSjfw%22"
    private const val TC = "0f\$IVHi9Qno?G"
    private const val YSP_APPID = "519748109"
    private const val KEY_HEX = "48e5918a74ae21c972b90cce8af6c8be"
    private const val IV_HEX = "9a7e7d23610266b1d9fbf98581384d92"
    private const val SALT_DEV = "mg3c3b04ba"
    private const val TICKET_KEY_HEX = "4c4063546a665a4844446b3351565a70"
    private const val TICKET_IV_HEX = "6a62626d6a337a67544e327973407032"

    private const val UA =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/71.0.3578.99 Safari/537.36"

    /** 电视盒子默认 1080P（fhd）：想退回 720P 改成 shd；更低的档位依次是 hd、sd */
    const val DEFAULT_DEFN = "fhd"

    /** CCTV-16 央视频频道的 cnlid */
    private const val DEFAULT_CNLID = "2027249102"

    /** CCTV-16 的央视频 pid，用于 App 启动时预热取流地址 */
    const val CCTV16_PID = "600098637"

    /**
     * 央视频各频道的 cnlid（get_live_info 必须带对应频道的 cnlid，否则接口返回 400）。
     * CCTV-16 沿用 [DEFAULT_CNLID]；这里放各大卫视的映射，取值来自央视频频道页配置。
     */
    private val SATELLITE_CNLIDS = mapOf(
        "600002493" to "2024171503", // 河北卫视
        "600002309" to "2024052703", // 北京卫视
        "600002521" to "2024171103", // 江苏卫视
        "600002483" to "2024054503", // 东方卫视
        "600002520" to "2024054703", // 浙江卫视
        "600002475" to "2024054803", // 湖南卫视
        "600002508" to "2024171203", // 湖北卫视
        "600002485" to "2024060903", // 广东卫视
        "600002509" to "2024060703", // 广西卫视
        "600002498" to "2029797003", // 黑龙江卫视
        "600002506" to "2024055603", // 海南卫视
        "600002531" to "2024061103", // 重庆卫视
        "600002481" to "2024061303", // 深圳卫视
        "600002516" to "2024061403", // 四川卫视
        "600002525" to "2029797303", // 河南卫视
        "600002484" to "2024061503", // 东南卫视
        "600002490" to "2024061603", // 贵州卫视
        "600002503" to "2024061703", // 江西卫视
        "600002505" to "2024171303", // 辽宁卫视
        "600002532" to "2024171403", // 安徽卫视
        "600002513" to "2029787903", // 山东卫视
        "600152137" to "2019927003", // 天津卫视
        "600171827" to "2022823801", // 中国教育电视台1频道
        "600152138" to "2050898603"  // 新疆卫视
    )

    /** 取频道对应的 cnlid：CCTV-16 用默认值，各大卫视查表，其它回落到默认 */
    fun cnlidFor(pid: String): String {
        if (pid == CCTV16_PID) return DEFAULT_CNLID
        return SATELLITE_CNLIDS[pid] ?: DEFAULT_CNLID
    }

    private class CachedUrl(val url: String, val at: Long)

    private val urlCache = HashMap<String, CachedUrl>()

    /** 动态签名地址缓存时长：期内再次进入直接复用，省掉 token/auth/get_live_info 三次请求 */
    private const val URL_CACHE_MS = 60_000L

    /**
     * 解析直播 m3u8 地址。失败返回 null。
     * @param pid 央视频频道 pid，如 CCTV-16 的 600098637
     * @param force 忽略缓存强制重新取流（地址过期时用）
     * @param defn 清晰度档位：fhd=1080P、shd=720P、hd、sd；换档会拿到不同码率的列表
     */
    fun resolveLiveUrl(
        pid: String,
        cnlid: String = DEFAULT_CNLID,
        force: Boolean = false,
        defn: String = DEFAULT_DEFN
    ): String? {
        val key = "$pid|$cnlid|$defn"
        if (!force) {
            synchronized(urlCache) {
                urlCache[key]?.let {
                    if (System.currentTimeMillis() - it.at < URL_CACHE_MS) return it.url
                }
            }
        }
        // 4.3 的 HttpURLConnection 偶发 401 报 "No authentication challenges found"，
        // 换一组 guid/签名重试即可成功，这里自动重试，避免让用户再点一次
        var url: String? = null
        for (attempt in 1..3) {
            url = resolveLiveUrlInner(pid, cnlid, defn)
            if (!url.isNullOrEmpty()) break
            Log.w(TAG, "取流失败，第${attempt}次重试")
            if (attempt < 3) {
                try {
                    Thread.sleep(300L * attempt)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
        if (!url.isNullOrEmpty()) {
            synchronized(urlCache) { urlCache[key] = CachedUrl(url, System.currentTimeMillis()) }
        }
        return url
    }

    private fun resolveLiveUrlInner(pid: String, cnlid: String, defn: String): String? {
        return try {
            val referer = "https://www.yangshipin.cn/tv/home?pid=$pid"
            val guid = java.lang.Long.toString(System.currentTimeMillis(), 36) + "_" +
                java.lang.Long.toString((Math.random() * 1e12).toLong(), 36)
            val now = System.currentTimeMillis() / 1000

            // 1) openapi token
            val rnd = md5("token_rnd;$YSP_APPID;v1;$guid;$now;")
            val tokenUrl = "https://h5access.yangshipin.cn/web/open/token?yspappid=$YSP_APPID" +
                "&guid=${encode(guid)}&vappid=59306155" +
                "&vsecret=b42702bf7309a179d102f3d51b1add2fda0bc7ada64cb801" +
                "&raw=1&version=v1&ts=$now&rnd=$rnd"
            val tokenBody = http("GET", tokenUrl, mapOf(
                "User-Agent" to UA,
                "Referer" to "https://www.yangshipin.cn/"
            ), null)
            val openToken = runCatching {
                val j = JSONObject(tokenBody)
                j.optJSONObject("data")?.optString("token").orEmpty().ifEmpty { j.optString("token") }
            }.getOrDefault("")
            Log.i(TAG, "token=${openToken.take(12)}… status=${tokenBody.take(60)}")

            // 2) auth
            val auth = linkedMapOf<String, Any>(
                "pid" to pid,
                "guid" to guid,
                "appid" to "ysp_pc",
                "rand_str" to rand(10)
            )
            auth["signature"] = md5(joinDefault(auth) + AC)
            val authForm = auth.entries.joinToString("&") { "${it.key}=${it.value}" }
            val cookie = "guid=$guid; vplatform=109; versionCode=999999; deviceModel=142; platformVersion=Chrome"
            val authBody = http("POST", "https://player-api.yangshipin.cn/v1/player/auth", mapOf(
                "User-Agent" to UA,
                "Origin" to "https://www.yangshipin.cn",
                "Referer" to referer,
                "Content-Type" to "application/x-www-form-urlencoded;charset=UTF-8",
                "yspappid" to YSP_APPID,
                "Accept" to "application/json, text/plain, */*",
                "Cookie" to cookie
            ), authForm)
            var playerToken = ""
            var playerTs = ""
            runCatching {
                val j = JSONObject(authBody)
                val d = j.optJSONObject("data")
                playerToken = d?.optString("token").orEmpty()
                playerTs = d?.optString("ts").orEmpty()
            }
            Log.i(TAG, "auth status=${authBody.take(80)}")

            // 3) get_live_info
            val ck = ckey(cnlid, now, "V1.0.0", guid, "5910204", referer, UA)
            val d = linkedMapOf<String, Any>(
                "cnlid" to cnlid,
                "livepid" to pid,
                "stream" to "2",
                "guid" to guid,
                "cKey" to ck,
                "adjust" to 1,
                "sphttps" to "1",
                "platform" to "5910204",
                "cmd" to "2",
                "encryptVer" to "8.1",
                "dtype" to "1",
                "devid" to "devid",
                "otype" to "ojson",
                "appVer" to "V1.0.0",
                "app_version" to "V1.0.0",
                "channel" to "ysp_tx",
                "defn" to defn
            )
            val sdkInput = md5(joinLocale(d))
            val seqId = 1
            val requestId = "999999" + rand(10) + System.currentTimeMillis()
            val input = "$sdkInput-$guid-$seqId-$requestId"
            val sig = md5("$guid;www.yangshipin.cn;$openToken;https:;$YSP_APPID;$input;")
            val yspsdksign = "$sig-$input"
            d["rand_str"] = rand(10)
            d["signature"] = md5(joinDefault(d) + TC)

            val headers = mutableMapOf(
                "User-Agent" to UA,
                "Origin" to "https://www.yangshipin.cn",
                "Referer" to referer,
                "Content-Type" to "application/json;charset=UTF-8",
                "yspappid" to YSP_APPID,
                "Accept" to "application/json, text/plain, */*",
                "yspsdkinput" to sdkInput,
                "yspsdksign" to yspsdksign,
                "seqid" to seqId.toString(),
                "request-id" to requestId,
                "Cookie" to cookie
            )
            if (playerToken.isNotEmpty()) headers["yspPlayerToken"] = playerToken
            if (playerTs.isNotEmpty()) headers["yspticket"] = yspticket(pid, playerTs, guid, YSP_APPID)

            val liveBody = http(
                "POST",
                "https://player-api.yangshipin.cn/v1/player/get_live_info",
                headers,
                JSONObject(d).toString()
            )
            val playurl = runCatching {
                JSONObject(liveBody).optJSONObject("data")?.optString("playurl").orEmpty()
            }.getOrDefault("")
            Log.i(TAG, "get_live_info playurl=${playurl.take(120)} status=${liveBody.take(80)}")
            playurl.ifEmpty { null }
        } catch (t: Throwable) {
            Log.e(TAG, "取流失败: ${t.javaClass.simpleName}: ${t.message}", t)
            null
        }
    }

    // ---------------- 签名 / 加密 ----------------

    private fun md5(s: String): String {
        val md = MessageDigest.getInstance("MD5")
        val b = md.digest(s.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(b.size * 2)
        for (v in b) sb.append(String.format("%02x", v.toInt() and 0xff))
        return sb.toString()
    }

    private fun rand(n: Int): String {
        val cs = "ABCDEFGHIJKlMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        val sb = StringBuilder(n)
        for (i in 0 until n) sb.append(cs[(Math.random() * cs.length).toInt()])
        return sb.toString()
    }

    private fun javaHash(s: String): Int {
        var h = 0
        for (c in s) h = (h shl 5) - h + c.code
        return h
    }

    /** 参数按 key 默认排序拼接（等价 JS 的 Object.keys().sort()） */
    private fun joinDefault(m: Map<String, Any>): String =
        m.keys.sorted().joinToString("&") { "$it=${m[it]}" }

    /** 参数按 localeCompare 排序拼接（这里 ASCII 下与默认一致） */
    private fun joinLocale(m: Map<String, Any>): String =
        m.keys.sortedWith { a, b -> a.compareTo(b) }.joinToString("&") { "$it=${m[it]}" }

    private fun ckey(cnlid: String, ts: Long, version: String, guid: String,
                     platform: String, url: String, ua: String): String {
        val yl = url.take(24)
        val gl = ua.lowercase().take(24)
        val ml = ""
        val sl = "|$cnlid|$ts|$SALT_DEV|$version|$guid|$platform|$yl|$gl|$ml|Mozilla|Netscape|Linux x86_64|"
        val plain = "|${javaHash(sl)}$sl"
        return "--01" + aesCbcHex(plain, KEY_HEX, IV_HEX).uppercase()
    }

    private fun yspticket(livepid: String, ts: String, guid: String, appid: String): String {
        val plain = "$livepid&$ts&$guid&$appid&${rand(10)}"
        return aesCtrHex(plain, TICKET_KEY_HEX, TICKET_IV_HEX)
    }

    private fun aesCbcHex(plain: String, keyHex: String, ivHex: String): String {
        val key = hexBytes(keyHex)
        val iv = hexBytes(ivHex)
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return hex(c.doFinal(plain.toByteArray(Charsets.UTF_8)))
    }

    /** Android 4.3 没有 AES/CTR，这里用 AES-ECB 生成密钥流手动做 CTR */
    private fun aesCtrHex(plain: String, keyHex: String, ivHex: String): String {
        val key = hexBytes(keyHex)
        val counter = hexBytes(ivHex)
        val src = plain.toByteArray(Charsets.UTF_8)
        val out = ByteArray(src.size)
        val ecb = Cipher.getInstance("AES/ECB/NoPadding")
        ecb.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        var off = 0
        while (off < src.size) {
            val ks = ecb.doFinal(counter)
            val n = minOf(16, src.size - off)
            for (i in 0 until n) out[off + i] = (src[off + i].toInt() xor ks[i].toInt()).toByte()
            // 大端 128 位计数器 +1
            var i = 15
            while (i >= 0) {
                counter[i] = (counter[i] + 1).toByte()
                if (counter[i].toInt() != 0) break
                i--
            }
            off += 16
        }
        return hex(out)
    }

    private fun hexBytes(s: String): ByteArray {
        val out = ByteArray(s.length / 2)
        for (i in out.indices) out[i] = ((hexVal(s[i * 2]) shl 4) or hexVal(s[i * 2 + 1])).toByte()
        return out
    }

    private fun hexVal(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> 0
    }

    private fun hex(b: ByteArray): String {
        val sb = StringBuilder(b.size * 2)
        for (v in b) sb.append(String.format("%02x", v.toInt() and 0xff))
        return sb.toString()
    }

    private fun encode(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")

    // ---------------- HTTP ----------------

    private fun http(method: String, url: String, headers: Map<String, String>, body: String?): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        conn.requestMethod = method
        conn.instanceFollowRedirects = true
        for ((k, v) in headers) conn.setRequestProperty(k, v)
        if (conn is HttpsURLConnection) {
            conn.sslSocketFactory = TRUST_ALL
            conn.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
        }
        if (body != null) {
            conn.doOutput = true
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val code = conn.responseCode
        val stream: InputStream = if (code in 200..299) conn.inputStream else conn.errorStream ?: conn.inputStream
        val text = stream.use { readAll(it).toString(Charsets.UTF_8) }
        conn.disconnect()
        return text
    }

    private fun readAll(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream(1 shl 14)
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** 4.3 证书库旧，央视频 CDN 部分证书链校验不过；只用于拉公开视频流 */
    private val TRUST_ALL: SSLSocketFactory by lazy {
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = arrayOf()
        }), null)
        Tls12(ctx.socketFactory)
    }

    private class Tls12(private val delegate: SSLSocketFactory) : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
        override fun createSocket(s: java.net.Socket, host: String, port: Int, autoClose: Boolean): java.net.Socket =
            patch(delegate.createSocket(s, host, port, autoClose))
        override fun createSocket(host: String, port: Int): java.net.Socket = patch(delegate.createSocket(host, port))
        override fun createSocket(host: String, port: Int, localHost: java.net.InetAddress, localPort: Int): java.net.Socket =
            patch(delegate.createSocket(host, port, localHost, localPort))
        override fun createSocket(host: java.net.InetAddress, port: Int): java.net.Socket = patch(delegate.createSocket(host, port))
        override fun createSocket(address: java.net.InetAddress, port: Int, localAddress: java.net.InetAddress, localPort: Int): java.net.Socket =
            patch(delegate.createSocket(address, port, localAddress, localPort))
        private fun patch(s: java.net.Socket): java.net.Socket {
            if (s is SSLSocket) {
                try {
                    val want = s.enabledProtocols.filter { it == "TLSv1.2" || it == "TLSv1.1" || it == "TLSv1" }
                    if (want.isNotEmpty()) s.enabledProtocols = want.toTypedArray()
                } catch (_: Throwable) {
                }
            }
            return s
        }
    }
}
