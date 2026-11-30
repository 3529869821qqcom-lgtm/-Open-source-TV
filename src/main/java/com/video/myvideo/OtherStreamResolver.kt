package com.video.myvideo

import android.content.Context
import android.util.Base64
import android.util.Log
import org.json.JSONObject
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

/**
 * 「其他」分栏里需要现取地址的两个频道：
 *  - 山东少儿：齐鲁网，AES 加密的 exchange 接口；
 *  - 金鹰卡通：芒果 TV，按参数排序 + 盐做 MD5 签名。
 *
 * 与 MainActivity 里的旧实现相比，这里统一强制 TLS 1.2：
 * Android 4.3 默认只开 TLS 1.0，齐鲁网的接口会直接握手失败。
 */
object OtherStreamResolver {

    private const val TAG = "CCTV_OTHER"

    /**
     * 齐鲁网取流接口。
     * 注意必须用 http：该域名的 https 走了腾讯 EdgeOne 的机器人防护，
     * 非浏览器 TLS 指纹（Android 4.3 的 OpenSSL 也算）会被直接拦成 HTTP 567；
     * http 没有这层防护，且 4.3 上也不用再折腾 TLS 1.2 握手。
     */
    private const val IQILU_API = "http://feiying.litenews.cn/api/v1/auth/exchange"
    private const val IQILU_KEY = "BWRFYSNCOGIXUTPA"
    private const val IQILU_IV = "0000000000000000"
    private const val IQILU_MXPX = "QZMVKTRHPLXADJNE"

    private const val MGTV_API = "https://pwlp.bz.mgtv.com/v1/live/source"
    private const val MGTV_APP_VERSION = "imgotv-pch5-1.2.3"
    private const val MGTV_SALT = "LMFwh1k1m@pvt#Pt"

    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0.0.0 Safari/537.36"

    /** 这两个频道当前是否由 [NativeLiveActivity] 原生播放 */
    fun supports(slug: String): Boolean = slug == "other_sdse" || slug == "other_mgtv287"

    /** 拉流/分片需要的 Referer，缺了会被 CDN 403 */
    fun refererFor(slug: String): String? = when (slug) {
        "other_sdse" -> "https://v.iqilu.com/"
        "other_mgtv287" -> "https://www.mgtv.com/"
        else -> null
    }

    fun resolve(context: Context, slug: String): String? = when (slug) {
        "other_sdse" -> iqilu("24605")
        "other_mgtv287" -> mgtv(context, "287")
        else -> null
    }

    // ---------------- 齐鲁网 ----------------

    private fun iqilu(cid: String): String? {
        return try {
            val t = System.currentTimeMillis()
            val sig = md5Hex(cid + t + IQILU_MXPX)
            val plain = "{\"channelMark\":\"$cid\"}"
            val body = iqiluCrypto(plain, true) ?: return null
            val conn = open("$IQILU_API?t=$t&s=$sig")
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "text/plain;charset=UTF-8")
            conn.setRequestProperty("Referer", "https://v.iqilu.com/")
            conn.setRequestProperty("Origin", "https://v.iqilu.com")
            conn.setRequestProperty("Accept", "*/*")
            conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
            conn.outputStream.use { it.write(body.toByteArray()) }
            val code = conn.responseCode
            val resp = (if (code == 200) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText()?.trim().orEmpty()
            conn.disconnect()
            if (code != 200) {
                Log.w(TAG, "iqilu HTTP $code ${resp.take(80)}")
                return null
            }
            val json = iqiluCrypto(resp, false) ?: return null
            Log.i(TAG, "iqilu exchange=$json")
            val obj = JSONObject(json)
            if (obj.optInt("code") != 1) return null
            obj.optString("data").takeIf { it.startsWith("http") }
        } catch (e: Exception) {
            Log.w(TAG, "iqilu fail: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    private fun iqiluCrypto(text: String, encrypt: Boolean): String? = try {
        val key = SecretKeySpec(IQILU_KEY.toByteArray(), "AES")
        val iv = IvParameterSpec(IQILU_IV.toByteArray())
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        if (encrypt) {
            c.init(Cipher.ENCRYPT_MODE, key, iv)
            Base64.encodeToString(c.doFinal(text.toByteArray()), Base64.NO_WRAP)
        } else {
            c.init(Cipher.DECRYPT_MODE, key, iv)
            String(c.doFinal(Base64.decode(text, Base64.DEFAULT)))
        }
    } catch (e: Exception) {
        Log.w(TAG, "iqilu aes: ${e.message}")
        null
    }

    // ---------------- 芒果 TV ----------------

    private fun mgtv(context: Context, cameraId: String): String? {
        return try {
            val t = System.currentTimeMillis().toString()
            val did = mgtvDid(context)
            val params = linkedMapOf(
                "cameraId" to cameraId, "activityId" to "", "platform" to "4",
                "appVersion" to MGTV_APP_VERSION, "clientKey" to "pcweb",
                "auth_mode" to "1", "local_definition" to "", "init_definition" to "2",
                "did" to did, "uid" to "", "token" to "", "_t" to t,
                "deviceId" to did, "hdts" to "h264", "lls" to "1",
                "supportFlv" to "1"
            )
            val plain = params.keys.sorted().joinToString("") { it + params[it] }
            val sign = md5Hex(MGTV_SALT + plain + MGTV_SALT).uppercase()
            val qs = params.entries.joinToString("&") {
                "${it.key}=${android.net.Uri.encode(it.value)}"
            }
            val conn = open("$MGTV_API?_support=10000000&$qs&sign=$sign")
            conn.setRequestProperty("Referer", "https://www.mgtv.com/")
            val text = conn.inputStream.bufferedReader().readText()
            conn.disconnect()

            val json = JSONObject(text)
            if (json.optInt("code") != 0) {
                Log.w(TAG, "mgtv code=${json.optInt("code")} msg=${json.optString("msg")}")
                return null
            }
            val sources = json.optJSONObject("data")?.optJSONArray("sources") ?: return null
            // 接口可能同时给 m3u8 / flv，优先取 HLS
            val urls = ArrayList<String>()
            for (i in 0 until sources.length()) {
                val o = sources.optJSONObject(i) ?: continue
                val u = o.optString("url")
                if (!u.isNullOrBlank() && u.startsWith("http")) urls.add(u)
            }
            urls.firstOrNull { it.contains(".m3u8") } ?: urls.firstOrNull()
        } catch (e: Exception) {
            Log.w(TAG, "mgtv fail: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    private fun mgtvDid(context: Context): String {
        val p = context.getSharedPreferences("video_prefs", Context.MODE_PRIVATE)
        p.getString("mgtv_did", null)?.let { return it }
        val id = java.util.UUID.randomUUID().toString()
        p.edit().putString("mgtv_did", id).apply()
        return id
    }

    // ---------------- 工具 ----------------

    private fun open(url: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        conn.setRequestProperty("User-Agent", UA)
        if (conn is HttpsURLConnection) {
            conn.sslSocketFactory = TLS12
            conn.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
        }
        return conn
    }

    private fun md5Hex(s: String): String {
        val md = MessageDigest.getInstance("MD5")
        val bytes = md.digest(s.toByteArray())
        val sb = StringBuilder()
        for (b in bytes) sb.append(String.format("%02x", b))
        return sb.toString()
    }

    /** 4.3 默认不开 TLS 1.2，这里强制打开 */
    private class Tls12(private val delegate: SSLSocketFactory) : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
        override fun createSocket(s: java.net.Socket, host: String, port: Int, autoClose: Boolean) =
            enable(delegate.createSocket(s, host, port, autoClose))
        override fun createSocket(host: String, port: Int) =
            enable(delegate.createSocket(host, port))
        override fun createSocket(host: String, port: Int, localHost: java.net.InetAddress, localPort: Int) =
            enable(delegate.createSocket(host, port, localHost, localPort))
        override fun createSocket(host: java.net.InetAddress, port: Int) =
            enable(delegate.createSocket(host, port))
        override fun createSocket(
            address: java.net.InetAddress, port: Int,
            localAddress: java.net.InetAddress, localPort: Int
        ) = enable(delegate.createSocket(address, port, localAddress, localPort))

        private fun enable(s: java.net.Socket): java.net.Socket {
            if (s is SSLSocket) {
                try {
                    // 必须从 supportedProtocols 里挑：4.3 的 enabledProtocols 默认不含 TLSv1.2，
                    // 从 enabled 里过滤等于永远开不了 1.2，握手会直接被服务端拒绝
                    val supported = s.supportedProtocols
                    val want = supported.filter { it == "TLSv1.2" || it == "TLSv1.1" || it == "TLSv1" }
                    if (want.isNotEmpty()) s.enabledProtocols = want.toTypedArray()
                    // 4.3 默认启用的套件偏少，部分 CDN 会报 handshake failure；这里放开全部可用套件
                    val ciphers = s.supportedCipherSuites?.filter {
                        it.startsWith("TLS_") && !it.contains("_NULL_") &&
                            !it.contains("_anon_") && !it.contains("_EXPORT_") && !it.contains("_RC4_")
                    }
                    if (!ciphers.isNullOrEmpty()) s.enabledCipherSuites = ciphers.toTypedArray()
                } catch (_: Throwable) {
                }
            }
            return s
        }
    }

    private val TLS12: SSLSocketFactory by lazy {
        // 4.3 的根证书库太旧，部分 CDN 证书链校验不过；这里与本地代理一致，对公开直播流放宽校验
        val trustAll = object : javax.net.ssl.X509TrustManager {
            override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = emptyArray()
        }
        Tls12(
            SSLContext.getInstance("TLS").apply {
                init(null, arrayOf<javax.net.ssl.TrustManager>(trustAll), null)
            }.socketFactory
        )
    }
}
