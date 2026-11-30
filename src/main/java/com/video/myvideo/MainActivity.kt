package com.video.myvideo

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.Base64
import android.util.Log
import android.util.LruCache
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import org.xwalk.core.CustomViewCallback
import org.xwalk.core.XWalkCookieManager
import org.xwalk.core.XWalkResourceClient
import org.xwalk.core.XWalkSettings
import org.xwalk.core.XWalkUIClient
import org.xwalk.core.XWalkView
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.ui.PlayerView
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject

/**
 * 单 Activity：首页列表 + 播放层。
 * WebView 只创建一次，返回列表只是隐藏播放层，切频道只换 URL，
 * 同一个频道再次进入不会重新加载页面。
 */
class MainActivity : AppCompatActivity() {

    private data class Channel(
        val name: String,
        val sub: String,
        val slug: String,
        val colorTop: Int,
        val colorBottom: Int,
        // 有的频道（如 CCTV-6）移动版不播，要用 PC 版页面 + 电脑 UA
        val desktop: Boolean = false,
        // 这个频道固定走央视频（央视网太卡），不受播放源设置影响
        val forceYsp: Boolean = false,
        // 地方频道直接带央视频 pid
        val pid: String? = null,
        // 卡片左侧的文字徽标（地方频道用省份简称，如「北京」）
        val badge: String? = null,
        // 直接给 m3u8 直播流（「其他」分栏），用 ExoPlayer 播放
        val stream: String? = null,
        // 齐鲁网直播频道号：m3u8 地址带时效签名，播放前现取
        val iqiluCid: String? = null,
        // 芒果 TV 直播频道号（cameraId），播放前现取地址
        val mgtvCid: String? = null,
        // 直接播放的网页地址（和央视/卫视一样用主 WebView 播放）
        val pageUrl: String? = null,
        // 网页播放失败时的兜底直播流（页面取不到 token 时自动接管）
        val fallback: String? = null,
        // 网页只有电脑版（如北京时间），必须用桌面 UA 打开
        val pageDesktop: Boolean = false,
        // 页面里的频道要点一下才切过去（如北京时间右侧频道列表），注入后自动点这个文字
        val clickText: String? = null,
        // 页面需要登录态的 cookie（如北京时间 btv_key），加载前写进 WebView
        val cookie: String? = null
    ) {
        val url: String get() =
            pageUrl ?: if (desktop) "https://tv.cctv.com/live/$slug/index.shtml"
            else "https://tv.cctv.com/live/$slug/m/"
    }

    private val channels = listOf(
        Channel("CCTV-1", "综合", "cctv1", 0xFFE53935.toInt(), 0xFF7F1D1D.toInt()),
        Channel("CCTV-2", "财经", "cctv2", 0xFF1E88E5.toInt(), 0xFF0D3E7A.toInt()),
        // CCTV-3 央视网太卡，固定用央视频
        Channel("CCTV-3", "综艺", "cctv3", 0xFFFB8C00.toInt(), 0xFFE65100.toInt(), forceYsp = true),
        Channel("CCTV-4 亚洲", "中文国际 (亚)", "cctv4", 0xFF3949AB.toInt(), 0xFF1A237E.toInt()),
        Channel("CCTV-4 欧洲", "中文国际 (欧)", "cctveurope", 0xFFC62828.toInt(), 0xFF5D0F0F.toInt()),
        Channel("CCTV-4 美洲", "中文国际 (美)", "cctvamerica", 0xFF1565C0.toInt(), 0xFF0A3A6B.toInt()),
        Channel("CCTV-5", "体育", "cctv5", 0xFF2E7D32.toInt(), 0xFF14532D.toInt()),
        // CCTV-5+ 移动版页面本身就写着「本时段节目请使用电脑端观看」，只能用电脑版页
        Channel("CCTV-5+", "体育赛事", "cctv5plus", 0xFF00897B.toInt(), 0xFF004D40.toInt()),
        Channel("CCTV-6", "电影", "cctv6", 0xFF8E24AA.toInt(), 0xFF4A148C.toInt(),forceYsp = true),
        Channel("CCTV-7", "国防军事", "cctv7", 0xFF6D4C41.toInt(), 0xFF3E2723.toInt()),
        Channel("CCTV-8", "电视剧", "cctv8", 0xFFF57C00.toInt(), 0xFF7C2D12.toInt(),forceYsp = true),
        Channel("CCTV-9", "纪录", "cctvjilu", 0xFF546E7A.toInt(), 0xFF263238.toInt()),
        Channel("CCTV-10", "科教", "cctv10", 0xFF0097A7.toInt(), 0xFF004D5A.toInt()),
        Channel("CCTV-11", "戏曲", "cctv11", 0xFFAD1457.toInt(), 0xFF4A0B25.toInt()),
        Channel("CCTV-12", "社会与法", "cctv12", 0xFF455A64.toInt(), 0xFF1C262B.toInt()),
        Channel("CCTV-13", "新闻", "cctv13", 0xFF00897B.toInt(), 0xFF064E3B.toInt()),
        Channel("CCTV-14", "少儿", "cctvchild", 0xFFFFB300.toInt(), 0xFFB26A00.toInt()),
        Channel("CCTV-15", "音乐", "cctv15", 0xFFD81B60.toInt(), 0xFF7A0E36.toInt()),
        Channel("CCTV-16", "奥林匹克", "cctv16", 0xFFF9A825.toInt(), 0xFF8D6E00.toInt()),
        Channel("CCTV-17", "农业农村", "cctv17", 0xFF7CB342.toInt(), 0xFF33691E.toInt()),
    )

    // 央视频（yangshipin）各频道的 pid，和上面的频道列表分开维护。
    // 只收央视频「限免」区之前的 CCTV 台；没有 pid 的台在央视频源下不显示。
    private val YSP_PIDS = mapOf(
        "cctv1" to "600001859",
        "cctv2" to "600001800",
        "cctv3" to "600001801",
        "cctv4" to "600001814",
        "cctv5" to "600001818",
        "cctv5plus" to "600001817",
        "cctv6" to "600108442",
        "cctv7" to "600004092",
        "cctv8" to "600001803",
        "cctvjilu" to "600004078",
        "cctv10" to "600001805",
        "cctv11" to "600001806",
        "cctv12" to "600001807",
        "cctv13" to "600001811",
        "cctvchild" to "600001809",
        "cctv15" to "600001815",
        "cctv16" to "600098637",
        "cctv17" to "600001810",
        // CCTV-17 后面还有这些（央视频独有，央视网没有对应页面）
        "cctv4k" to "600002264",
        "cctv8k" to "600156816",
        "cgtn" to "600014550",
        "cgtndoc" to "600084781",
        "cgtnru" to "600084758",
        "cgtnfr" to "600084704",
        "cgtnes" to "600084744",
        "cgtnar" to "600084782",
        "fytheater" to "600099658",
        "firsttheater" to "600099655",
        "oldtheater" to "600099620",
    )

    // 只有央视频才有的频道，切央视频源时追加到列表末尾
    private val yspOnlyChannels = listOf(
        Channel("CCTV-4K", "超高清", "cctv4k", 0xFFB71C1C.toInt(), 0xFF4A0A0A.toInt()),
        Channel("CCTV-8K", "超高清", "cctv8k", 0xFF6A1B9A.toInt(), 0xFF2A0845.toInt()),
        Channel("CGTN", "英语", "cgtn", 0xFF0277BD.toInt(), 0xFF013A5C.toInt()),
        Channel("CGTN 纪录", "外语纪录", "cgtndoc", 0xFF00838F.toInt(), 0xFF00363D.toInt()),
        Channel("CGTN 俄语", "俄语", "cgtnru", 0xFF5C6BC0.toInt(), 0xFF283593.toInt()),
        Channel("CGTN 法语", "法语", "cgtnfr", 0xFF26A69A.toInt(), 0xFF00695C.toInt()),
        Channel("CGTN 西语", "西班牙语", "cgtnes", 0xFFEF6C00.toInt(), 0xFF8C3B00.toInt()),
        Channel("CGTN 阿语", "阿拉伯语", "cgtnar", 0xFF8D6E63.toInt(), 0xFF3E2723.toInt()),
        Channel("风云剧场", "剧场", "fytheater", 0xFF4E342E.toInt(), 0xFF1B0F0C.toInt()),
        Channel("第一剧场", "剧场", "firsttheater", 0xFF37474F.toInt(), 0xFF161E22.toInt()),
        Channel("怀旧剧场", "剧场", "oldtheater", 0xFF616161.toInt(), 0xFF242424.toInt()),
    )

    // 地方频道（各大卫视）：央视网没有对应页面，全部固定走央视频
    private val localChannels = listOf(
        Channel("河北卫视", "河北", "sat_hebei", 0xFF3949AB.toInt(), 0xFF141C57.toInt(),
            forceYsp = true, pid = "600002493", badge = "河北"),
        Channel("北京卫视", "北京", "sat_bj", 0xFFC62828.toInt(), 0xFF5A0E0E.toInt(),
            forceYsp = true, pid = "600002309", badge = "北京"),
        Channel("江苏卫视", "江苏", "sat_js", 0xFF1565C0.toInt(), 0xFF0A2C4D.toInt(),
            forceYsp = true, pid = "600002521", badge = "江苏"),
        Channel("东方卫视", "上海", "sat_df", 0xFFAD1457.toInt(), 0xFF4A0A28.toInt(),
            forceYsp = true, pid = "600002483", badge = "上海"),
        Channel("浙江卫视", "浙江", "sat_zj", 0xFF00897B.toInt(), 0xFF003D36.toInt(),
            forceYsp = true, pid = "600002520", badge = "浙江"),
        Channel("湖南卫视", "湖南", "sat_hn", 0xFFF9A825.toInt(), 0xFF7A4E00.toInt(),
            forceYsp = true, pid = "600002475", badge = "湖南"),
        Channel("湖北卫视", "湖北", "sat_hb", 0xFF5C6BC0.toInt(), 0xFF283593.toInt(),
            forceYsp = true, pid = "600002508", badge = "湖北"),
        Channel("广东卫视", "广东", "sat_gd", 0xFFEF6C00.toInt(), 0xFF7A3400.toInt(),
            forceYsp = true, pid = "600002485", badge = "广东"),
        Channel("广西卫视", "广西", "sat_gx", 0xFF2E7D32.toInt(), 0xFF0F3D12.toInt(),
            forceYsp = true, pid = "600002509", badge = "广西"),
        Channel("黑龙江卫视", "黑龙江", "sat_hlj", 0xFF4E342E.toInt(), 0xFF1B0F0C.toInt(),
            forceYsp = true, pid = "600002498", badge = "黑龙"),
        Channel("海南卫视", "海南", "sat_hainan", 0xFF0097A7.toInt(), 0xFF00454D.toInt(),
            forceYsp = true, pid = "600002506", badge = "海南"),
        Channel("重庆卫视", "重庆", "sat_cq", 0xFF6A1B9A.toInt(), 0xFF2A0845.toInt(),
            forceYsp = true, pid = "600002531", badge = "重庆"),
        Channel("深圳卫视", "深圳", "sat_sz", 0xFF00695C.toInt(), 0xFF002E27.toInt(),
            forceYsp = true, pid = "600002481", badge = "深圳"),
        Channel("四川卫视", "四川", "sat_sc", 0xFFD84315.toInt(), 0xFF5A1A08.toInt(),
            forceYsp = true, pid = "600002516", badge = "四川"),
        Channel("河南卫视", "河南", "sat_henan", 0xFF8D6E63.toInt(), 0xFF3E2723.toInt(),
            forceYsp = true, pid = "600002525", badge = "河南"),
        Channel("东南卫视", "福建", "sat_dn", 0xFF00838F.toInt(), 0xFF00363D.toInt(),
            forceYsp = true, pid = "600002484", badge = "福建"),
        Channel("贵州卫视", "贵州", "sat_gz", 0xFF7B1FA2.toInt(), 0xFF33084A.toInt(),
            forceYsp = true, pid = "600002490", badge = "贵州"),
        Channel("江西卫视", "江西", "sat_jx", 0xFFC2185B.toInt(), 0xFF4A0A24.toInt(),
            forceYsp = true, pid = "600002503", badge = "江西"),
        Channel("辽宁卫视", "辽宁", "sat_ln", 0xFF1E88E5.toInt(), 0xFF0A3D66.toInt(),
            forceYsp = true, pid = "600002505", badge = "辽宁"),
        Channel("安徽卫视", "安徽", "sat_ah", 0xFF43A047.toInt(), 0xFF16491A.toInt(),
            forceYsp = true, pid = "600002532", badge = "安徽"),
        Channel("山东卫视", "山东", "sat_sd", 0xFFF4511E.toInt(), 0xFF7A2408.toInt(),
            forceYsp = true, pid = "600002513", badge = "山东"),
        Channel("天津卫视", "天津", "sat_tj", 0xFF009688.toInt(), 0xFF00443D.toInt(),
            forceYsp = true, pid = "600152137", badge = "天津"),
        Channel("中国教育电视台1频道", "教育", "sat_cetv1", 0xFF26A69A.toInt(), 0xFF00695C.toInt(),
            forceYsp = true, pid = "600171827", badge = "CETV"),
        Channel("新疆卫视", "新疆", "sat_xj", 0xFFFF7043.toInt(), 0xFF7A2E18.toInt(),
            forceYsp = true, pid = "600152138", badge = "新疆"),
    )

    // 「动画片」分栏：少儿 / 卡通频道（原「其他」里的山东少儿、金鹰卡通移到这里）
    private val cartoonChannels = listOf(
        Channel("山东少儿", "齐鲁网 · 少儿", "other_sdse", 0xFFEF6C00.toInt(), 0xFF8C3A00.toInt(),
            badge = "山东", iqiluCid = "24605"),
        Channel("金鹰卡通", "芒果 TV · 卡通", "other_mgtv287", 0xFFFF8A65.toInt(), 0xFFC62828.toInt(),
            badge = "芒果", mgtvCid = "287"),
    )

    // 「其他」分栏：直接播放 m3u8 直播流
    private val otherChannels = listOf(
        Channel("广东少儿", "广东台 · 少儿", "other_gdtv54", 0xFF42A5F5.toInt(), 0xFF0D47A1.toInt(),
            badge = "广东", pageUrl = "https://www.gdtv.cn/tvChannelDetail/54"),
        Channel("嘉佳卡通", "广东台 · 卡通", "other_gdtv66", 0xFFFFB74D.toInt(), 0xFFE65100.toInt(),
            badge = "广东", pageUrl = "https://www.gdtv.cn/tvChannelDetail/66"),
        // 浙江少儿：官方接口直接给 m3u8，auth_key 是页面自己用 md5 算的，App 可以原样复算
        Channel("浙江少儿", "浙江台 · 少儿", "other_cztv108",
            0xFF81D4FA.toInt(), 0xFF0277BD.toInt(),
            badge = "浙江", pageUrl = "https://www.cztv.com/liveTV/108"),
        // 内蒙古少儿：官方接口用 XXTEA 加解密，App 内可完整复现
        Channel("内蒙古少儿", "内蒙古台 · 少儿", "other_nmtv2318",
            0xFFA5D6A7.toInt(), 0xFF2E7D32.toInt(),
            badge = "内蒙", pageUrl = "https://www.nmtv.cn/liveTv"),
        // 东方卫视：看看新闻官方直播（频道 id=1），地址由隐藏 WebView 打开页面抓取
        Channel("东方卫视", "上海台 · 综合", "other_kk1",
            0xFF90CAF9.toInt(), 0xFF0D47A1.toInt(),
            badge = "东方", pageUrl = "https://live.kankanews.com/huikan?id=1"),
        // 哈哈炫动：看看新闻频道 id=9（上视少儿），取流方式与东方卫视完全一致
        Channel("哈哈炫动", "上海台 · 少儿", "other_kk9",
            0xFFF48FB1.toInt(), 0xFFAD1457.toInt(),
            badge = "炫动", pageUrl = "https://live.kankanews.com/huikan?id=9"),
        // 福建少儿：App 内调签名接口拿带 _upt 的最新 m3u8，交给 ExoPlayer；
        // 接口异常时回落到官方网页 WebView 播放
        Channel("福建少儿", "福建台 · 少儿", "other_fjtv_sepd",
            0xFF80DEEA.toInt(), 0xFF006064.toInt(),
            badge = "福建", pageUrl = "https://live.fjtv.net/sepd/"),
        Channel("卡酷少儿", "北京台 · 少儿", "other_kaku", 0xFFFF7043.toInt(), 0xFFBF360C.toInt(),
            badge = "北京", pageUrl = "https://www.btime.com/btv/btvsy_index",
            pageDesktop = true, clickText = "卡酷少儿",
            // 登录态只需要 usid + lf（btv_key 及 Hm_*/sensorsdata 等都是统计，不用带）
            // usid 可在设置页修改，这里只是出厂默认值
            cookie = "usid=$KAKU_DEFAULT_USID; lf=$KAKU_DEFAULT_LF"),
        // 深圳少儿：页面里的 id=7881 是栏目 ID，播放器实际要的频道 ID 是 1SIQj6s
        // （sztv-live.sztv.com.cn/info.json 里查到的 p 值），用桌面 UA 打开播放器页
        Channel("深圳少儿", "深圳广电 · 少儿", "other_sztv7881",
            0xFF42A5F5.toInt(), 0xFF1565C0.toInt(),
            badge = "深圳", pageUrl = "https://www.sztv.com.cn/pindao/index.html?liveId=1SIQj6s",
            pageDesktop = true),
        Channel("深圳卫视4K", "深圳广电 · 超高清", "other_sztv4k",
            0xFF7E57C2.toInt(), 0xFF4527A0.toInt(),
            badge = "深圳", pageUrl = "https://www.sztv.com.cn/pindao/index.html?liveId=R77mK1v",
            pageDesktop = true),
        // 以下 liveId 同样取自 sztv-live.sztv.com.cn/info.json 的 p 值
        Channel("都市频道", "深圳广电 · 都市", "other_sztvds",
            0xFF4DB6AC.toInt(), 0xFF00695C.toInt(),
            badge = "深圳", pageUrl = "https://www.sztv.com.cn/pindao/index.html?liveId=ZwxzUXr",
            pageDesktop = true),
        Channel("电视剧频道", "深圳广电 · 电视剧", "other_sztvdsj",
            0xFFFF8A65.toInt(), 0xFFBF360C.toInt(),
            badge = "深圳", pageUrl = "https://www.sztv.com.cn/pindao/index.html?liveId=4azbkoY",
            pageDesktop = true),
        Channel("国际频道", "深圳广电 · 国际", "other_sztvgj",
            0xFF9575CD.toInt(), 0xFF311B92.toInt(),
            badge = "深圳", pageUrl = "https://www.sztv.com.cn/pindao/index.html?liveId=sztvgjpd",
            pageDesktop = true),
        // 江西少儿：纯 WebView，桌面 UA 直接进 #/jxtv6 路由，并自动点一次「少儿频道」兜底
        Channel("江西少儿", "江西台 · 少儿", "other_jxtv6",
            0xFF4FC3F7.toInt(), 0xFF01579B.toInt(),
            badge = "江西", pageUrl = "https://www.jxntv.cn/live/#/jxtv6",
            pageDesktop = true, clickText = "少儿频道"),
    )

    // 当前分栏显示的频道列表（带缓存）。
    // 滑动时 getItemCount/bind 会被高频调用，每次都重新 filter/map 会不停分配对象触发 GC，
    // 在弱盒子上表现就是滚动一卡一卡；这里只在分栏或播放源变化时重算一次。
    private var displayCache: List<Channel>? = null
    private var displayCacheTab = -1
    private var displayCacheYsp = false

    private val displayChannels: List<Channel>
        get() {
            if (displayCache == null || displayCacheTab != tabIndex || displayCacheYsp != useYsp) {
                displayCache = when (tabIndex) {
                    1 -> localChannels
                    2 -> otherChannels
                    3 -> cartoonChannels
                    else -> shownChannels
                }
                displayCacheTab = tabIndex
                displayCacheYsp = useYsp
            }
            return displayCache!!
        }

    // 当前播放源能看的频道：央视频源只保留有 pid 的台，并追加央视频独有频道
    private val shownChannels: List<Channel>
        get() = if (useYsp)
            channels.filter { YSP_PIDS.containsKey(it.slug) }
                .map {
                    // 央视频只有 CCTV-4 一个版本，直接显示「中文国际」
                    if (it.slug == "cctv4") it.copy(name = "CCTV-4", sub = "中文国际") else it
                } + yspOnlyChannels
        else channels

    private lateinit var playerLayer: FrameLayout
    private lateinit var controlsBar: FrameLayout
    private lateinit var backBtn: TextView
    private lateinit var switchBtn: TextView
    private lateinit var qualityBtn: TextView
    // 浙江少儿清晰度：1080P / 720P，存在本地，下次进台沿用
    private var cztvQuality: String? = null
    private lateinit var loadingView: TextView
    private lateinit var loadingBg: ImageView
    private lateinit var loadingBox: LinearLayout
    private lateinit var loaderAnim: CssLoaderView
    private lateinit var titleView: TextView
    private lateinit var pickerPanel: FrameLayout
    private lateinit var pickerGrid: LinearLayout
    private lateinit var pickerScroll: ScrollView
    private lateinit var pickerModeText: TextView

    // 点击控件栏的判定
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var loadingSec = 0

    private var web: XWalkView? = null
    // Crosswalk 在 4.3 上同一 Activity 只能初始化一次引擎，第二次构造会抛
    // ApplicationStatus 的 AssertionError（native 层，catch 也拦不住崩溃），
    // 所以记住是否已经建过，避免任何路径再建第二个
    private var engineCreated = false
    // 启动后延迟预加载的任务，销毁时要取消，否则会对已销毁的 Activity 建引擎
    private val preloadTask = Runnable { preloadTopChannel() }
    // 首页空闲时预热 CCTV-1 的本地代理：点开时直接复用已解好的分片，起播快 2 秒以上
    private val prewarmFirstChannel = Runnable {
        if (!playing && hasWindowFocus()) {
            try {
                ChannelPrewarm.start("cctv1")
            } catch (_: Throwable) {
            }
        }
    }
    // UI 回调（全屏、控制台日志）自己留一份引用给 onBackPressed 用
    private var webChrome: XWalkUIClient? = null
    // 预加载：启动 / 切分栏时先把第一张卡片的页面在后台加载好，点开即秒开
    private var warmSlug: String? = null
    private var warmUrl: String? = null
    // 直链流是否已经出画（用于超时兜底）
    private var streamReady = false
    // 当前 WebView 加载的是本地直链播放页（不走央视页那套注入/出画检测）
    private var streamMode = false
    // 偶发失败自动重试：同一个频道最多重取两次地址
    private var streamRetrySlug: String? = null
    private var streamRetries = 0
    // 当前是第几次重试（0 = 首次播放），用于把「加载中」改成「重试第一次」
    private var retryStage = 0
    // 连点同一个频道时去重，避免频繁导航把 WebView 网络栈弄崩
    private var lastStreamSlug: String? = null
    private var lastStreamAt = 0L
    // 上次见到的卡酷 usid/lf：设置页改过后要让页面重新加载才能写入新 cookie
    private var lastKakuSig: String? = null
    private var playing = false
    private var currentChannel: Channel? = null
    private var loadedUrl: String? = null

    // 播放源：false = 央视网（默认），true = 央视频
    private var useYsp = false

    // 首页分栏：0 = CCTV，1 = 地方频道，2 = 其他（暂时为空）
    private var tabIndex = 0

    private fun urlOf(ch: Channel): String {
        val pid = ch.pid ?: YSP_PIDS[ch.slug]
        return if ((useYsp || ch.forceYsp) && !pid.isNullOrBlank())
            "https://www.yangshipin.cn/tv/home?pid=$pid"
        else ch.url
    }

    // 当前频道是否走央视频（全局源 + 频道自身强制）
    private fun yspActive(ch: Channel?): Boolean = useYsp || (ch?.forceYsp == true)

    private fun updateCountText() {
        val src = when {
            // 「动画片」分栏只有少儿/卡通直链频道
            tabIndex == 3 -> "动画片"
            // 「其他」分栏是独立直链/网页源，跟央视/央视频无关
            tabIndex == 2 -> "其他"
            tabIndex == 1 || useYsp -> "央视频"
            else -> "央视网"
        }
        val text = "共 ${displayChannels.size} 个频道 · 播放源：$src"
        // 播放源名称用黑色，压在橙色侧边栏上更清楚
        val ss = SpannableString(text)
        val start = text.indexOf(src)
        if (src.isNotEmpty() && start >= 0) {
            ss.setSpan(
                ForegroundColorSpan(0xFF1A0F00.toInt()),
                start, start + src.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        findViewById<TextView>(R.id.tvCount).text = ss
    }

    // 首页分栏切换：CCTV / 地方频道 / 其他
    private fun selectTab(index: Int) {
        if (tabIndex == index) return
        tabIndex = index
        updateTabStyle()
        updateCountText()
        fillChannels()
        // fillChannels 里已经把新列表滚回顶部了
        // 换分栏后把这栏的第一张卡片也预加载好
        if (::playerLayer.isInitialized) playerLayer.post { preloadTopChannel() }
    }

    private fun updateTabStyle() {
        val ids = listOf(R.id.tabCctv, R.id.tabLocal, R.id.tabOther, R.id.tabCartoon)
        ids.forEachIndexed { i, id ->
            val v = findViewById<TextView>(id)
            val on = tabIndex == i
            // 侧边栏宫格：焦点深棕块 + 白描边；选中块橙底黑字；其余深玻璃块白字
            val focused = v.isFocused
            v.setBackgroundResource(
                when {
                    focused -> R.drawable.bg_side_tile_focus
                    on -> R.drawable.bg_side_tile_selected
                    else -> R.drawable.bg_side_tile
                }
            )
            v.setTextColor(
                if (on && !focused) 0xFF1A0F00.toInt() else 0xFFFFFFFF.toInt()
            )
        }
    }

    // 分类块：焦点只换背景（深棕底 + 白描边），按确定才切换分栏，
    // 切换后焦点直接落到列表第一张卡片
    private fun setupTabFocus(id: Int, index: Int) {
        val v = findViewById<TextView>(id)
        v.isFocusable = true
        v.isFocusableInTouchMode = false
        v.setOnFocusChangeListener { _, _ ->
            updateTabStyle()
        }
        v.setOnClickListener {
            selectTab(index)
            val rv = findViewById<RecyclerView>(R.id.channelList)
            rv.post {
                val target = (rv.layoutManager as? GridLayoutManager)?.findViewByPosition(0)
                if (target != null) {
                    target.requestFocus()
                } else {
                    // 换栏后列表还没完成布局，再等一帧
                    rv.postDelayed({
                        (rv.layoutManager as? GridLayoutManager)?.findViewByPosition(0)
                            ?.requestFocus()
                    }, 60)
                }
            }
        }
    }

    // 侧边栏「设置」：没有选中态，只在有遥控器焦点时显示白色块
    private fun setupSideFocus(id: Int) {
        val v = findViewById<TextView>(id)
        v.isFocusable = true
        v.isFocusableInTouchMode = false
        v.setOnFocusChangeListener { view, has ->
            view.setBackgroundResource(
                if (has) R.drawable.bg_side_tile_focus else R.drawable.bg_side_tile
            )
            (view as TextView).setTextColor(0xFFFFFFFF.toInt())
        }
    }

    private var readyAttempt = 0
    private var readyDone = false
    // 页面播放器连续报「找不到可用源」的次数（每 150ms 轮询一次）
    private var streamErrStreak = 0

    // 新页面还没开始加载（旧页面的 video 还在），此时不能判出画
    private var awaitingPage = false

    // 当前频道要注入的 JS（默认裁剪脚本，有的频道要多带一段「自动点频道」）
    private var injectJs: String = INJECT_JS



    private var fullView: View? = null
    private var fullCallback: CustomViewCallback? = null

    // 固定间隔轮询出画状态。
    // 不用「回调里再 postDelayed」的链式写法，因为页面导航时 evaluateJavascript
    // 的回调可能被取消，链一断就再也检测不到出画了（切换频道黑屏的根因）。
    private val readyCheck = object : Runnable {
        override fun run() {
            val w = web ?: return
            if (!playing || readyDone) return

            // 新页面尚未开始加载：旧页面的 video 还有 videoWidth，
            // 直接检测会误判成「已出画」，把上一个频道闪出来。这里先空转等新页面。
            if (awaitingPage) {
                if (readyAttempt >= 200) {
                    onReadyTimeout(w)
                    return
                }
                readyAttempt++
                w.postDelayed(this, 150)
                return
            }

            evalJs(w, READY_JS) { result ->
                if (playing && !readyDone) {
                    if (result?.contains("1") == true) {
                        readyDone = true
                        onVideoReady(w)
                    } else if (currentChannel?.fallback != null &&
                        result?.contains("2") == true
                    ) {
                        // 页面播放器持续报 SRC_NOT_SUPPORTED：约 4.5 秒还这样就走兜底流
                        streamErrStreak++
                        if (streamErrStreak >= 30) {
                            Log.w("CCTV_SW", "page src error, fallback ${currentChannel?.name}")
                            onReadyTimeout(w)
                        }
                    } else {
                        streamErrStreak = 0
                    }
                }
            }

            if (readyDone) return
            if (readyAttempt >= 200) {
                onReadyTimeout(w)
                return
            }
            readyAttempt++
            w.postDelayed(this, 150)
        }
    }

    // 30 秒没出画：有兜底流就交给 ExoPlayer，否则提示后亮出控件
    private fun onReadyTimeout(w: XWalkView) {
        readyDone = true
        streamErrStreak = 0
        val ch = currentChannel
        if (ch?.fallback != null) {
            playStream(ch)
            return
        }
        hideLoading()
        w.visibility = View.VISIBLE
        toast("30 秒未出画，可能设备不支持该加密流")
    }

    // 页面重定向 / SPA 切页时补注入
    private val injectLoop = object : Runnable {
        override fun run() {
            val w = web ?: return
            if (!playing) return
            // 新页面开始加载前，别再去动上一个频道的 DOM
            if (!awaitingPage) evalJs(w, injectJs)
            // 1 秒一次足够：太频繁会在页面主线程上反复跑裁剪，导致播放掉帧
            w.postDelayed(this, 1000)
        }
    }

    // 延迟抓页面结构，日志用
    private val dumpTask = Runnable {
        val w = web ?: return@Runnable
        if (playing) {
            dumpDom(w)
            dumpProg(w)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 简洁模式：不进首页，直接播放 CCTV-1，首页本身也关掉（返回键直接退出到桌面）
        if (isSimpleMode()) {
            enterSimpleMode()
            return
        }

        supportActionBar?.hide()
        // 电视是横屏设备，强制竖屏会被系统转 90° 显示
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        // statusBarColor / navigationBarColor 是 API 21 才有的方法，API 18 直接调会 NoSuchMethodError
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            window.statusBarColor = BG
            window.navigationBarColor = BG
        }

        setContentView(R.layout.activity_main)

        // 主界面首帧即将绘制时才关启动页：晚一点关也没有白屏，
        // 两个窗口背景是同一张启动图，衔接是无缝的
        window.decorView.viewTreeObserver.addOnPreDrawListener(
            object : android.view.ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    window.decorView.viewTreeObserver.removeOnPreDrawListener(this)
                    SplashActivity.dismissIfShowing()
                    return true
                }
            }
        )

        playerLayer = findViewById(R.id.playerLayer)
        // 播放层要吃掉所有点击，否则会穿透到下面的频道列表，点到卡片就换台
        playerLayer.isClickable = true
        // 遥控器按键也留在播放层，避免焦点跑到被遮住的列表卡片上
        playerLayer.isFocusable = true
        playerLayer.isFocusableInTouchMode = false

        // API 18 的 WebView 太老，央视频页面（ES6）跑不起来，默认改用央视网页源
        val yspDefault = Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT
        useYsp = getSharedPreferences(PREF, MODE_PRIVATE)
            .getBoolean(KEY_YSP, yspDefault)
        updateCountText()


        // 侧边栏「设置」：和分类同级
        findViewById<TextView>(R.id.tvSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        setupSideFocus(R.id.tvSettings)

        // 侧边栏「模式」：原生模式 / 简洁模式（同样和分类同级）
        findViewById<TextView>(R.id.tvMode).setOnClickListener { showModeDialog() }
        setupSideFocus(R.id.tvMode)

        setupTabFocus(R.id.tabCctv, 0)
        setupTabFocus(R.id.tabLocal, 1)
        setupTabFocus(R.id.tabOther, 2)
        setupTabFocus(R.id.tabCartoon, 3)
        updateTabStyle()

        // 启动后焦点默认落在「CCTV」分类上
        findViewById<TextView>(R.id.tabCctv).post {
            findViewById<TextView>(R.id.tabCctv).requestFocus()
        }

        fillChannels()
        buildPlayerControls()

        // 首页首帧出来后再预加载第一张卡片的页面（引擎 + 页面 + 播放器脚本全部提前跑完），
        // 同时预解析央视域名，点开频道时不再等页面加载
        window.decorView.post {
            Thread {
                try {
                    InetAddress.getAllByName("tv.cctv.com")
                } catch (_: Throwable) {
                }
            }.start()
        }
        // 预加载推迟到首帧之后 1.2 秒：WebView 创建 + 页面加载很吃 CPU，
        // TV 盒子性能弱，放在启动瞬间会和列表渲染抢资源，反而让 App 打开变慢
        window.decorView.postDelayed(preloadTask, 1200)
    }

    // ---------------- 列表 ----------------

    // 台标位图缓存：解码好的台标按「资源 id」存着，卡片滑出再滑回来不用重新解码
    // 高分辨率台标单张约几百 KB，按字节数限制缓存（最多占 1/8 可用内存），避免低内存盒子被撑爆
    private val logoCache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 8).toInt()
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    // 台标解码线程：把图片解码从主线程挪走，首帧不用等几十张台标解出来
    private val logoExecutor = java.util.concurrent.Executors.newFixedThreadPool(2) { r ->
        Thread(r, "logo-decode").apply { priority = Thread.NORM_PRIORITY - 1 }
    }

    private fun fillChannels() {
        val rv = findViewById<RecyclerView>(R.id.channelList)
        // 所有分类统一两列大卡片
        rv.layoutManager = GridLayoutManager(this, 2)
        // 关掉默认动画，切换分栏时列表直接刷新
        rv.itemAnimator = null
        rv.setHasFixedSize(true)
        // 多缓存几屏卡片，方向键滚动时少走一次 inflate/bind，遥控器跟手一些
        rv.setItemViewCacheSize(12)
        rv.adapter = ChannelAdapter()
        rv.scrollToPosition(0)
        // 顶部「当前选中」先显示这栏第一个频道
        updateFocusTitle(displayChannels.firstOrNull()?.name)

        // 遥控器进列表时把焦点放到第一张卡片上
        rv.post {
            val cur = currentFocus
            if (!playing && (cur == null || !cur.isShown)) {
                rv.layoutManager?.findViewByPosition(0)?.requestFocus()
            }
        }

        // 侧边栏最右列按右键：直接聚焦列表里的卡片。
        // 系统默认会把焦点先落到 RecyclerView 容器（没有视觉反馈），所以要按好几下才能进卡片。
        // 左列（CCTV / 其他）的右键留给宫格内的左右移动，不在这里拦截
        listOf(R.id.tabLocal, R.id.tabCartoon, R.id.tvMode).forEach { id ->
            findViewById<View>(id).setOnKeyListener { _, keyCode, ev ->
                if (ev.action == KeyEvent.ACTION_DOWN &&
                    keyCode == KeyEvent.KEYCODE_DPAD_RIGHT &&
                    displayChannels.isNotEmpty()
                ) {
                    val lm = rv.layoutManager as? GridLayoutManager
                    val target = lm?.findViewByPosition(0)
                        ?: lm?.findViewByPosition(lm.findFirstVisibleItemPosition())
                    target?.requestFocus()
                    true
                } else {
                    false
                }
            }
        }
    }

    // 当前选中的分类标签
    private fun currentTabId(): Int = when (tabIndex) {
        0 -> R.id.tabCctv
        1 -> R.id.tabLocal
        3 -> R.id.tabCartoon
        else -> R.id.tabOther
    }

    // 卡片上方那一行「当前选中：CCTV-1」，跟着遥控器焦点走
    private fun updateFocusTitle(name: CharSequence?) {
        val t = findViewById<TextView>(R.id.tvFocusTitle)
        t.text = if (name.isNullOrEmpty()) "当前选中：—" else "当前选中：$name"
    }

    // 两列网格：RecyclerView 只创建屏幕内的卡片，滑动时复用，不再一次性 inflate 几十张
    private inner class ChannelAdapter : RecyclerView.Adapter<ChannelAdapter.Holder>() {

        // 子控件引用在创建时就抓好，避免每次 bind 都 findViewById（滑动时的主要开销之一）
        inner class Holder(val card: View) : RecyclerView.ViewHolder(card) {
            val limitTag: TextView = card.findViewById(R.id.limitTag)
            val indexNo: TextView = card.findViewById(R.id.indexNo)
            val name: TextView = card.findViewById(R.id.name)
            val logo: ImageView = card.findViewById(R.id.logo)
            val badge: TextView = card.findViewById(R.id.badge)
        }

        override fun getItemCount(): Int = displayChannels.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            // 高度 340dp、左右 8dp / 上下 14dp 间距都写在 item_channel.xml 里，运行和 Studio 预览一致
            val card = layoutInflater.inflate(R.layout.item_channel, parent, false)
            val holder = Holder(card)
            // 焦点只改左上角角标颜色，卡片背景和台标颜色保持不变
            card.isFocusable = true
            card.isFocusableInTouchMode = false
            card.setOnFocusChangeListener { v, has ->
                holder.limitTag.setBackgroundResource(
                    if (has) R.drawable.bg_limit_tag_focus else R.drawable.bg_limit_tag
                )
                // 选中（焦点）时频道名变黑，和侧边栏选中的黑字一致
                holder.name.setTextColor(
                    if (has) 0xFF1A0F00.toInt() else 0xFFFFFFFF.toInt()
                )
                v.animate().scaleX(if (has) 1.04f else 1f)
                    .scaleY(if (has) 1.04f else 1f)
                    .setDuration(80).withLayer().start()
                if (has) {
                    updateFocusTitle(holder.name.text)
                    v.requestRectangleOnScreen(
                        android.graphics.Rect(0, 0, v.width, v.height), false
                    )
                }
            }
            // 点击 / 触摸监听只挂一次，按当前绑定位置取频道，避免每张卡片每次 bind 都新建 lambda
            card.setOnClickListener {
                val pos = holder.adapterPosition
                if (pos != RecyclerView.NO_POSITION && pos < displayChannels.size) {
                    play(displayChannels[pos])
                }
            }
            card.setOnTouchListener { v, e ->
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> v.alpha = 0.78f
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.alpha = 1f
                }
                false
            }
            // 第一列卡片按左键：直接回到当前分类标签，不用让系统在容器间瞎找
            card.setOnKeyListener { v, keyCode, ev ->
                if (ev.action == KeyEvent.ACTION_DOWN &&
                    keyCode == KeyEvent.KEYCODE_DPAD_LEFT &&
                    (v.parent as? RecyclerView)?.getChildAdapterPosition(v)
                        ?.let { it >= 0 && it % 2 == 0 } == true
                ) {
                    findViewById<View>(currentTabId())?.requestFocus()
                    true
                } else {
                    false
                }
            }
            return holder
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            bindCard(holder, displayChannels[position], position + 1)
        }
    }

    // 台标图：build.gradle.kts 会把 res/drawable/cctv 里的 图复制成 cctv_logo_xx.webp
    // resources.getIdentifier 内部要走一遍资源表查找，滑动时每张卡片都查一次会明显掉帧，这里按 slug 缓存
    private val logoResCache = HashMap<String, Int>()

    private fun logoRes(slug: String): Int {
        logoResCache[slug]?.let { return it }
        val name = when (slug) {
            "cctv4", "cctveurope", "cctvamerica" -> "cctv_logo_4"
            "cctv5plus" -> "cctv_logo_5plus"
            "cctvjilu" -> "cctv_logo_9"
            "cctvchild" -> "cctv_logo_14"
            "cctv4k" -> "cctv_logo_4k"
            "cctv8k" -> "cctv_logo_8k"
            "cgtn" -> "cgtn_logo"
            "cgtndoc" -> "cgtn_logo_doc"
            "cgtnru" -> "cgtn_logo_ru"
            "cgtnfr" -> "cgtn_logo_fr"
            "cgtnes" -> "cgtn_logo_es"
            "cgtnar" -> "cgtn_logo_ar"
            "fytheater" -> "cctv_logo_theater_fy"
            "firsttheater" -> "cctv_logo_theater_first"
            "oldtheater" -> "cctv_logo_theater_old"
            // cctv1 ~ cctv17 这类直接用编号
            else -> if (Regex("cctv\\d+").matches(slug))
                "cctv_logo_" + slug.removePrefix("cctv")
            else ""
        }
        val res = if (name.isEmpty()) 0
        else resources.getIdentifier(name, "drawable", packageName)
        logoResCache[slug] = res
        return res
    }

    // 把频道数据绑到一张（可能被复用的）卡片上；子控件引用直接用 Holder 里缓存的
    private fun bindCard(holder: ChannelAdapter.Holder, ch: Channel, no: Int) {
        val card = holder.card
        card.alpha = 1f
        holder.indexNo.text = no.toString()

        // 卡片背景固定为深色渐变底（item_channel.xml），不再用频道主题色铺满

        val badge = holder.badge
        val logoView = holder.logo
        val logo = logoRes(ch.slug)
        // tag 记下这张卡当前该显示的台标；异步解码回来时校验，避免卡片被复用后串图
        logoView.tag = logo
        if (logo != 0) {
            // 有台标图就用图替代文字徽标，白色底板由布局里的 bg_logo_tile 提供
            logoView.visibility = View.VISIBLE
            badge.visibility = View.GONE

            val key = logo.toString()
            val cached = logoCache.get(key)
            if (cached != null) {
                logoView.setImageBitmap(cached)
            } else {
                // 先清掉上一张卡片的图，等解码好再贴上来
                logoView.setImageDrawable(null)
                logoExecutor.execute {
                    // 先量尺寸再按目标高度降采样解码：台标原图普遍比显示区域大不少，
                    // 全尺寸解码既慢又占内存，滑动时连续解码会明显掉帧
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeResource(resources, logo, bounds)
                    val target = dp(300)
                    var sample = 1
                    while (bounds.outWidth / (sample * 2) >= target &&
                        bounds.outHeight / (sample * 2) >= target
                    ) {
                        sample *= 2
                    }
                    // inScaled=false：避免系统先按屏幕密度放大一次、ImageView 再放大一次，两次插值更糊
                    val opts = BitmapFactory.Options().apply {
                        inScaled = false
                        inSampleSize = sample
                    }
                    val bmp = BitmapFactory.decodeResource(resources, logo, opts)
                    if (bmp != null) main.post {
                        logoCache.put(key, bmp)
                        if (logoView.tag == logo) logoView.setImageBitmap(bmp)
                    }
                }
            }
        } else {
            badge.text = ch.badge ?: if (ch.name.startsWith("CGTN")) "CGTN" else "CCTV"
            badge.visibility = View.VISIBLE
            logoView.visibility = View.GONE
            logoView.setImageDrawable(null)
        }
        holder.name.text = ch.name
        // 复用的卡片可能带着上一张的状态，绑定时按当前焦点重置文字颜色
        holder.name.setTextColor(
            if (card.isFocused) 0xFF1A0F00.toInt() else 0xFFFFFFFF.toInt()
        )

        // 所有频道卡片左上角都挂「秒播」角标
        holder.limitTag.visibility = View.VISIBLE

        card.isClickable = true
        card.isFocusable = true
        card.tag = ch.slug
        // 点击 / 触摸 / 焦点监听都在 onCreateViewHolder 里挂好了，这里不再重复设置
    }

    // ---------------- 播放层内的切换入口 ----------------

    private fun buildPlayerControls() {
        // 顶栏：左「返回」、中间节目名、右「切换频道」。平时隐藏，点击画面才出现
        controlsBar = FrameLayout(this).apply {
            setPadding(dp(16), dp(14), dp(16), 0)
            visibility = View.GONE
            // 显示/隐藏时直接复用合成层，减少盖在视频上重绘的开销
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        backBtn = TextView(this).apply {
            text = "‹ 返回"
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(dp(18), 0, dp(18), 0)
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(0x73000000)
                setStroke(dp(1), 0x66FFFFFF)
            }
            alpha = 0.9f
            setOnClickListener { stopPlay() }
        }
        row.addView(
            backBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(48)
            )
        )

        // 中间弹性占位，把「切换频道」顶到右边
        row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))

        switchBtn = TextView(this).apply {
            text = "切换频道"
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(dp(20), 0, dp(20), 0)
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(0x73000000)
                setStroke(dp(1), 0x66FFFFFF)
            }
            alpha = 0.9f
            setOnClickListener { togglePicker() }
        }
        // 清晰度：只有浙江少儿有多码率，其他频道隐藏
        qualityBtn = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(dp(16), 0, dp(16), 0)
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(0x73000000)
                setStroke(dp(1), 0x66FFFFFF)
            }
            alpha = 0.9f
            visibility = View.GONE
            setOnClickListener { toggleQuality() }
        }
        row.addView(
            qualityBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(48)
            ).apply { rightMargin = dp(8) }
        )

        row.addView(
            switchBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(48)
            )
        )

        controlsBar.addView(row, FrameLayout.LayoutParams(-1, -2))

        // 遥控器：三个控件都能聚焦，OK 键触发；焦点到了会自动亮出控件
        attachTvFocus(backBtn, radiusDp = 24, scale = 1.06f)
        attachTvFocus(switchBtn, radiusDp = 24, scale = 1.06f)
        attachTvFocus(qualityBtn, radiusDp = 24, scale = 1.06f)

        playerLayer.addView(
            controlsBar,
            FrameLayout.LayoutParams(-1, -2).apply { gravity = Gravity.TOP }
        )

        // 加载背景：新闻演播室风格图，铺满并裁切
        loadingBg = ImageView(this).apply {
            setImageResource(R.drawable.splash)
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
            isClickable = false
            isFocusable = false
        }
        playerLayer.addView(loadingBg, FrameLayout.LayoutParams(-1, -1))

        // 加载提示：暗色遮罩 + 红色大字 + 下方轨道圆点动画
        loadingView = TextView(this).apply {
            text = "正在为您加载"
            setTextColor(0xFFFF2D2D.toInt())
            gravity = Gravity.CENTER
            maxLines = 1
            setTypeface(typeface, Typeface.BOLD)
            // setLetterSpacing 是 API 21 的方法
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                letterSpacing = 0.08f
            }
            setShadowLayer(dp(10).toFloat(), 0f, dp(3).toFloat(), 0xCC000000.toInt())
        }
        fitLoadingText(loadingView.text.toString())

        loaderAnim = CssLoaderView(this)

        loadingBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = android.graphics.drawable.ColorDrawable(0xA6000000.toInt())
            visibility = View.GONE
            // 吃掉所有点击，避免穿透到下面的 WebView 触发页面播放
            isClickable = true
            isFocusable = false
        }
        loadingBox.addView(loadingView, LinearLayout.LayoutParams(-2, -2))
        loadingBox.addView(
            loaderAnim,
            LinearLayout.LayoutParams(dp(64), dp(64)).apply { topMargin = dp(20) }
        )
        playerLayer.addView(loadingBox, FrameLayout.LayoutParams(-1, -1))

        // 顶栏中间的节目名，和返回/切换在同一条水平线上
        titleView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setShadowLayer(dp(6).toFloat(), 0f, dp(1).toFloat(), 0xB3000000.toInt())
            setPadding(dp(96), 0, dp(96), 0)
            visibility = View.GONE
            isClickable = false
            isFocusable = false
        }
        controlsBar.addView(
            titleView,
            FrameLayout.LayoutParams(-1, dp(48)).apply {
                gravity = Gravity.CENTER_HORIZONTAL or Gravity.CENTER_VERTICAL
            }
        )

        // 全屏频道面板：直接在这里换台，不退出播放层、不转竖屏
        pickerPanel = FrameLayout(this).apply {
            setBackgroundColor(0xF20B0B0F.toInt())
            visibility = View.GONE
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(20))
        }

        // 标题栏：左标题、右侧模式说明 + 取消
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            TextView(this).apply {
                text = "选择频道"
                setTextColor(Color.WHITE)
                textSize = 20f
                setTypeface(typeface, Typeface.BOLD)
            },
            LinearLayout.LayoutParams(0, -2, 1f)
        )

        // 「央视频模式 · N 个频道」
        pickerModeText = TextView(this).apply {
            setTextColor(0x8CFFFFFF.toInt())
            textSize = 12f
        }
        header.addView(
            pickerModeText,
            LinearLayout.LayoutParams(-2, -2).apply { setMargins(0, 0, dp(18), 0) }
        )

        header.addView(TextView(this).apply {
            text = "取消"
            setTextColor(0xFFDDDDDD.toInt())
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(8), dp(20), dp(8))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(0x26FFFFFF)
                setStroke(dp(1), 0x40FFFFFF)
            }
            setOnClickListener { pickerPanel.visibility = View.GONE }
        })
        container.addView(header)

        // 频道列表，每次打开面板时重建（保证「播放中」标记是最新的）
        pickerGrid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        pickerScroll = ScrollView(this).apply {
            addView(pickerGrid, FrameLayout.LayoutParams(-1, -2))
        }
        val scroll = pickerScroll
        container.addView(
            scroll,
            LinearLayout.LayoutParams(-1, 0, 1f).apply { setMargins(0, dp(14), 0, 0) }
        )

        pickerPanel.addView(container, FrameLayout.LayoutParams(-1, -1))
        playerLayer.addView(pickerPanel, FrameLayout.LayoutParams(-1, -1))
    }

    private fun togglePicker() {
        if (!::pickerPanel.isInitialized) return
        if (pickerPanel.visibility == View.VISIBLE) {
            pickerPanel.visibility = View.GONE
            setControlsVisible(true)
            if (::switchBtn.isInitialized) switchBtn.requestFocus()
        } else {
            rebuildPicker()
            pickerPanel.visibility = View.VISIBLE
            setControlsVisible(false)
            centerSelectedIfNeeded()
        }
    }

    // 当前频道在列表第 6 个及以后（CCTV 和地方频道都算）：打开面板时滚到列表中间
    private fun centerSelectedIfNeeded() {
        val ch = currentChannel ?: return
        val idx = displayChannels.indexOf(ch)
        if (idx <= 5 || !::pickerScroll.isInitialized) return
        pickerScroll.post {
            val rowH = dp(59)   // 58dp 行高 + 1dp 分隔线
            val target = idx * rowH + dp(58) / 2 - pickerScroll.height / 2
            pickerScroll.smoothScrollTo(0, target.coerceAtLeast(0))
        }
    }

    // 控件自动隐藏
    private val hideControlsTask = Runnable { setControlsVisible(false) }

    private fun setControlsVisible(show: Boolean) {
        if (!::controlsBar.isInitialized) return
        controlsBar.removeCallbacks(hideControlsTask)
        val visible = show && playing
        controlsBar.visibility = if (visible) View.VISIBLE else View.GONE
        // 控件收起时把焦点交还播放层，否则焦点留在隐藏按钮上，遥控器按键全被吞掉
        if (!visible && (backBtn.hasFocus() || switchBtn.hasFocus() || qualityBtn.hasFocus())) {
            controlsBar.clearFocus()
            playerLayer.requestFocus()
        }
        // 节目名跟着顶栏一起显示/隐藏
        if (::titleView.isInitialized) {
            if (visible) {
                updateTitleText()
                titleView.visibility = View.VISIBLE
            } else {
                titleView.visibility = View.GONE
            }
        }
        if (visible) controlsBar.postDelayed(hideControlsTask, 3500)
    }

    // 点一下画面：显示/隐藏顶栏控件；点控件本身不触发
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (playing && ::pickerPanel.isInitialized && pickerPanel.visibility != View.VISIBLE &&
            (!::loadingBox.isInitialized || loadingBox.visibility != View.VISIBLE)
        ) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                    downTime = System.currentTimeMillis()
                }
                MotionEvent.ACTION_UP -> {
                    val moved = kotlin.math.abs(ev.x - downX) > dp(16) ||
                            kotlin.math.abs(ev.y - downY) > dp(16)
                    val quick = System.currentTimeMillis() - downTime < 300
                    if (!moved && quick && !isInsideControls(ev)) {
                        setControlsVisible(controlsBar.visibility != View.VISIBLE)
                    }
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    // 遥控器焦点：进播放页时从列表收回来，避免按键落在被遮住的卡片上
    private fun enterPlayerFocus() {
        currentFocus?.clearFocus()
        playerLayer.requestFocus()
    }

    // 遥控器：播放中按任意方向键 / OK，先亮出顶栏并聚焦「返回」，再左右切换控件
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (playing && event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_MENU -> {
                    val pickerShown = ::pickerPanel.isInitialized &&
                            pickerPanel.visibility == View.VISIBLE
                    if (!pickerShown) {
                        val controlsShown = ::controlsBar.isInitialized &&
                                controlsBar.visibility == View.VISIBLE
                        val focusOnControl = ::backBtn.isInitialized &&
                                (backBtn.hasFocus() || switchBtn.hasFocus() || qualityBtn.hasFocus())
                        if (!controlsShown || !focusOnControl) {
                            setControlsVisible(true)
                            if (::backBtn.isInitialized) backBtn.requestFocus()
                            return true
                        }
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun isInsideControls(ev: MotionEvent): Boolean {
        if (!::controlsBar.isInitialized || controlsBar.visibility != View.VISIBLE) {
            return false
        }
        val r = android.graphics.Rect()
        controlsBar.getGlobalVisibleRect(r)
        return r.contains(ev.x.toInt(), ev.y.toInt())
    }

    /**
     * 加载提示字号：约为页面高度的 30%，同时按文字长度收窄，保证一行放得下。
     */
    private fun fitLoadingText(t: String) {
        if (!::loadingView.isInitialized) return
        val dm = resources.displayMetrics
        val byHeight = dm.heightPixels * 0.30f
        // 中文字符按 1 个字宽、英文数字按 0.55 个字宽估算，避免长文案被压得过小
        var units = 0f
        for (c in t) units += if (c.code < 0x2E80) 0.55f else 1f
        val byWidth = dm.widthPixels * 0.94f / units.coerceAtLeast(1f)
        val px = kotlin.math.min(byHeight, byWidth)
        loadingView.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, px)
    }

    // 加载文案：直接带上频道名，例如「正在为您加载 CCTV-1 3秒」
    private fun loadingText(sec: Int? = null): String {
        val ch = currentChannel
        // 自动重试时明确提示第几次，避免一直「加载中」让人以为卡死
        val base = if (retryStage > 0) {
            "正在重试第" + when (retryStage) {
                1 -> "一"
                2 -> "二"
                else -> retryStage.toString()
            } + "次"
        } else {
            val name = ch?.name?.takeIf { it.isNotBlank() }
            if (name != null) "正在为您加载 $name" else "正在为您加载"
        }
        return if (sec == null) base else "$base ${sec}秒"
    }

    private fun showLoading() {
        if (!::loadingBox.isInitialized) return
        loadingBox.animate().cancel()
        if (::loadingBg.isInitialized) {
            val isLocal = currentChannel?.slug?.startsWith("sat_") == true
            loadingBg.setImageResource(
                if (isLocal) R.drawable.loading_bg_ws else R.drawable.splash
            )
            loadingBg.visibility = View.VISIBLE
        }
        loadingBox.alpha = 1f
        loadingBox.visibility = View.VISIBLE
        // 一出现就带秒数，不显示没有秒的版本
        loadingSec = 1
        loadingView.text = loadingText(loadingSec)
        fitLoadingText(loadingView.text.toString())
        loadingBox.removeCallbacks(loadingTick)
        loadingBox.postDelayed(loadingTick, 1000)
    }

    private fun hideLoading() {
        if (!::loadingBox.isInitialized) return
        loadingBox.animate().cancel()
        loadingBox.removeCallbacks(loadingTick)
        loadingBox.visibility = View.GONE
        if (::loadingBg.isInitialized) loadingBg.visibility = View.GONE
    }

    // 顶栏中间文字：有节目名显示节目名，没有（如央视频页）显示清晰度
    private var progName: String? = null
    private var quality: String? = null
    // 上次画到标题栏的文字：一样就不再重设，避免每次点屏幕都重绘标题
    private var titleLabel: String? = null

    private fun updateTitleText() {
        if (!::titleView.isInitialized) return
        val prog = progName?.takeIf { it.isNotBlank() }
        // 走央视频的频道页面没有节目单，改显示清晰度；央视网源照旧显示节目名
        val label = when {
            currentChannel?.stream != null || currentChannel?.iqiluCid != null ||
                currentChannel?.mgtvCid != null ||
                currentChannel?.pageUrl != null -> currentChannel?.name ?: "直播中"
            yspActive(currentChannel) -> "清晰度：${quality ?: "—"}"
            else -> "当前节目：${prog ?: "—"}"
        }
        if (label == titleLabel) return
        titleLabel = label
        val s = SpannableString("● $label")
        // 绿点
        s.setSpan(ForegroundColorSpan(GREEN), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        titleView.text = s
    }

    // ---- 浙江少儿清晰度切换 ----
    private fun cztvQuality(): String {
        cztvQuality?.let { return it }
        val sp = getSharedPreferences(PREF, MODE_PRIVATE)
        // 实测 1080P 只有 2.2Mbps、720P 有 1.35Mbps，1080P 每像素码率更低，
        // 频道源本身也不是 1080P，放大后反而糊，所以默认用 720P
        val q = sp.getString(KEY_CZTV_QUALITY, "720P") ?: "720P"
        cztvQuality = q
        return q
    }

    // 切换按钮只在有多码率的频道显示，同时把标题让出位置，避免压到按钮
    private fun updateQualityBtn() {
        if (!::qualityBtn.isInitialized) return
        val show = currentChannel?.slug == "other_cztv108"
        qualityBtn.visibility = if (show) View.VISIBLE else View.GONE
        if (show) qualityBtn.text = cztvQuality()
        if (::titleView.isInitialized) {
            titleView.setPadding(dp(96), 0, if (show) dp(185) else dp(96), 0)
        }
    }

    private fun toggleQuality() {
        val ch = currentChannel ?: return
        if (ch.slug != "other_cztv108" || !playing) return
        val next = if (cztvQuality() == "1080P") "720P" else "1080P"
        getSharedPreferences(PREF, MODE_PRIVATE).edit()
            .putString(KEY_CZTV_QUALITY, next).apply()
        cztvQuality = next
        updateQualityBtn()
        Log.i("CCTV_SW", "cztv quality -> $next")
        // 同一频道重新取地址会被连点去重挡住，这里先清掉
        lastStreamSlug = null
        streamRetries = 0
        streamMode = true
        showLoading()
        playStream(ch)
    }

    // 读 video 实际分辨率，换算成清晰度档位
    private val resTask = object : Runnable {
        override fun run() {
            val w = web ?: return
            if (!playing) return
            evalJs(w, RES_JS) { r ->
                val q = decodeJsString(r)
                if (!q.isNullOrBlank() && q != quality) {
                    quality = q
                    Log.i("CCTV_YSP", "quality=$q")
                    if (controlsBar.visibility == View.VISIBLE) updateTitleText()
                }
            }
        }
    }

    // 从页面节目单里取当前正在播的节目名
    private var progTries = 0
    private val progTask = object : Runnable {
        override fun run() {
            val w = web ?: return
            if (!playing) return
            evalJs(w, PROG_JS) { r ->
                val name = decodeJsString(r)
                if (!name.isNullOrBlank() && playing) {
                    progName = name
                    // 控件正在显示时同步刷新中间文字
                    if (controlsBar.visibility == View.VISIBLE) {
                        updateTitleText()
                    }
                    // 频道面板开着时，把当前频道的节目名补上
                    if (::pickerPanel.isInitialized &&
                        pickerPanel.visibility == View.VISIBLE
                    ) {
                        rebuildPicker()
                    }
                } else if (progTries < 8) {
                    progTries++
                    w.postDelayed(this, 700)
                }
            }
        }
    }

    private fun decodeJsString(r: String?): String? {
        if (r.isNullOrBlank() || r == "null") return null
        return r.removeSurrounding("\"")
            .replace("\\\"", "\"")
            .replace("\\n", " ")
            .replace("\\\\", "\\")
            .trim()
    }

    // 保留换行的解码，给结构树用
    private fun decodeJsRaw(r: String?): String? {
        if (r.isNullOrBlank() || r == "null") return null
        return JS_ESC.replace(r.removeSurrounding("\"")) { m ->
            when (m.groupValues[1]) {
                "n" -> "\n"
                "t" -> "\t"
                "r" -> ""
                else -> m.groupValues[1]
            }
        }.trim()
    }

    private fun hideTitle() {
        if (!::titleView.isInitialized) return
        titleView.animate().cancel()
        titleView.visibility = View.GONE
    }

    // 每秒刷新「正在加载 CCTV 中 Ns」
    private val loadingTick = object : Runnable {
        override fun run() {
            if (!::loadingBox.isInitialized || loadingBox.visibility != View.VISIBLE) return
            loadingSec++
            loadingView.text = loadingText(loadingSec)
            fitLoadingText(loadingView.text.toString())
            loadingBox.postDelayed(this, 1000)
        }
    }

    private fun rebuildPicker() {
        if (!::pickerGrid.isInitialized) return
        pickerGrid.removeAllViews()

        if (::pickerModeText.isInitialized) {
            val mode = when {
                tabIndex == 1 -> "地方频道"
                tabIndex == 2 -> "其他"
                tabIndex == 3 -> "动画片"
                useYsp -> "央视频模式"
                else -> "央视网模式"
            }
            pickerModeText.text = "$mode · ${displayChannels.size} 个频道"
        }

        // 列表形式：一行一个频道，行间细分隔线
        val list = displayChannels
        var selectedRow: View? = null
        var firstRow: View? = null
        list.forEachIndexed { index, ch ->
            val row = buildPickerRow(ch, index + 1)
            if (firstRow == null) firstRow = row
            if (currentChannel?.slug == ch.slug) selectedRow = row
            pickerGrid.addView(row, LinearLayout.LayoutParams(-1, dp(58)))
            if (index != list.lastIndex) {
                pickerGrid.addView(
                    View(this).apply { setBackgroundColor(0x14FFFFFF) },
                    LinearLayout.LayoutParams(-1, dp(1)).apply {
                        setMargins(dp(18), 0, dp(18), 0)
                    }
                )
            }
        }

        // 遥控器：打开面板时焦点落在当前频道（没有就第一行）
        val startRow = selectedRow ?: firstRow
        startRow?.post { startRow.requestFocus() }
    }

    private fun buildPickerRow(ch: Channel, no: Int): View {
        val selected = currentChannel?.slug == ch.slug
        val row = FrameLayout(this)
        if (selected) {
            row.background = android.graphics.drawable.ColorDrawable(0x1F22C55E)
        }

        // 选中：左侧绿色指示条
        if (selected) {
            row.addView(
                View(this).apply { setBackgroundColor(GREEN) },
                FrameLayout.LayoutParams(dp(3), -1).apply {
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                }
            )
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), 0, dp(18), 0)
        }

        // 序号：在色点圆圈前面
        content.addView(
            TextView(this).apply {
                text = no.toString()
                setTextColor(if (selected) GREEN else 0x66FFFFFF.toInt())
                textSize = 13f
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                setTypeface(typeface, Typeface.BOLD)
                isClickable = false
                isFocusable = false
            },
            LinearLayout.LayoutParams(dp(26), -1).apply { setMargins(0, 0, dp(10), 0) }
        )

        // 频道色点
        content.addView(
            View(this).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(ch.colorTop)
                }
            },
            LinearLayout.LayoutParams(dp(8), dp(8)).apply { setMargins(0, 0, dp(12), 0) }
        )

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(TextView(this).apply {
            text = ch.name
            setTextColor(if (selected) GREEN else Color.WHITE)
            textSize = 15f
            setTypeface(typeface, if (selected) Typeface.BOLD else Typeface.NORMAL)
        })
        col.addView(TextView(this).apply {
            val p = progName
            val showProg = selected && !p.isNullOrBlank()
            text = if (showProg) "当前节目：$p" else ch.sub
            setTextColor(if (showProg) 0x99FFFFFF.toInt() else 0x80FFFFFF.toInt())
            textSize = 11f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        content.addView(col, LinearLayout.LayoutParams(0, -2, 1f))

        // 右侧状态：纯展示，不接收点击（点击交给整行处理）
        content.addView(TextView(this).apply {
            if (selected) {
                text = "● 播放中"
                setTextColor(GREEN)
                textSize = 12f
            } else {
                text = "切换"
                setTextColor(0x66FFFFFF.toInt())
                textSize = 12f
            }
            isClickable = false
            isFocusable = false
            isLongClickable = false
        })

        row.addView(content, FrameLayout.LayoutParams(-1, -1))
        row.setOnClickListener {
            pickerPanel.visibility = View.GONE
            // 当前正在播放的频道不再重复加载
            if (selected) {
                if (::switchBtn.isInitialized) switchBtn.requestFocus()
                return@setOnClickListener
            }
            play(ch)
        }
        // 遥控器：上下切换频道行，OK 键换台
        attachTvFocus(row, radiusDp = 8, scale = 1f)
        return row
    }

    // ---------------- 播放 ----------------

    // 直链 / 需要现取地址的频道：交给 ExoPlayer，不走 WebView
    private fun isStreamChannel(ch: Channel): Boolean =
        ch.stream != null || ch.iqiluCid != null || ch.mgtvCid != null ||
                ch.slug == "other_jxtv6" || ch.slug.startsWith("other_gdtv") ||
                ch.slug == "other_cztv108" || ch.slug == "other_nmtv2318" ||
                ch.slug == "other_fjtv_sepd" || ch.slug.startsWith("other_kk")

    /** 当前分栏里能交给原生播放页的频道（上下换台列表） */
    private fun canPlayNative(ch: Channel): Boolean =
        ch.slug == "cctv16" ||
            (ch.slug.startsWith("sat_") && !ch.pid.isNullOrBlank()) ||
            LocalHlsServer.supports(ch.slug) ||
            OtherStreamResolver.supports(ch.slug)

    /** 换台时该频道需要的央视频 pid；普通 CCTV 直连频道传空 */
    private fun switchPidOf(ch: Channel): String = when {
        ch.slug == "cctv16" -> YSP_PIDS[ch.slug] ?: ""
        ch.slug.startsWith("sat_") -> ch.pid ?: ""
        else -> ""
    }

    /** 启动原生播放页，并带上换台用的频道列表与分类，供播放页内上下换台 */
    private fun startNative(ch: Channel, pid: String?, clearTask: Boolean = false) {
        val simple = isSimpleMode()
        // 简洁模式没有首页，换台列表要给全部分栏的频道并按分类分组；
        // 原生模式沿用当前分栏，保持原来的上下换台范围
        val grouped: List<Pair<String, List<Channel>>> = if (simple) {
            listOf(
                "CCTV" to channels,
                "地方频道" to localChannels,
                "其他" to otherChannels,
                "动画片" to cartoonChannels
            )
        } else {
            listOf("" to displayChannels)
        }
        val list = ArrayList<Channel>()
        val groupOf = ArrayList<Int>()
        grouped.forEachIndexed { gi, pair ->
            pair.second.filter { canPlayNative(it) }.forEach {
                list.add(it)
                groupOf.add(gi)
            }
        }
        val idx = list.indexOfFirst { it.slug == ch.slug }.coerceAtLeast(0)
        val it = Intent(this, NativeLiveActivity::class.java)
            .putExtra(NativeLiveActivity.EXTRA_CHANNEL, ch.slug)
            .putExtra(NativeLiveActivity.EXTRA_NAME, ch.name)
            .putExtra(NativeLiveActivity.EXTRA_CLICK_AT, System.currentTimeMillis())
            .putExtra(NativeLiveActivity.EXTRA_SWITCH_SLUGS, list.map { c -> c.slug }.toTypedArray())
            .putExtra(NativeLiveActivity.EXTRA_SWITCH_NAMES, list.map { c -> c.name }.toTypedArray())
            .putExtra(NativeLiveActivity.EXTRA_SWITCH_PIDS, list.map { c -> switchPidOf(c) }.toTypedArray())
            .putExtra(NativeLiveActivity.EXTRA_SWITCH_GROUP_OF, groupOf.toIntArray())
            .putExtra(
                NativeLiveActivity.EXTRA_SWITCH_GROUP_NAMES,
                if (simple) grouped.map { p -> p.first }.toTypedArray() else emptyArray()
            )
            .putExtra(NativeLiveActivity.EXTRA_SWITCH_INDEX, idx)
        if (!pid.isNullOrBlank()) it.putExtra(NativeLiveActivity.EXTRA_YSP_PID, pid)
        // 简洁模式：整个任务只留播放页，避免反复从桌面进入时叠加多个实例
        if (clearTask) it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        startActivity(it)
    }

    // ---------------- 界面模式 ----------------

    private fun isSimpleMode(): Boolean =
        getSharedPreferences(PREF, MODE_PRIVATE)
            .getString(KEY_UI_MODE, MODE_NORMAL) == MODE_SIMPLE

    /**
     * 简洁模式：不进首页，直接进 CCTV-1 原生播放页；
     * 首页随即关闭，返回键直接回到桌面。播放页按 OK 出左侧换台导航。
     */
    private fun enterSimpleMode() {
        // 接着上次成功播出的频道；没有记录或记的台已失效时回到 CCTV-1
        val saved = getSharedPreferences(PREF, MODE_PRIVATE)
            .getString(NativeLiveActivity.KEY_LAST_CHANNEL, null)
        val all = channels + localChannels + otherChannels + cartoonChannels
        val ch = all.firstOrNull { it.slug == saved && canPlayNative(it) }
            ?: channels.firstOrNull { it.slug == "cctv1" }
        if (ch == null) {
            finish()
            return
        }
        // 换台列表固定从 CCTV 分栏取
        tabIndex = 0
        displayCache = null
        SplashActivity.dismissIfShowing()
        startNative(ch, switchPidOf(ch).ifEmpty { null }, clearTask = true)
        finish()
    }

    private fun showModeDialog() {
        val prefs = getSharedPreferences(PREF, MODE_PRIVATE)
        val simple = prefs.getString(KEY_UI_MODE, MODE_NORMAL) == MODE_SIMPLE
        val items = arrayOf(
            "原生模式（先用首页频道列表）",
            "简洁模式（打开直接看 CCTV-1）"
        )
        AlertDialog.Builder(this)
            .setTitle("界面模式")
            .setSingleChoiceItems(items, if (simple) 1 else 0) { dialog, which ->
                dialog.dismiss()
                val mode = if (which == 1) MODE_SIMPLE else MODE_NORMAL
                prefs.edit().putString(KEY_UI_MODE, mode).apply()
                if (mode == MODE_SIMPLE) enterSimpleMode()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun play(ch: Channel) {
        // 换台时先拆掉上一次的取流页面
        destroyHarvest()
        // 正式播放接管页面，预加载状态结束
        warmSlug = null
        // 播其他频道时停掉 CCTV-16 的后台预热，避免解密线程抢 CPU 拖慢当前频道
        if (ch.slug != "cctv16") YspPrewarm.shutdown()
        // 同理：不再播 CCTV-1 时把它的预热实例停掉，省带宽和 CPU
        if (ch.slug != "cctv1") ChannelPrewarm.shutdown()

        // CCTV-16：官方 AV1 解不了，改走央视频 H.264 + wasm 解密
        if (ch.slug == "cctv16") {
            if (playing) stopPlay()
            val pid = ch.pid ?: YSP_PIDS["cctv16"]
            if (pid.isNullOrBlank()) {
                Log.w("CCTV_NATIVE", "CCTV-16 缺少 pid，无法取流")
            } else {
                Log.i("CCTV_NATIVE", "点击 ${ch.name}(${ch.slug}) -> 央视频原生播放 pid=$pid")
                startNative(ch, pid)
                return
            }
        }
        // 各大卫视：与 CCTV-16 同一套央视频原生链路（App 内解密 + ExoPlayer），不再走网页
        val satPid = ch.pid
        if (ch.slug.startsWith("sat_") && !satPid.isNullOrBlank()) {
            if (playing) stopPlay()
            Log.i("CCTV_NATIVE", "点击 ${ch.name}(${ch.slug}) -> 央视频原生播放 pid=$satPid")
            startNative(ch, satPid)
            return
        }
        // 已确认可走「App 内解密 + 原生播放」的频道（这台电视的 Crosswalk MSE 播不了 H.264）
        if (LocalHlsServer.supports(ch.slug)) {
            if (playing) stopPlay()
            val clickAt = System.currentTimeMillis()
            Log.i("CCTV_NATIVE", "点击 ${ch.name}(${ch.slug}) -> 原生播放 点击时刻=$clickAt")
            startNative(ch, null)
            return
        }
        // 山东少儿（齐鲁网）/ 金鹰卡通（芒果 TV）：同样改走原生播放页，
        // 由播放页现取带签名的 m3u8 再交给本地代理，和 CCTV 一套链路
        if (OtherStreamResolver.supports(ch.slug)) {
            if (playing) stopPlay()
            Log.i("CCTV_NATIVE", "点击 ${ch.name}(${ch.slug}) -> 原生直链播放")
            startNative(ch, null)
            return
        }
        // 「其他」分栏的直链直播流走原生播放器；江西少儿由 App 重放鉴权后交给 ExoPlayer；
        // 广东台（荔枝网）、东方卫视（看看新闻）由隐藏 WebView 打开官方页面抓取 m3u8 地址
        if (isStreamChannel(ch)) {
            playStream(ch)
            return
        }

        // 从直链流切回央视/卫视：停掉 ExoPlayer
        streamMode = false
        streamReady = true
        stopExo()

        val w = web ?: createWeb()?.also { web = it } ?: return

        // 关键：stopPlay() 里调用过 onPause()，会暂停 WebView 的 JS 定时器。
        // 换频道分支以前没有 onResume()，页面加载完但播放器脚本不跑，视频永远不出画，
        // 必须返回列表再进一次（走恢复分支）才能播。这里统一恢复。
        w.onShow()

        currentChannel = ch
        playing = true
        quality = null
        retryStage = 0
        hideTitle()
        updateQualityBtn()
        if (::pickerPanel.isInitialized) pickerPanel.visibility = View.GONE
        playerLayer.visibility = View.VISIBLE
        enterPlayerFocus()
        // 进入时短暂亮出控件，随后自动隐藏
        setControlsVisible(true)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        enterImmersive()

        val target = urlOf(ch)
        Log.i("CCTV_SW", "play ${ch.name} url=$target")
        injectJs = if (ch.clickText != null) INJECT_JS + clickTextJs(ch.clickText) else INJECT_JS

        if (loadedUrl == target && !w.url.isNullOrBlank()) {
            // 同一个频道，页面还在，直接恢复，不重新加载
            awaitingPage = false
            hideLoading()
            w.visibility = View.VISIBLE
            // 回到同一频道时重新取一次节目名
            progTries = 0
            w.removeCallbacks(progTask)
            w.postDelayed(progTask, 300)
            evalJs(w, injectJs)
            evalJs(w, PLAY_JS)
            w.removeCallbacks(resTask)
            w.postDelayed(resTask, 600)
        } else {
            // 首次进入 / 换频道：停掉旧播放，直接导航到新地址。
            // 不再绕 about:blank（会多一次完整导航 + 定时兜底等待，白白多花近 1 秒）。
            loadedUrl = target
            awaitingPage = true
            showLoading()
            evalJs(w, PAUSE_JS)
            w.stopLoading()
            w.removeCallbacks(dumpTask)
            w.visibility = View.INVISIBLE
            // 央视频是电脑版页面，必须用桌面 UA（移动 UA 会被重定向到 m 站）；
            // 固定走央视频的频道（CCTV-3）也一样；广电页面用移动 UA 走 m 站更轻
            // 央视移动页会提示「请使用电脑端或央视影音客户端观看」：
            // 央视网页源统一伪装桌面 Chrome UA，骗过页面的客户端检测
            w.settings.userAgentString = when {
                ch.pageUrl != null -> if (ch.pageDesktop) DESKTOP_UA else VIVO_UA
                else -> DESKTOP_UA
            }
            Log.i("CCTV_SW", "ua=${w.settings.userAgentString.take(40)}")
            // 需要登录态的页面（如北京时间）：加载前把 cookie 写进 WebView
            // 卡酷的 usid / lf 可在设置页修改，没设置就用内置默认值
            val ck = if (ch.slug == KAKU_SLUG) {
                val sp = getSharedPreferences(PREF, MODE_PRIVATE)
                val u = sp.getString(KEY_KAKU_USID, null)?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: KAKU_DEFAULT_USID
                val lf = sp.getString(KEY_KAKU_LF, null)?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: KAKU_DEFAULT_LF
                "usid=$u; lf=$lf"
            } else ch.cookie
            ck?.let { c ->
                val cm = XWalkCookieManager()
                cm.setAcceptCookie(true)
                // 必须一条一条写：整个字符串塞进 setCookie 只会当成一个 cookie
                // 再补一份 .btime.com 域 cookie，页面里 api./user. 子域的登录校验才带得上
                c.split(';').map { it.trim() }.filter { it.contains('=') }.forEach {
                    cm.setCookie(target, it)
                    cm.setCookie(target, "$it; path=/; domain=.btime.com")
                }
                cm.flushCookieStore()
                val hasUsid = cm.getCookie(target)?.contains("usid=") == true
                Log.i("CCTV_SW", "cookie set, usid=$hasUsid")
            }
            w.loadUrl(target)
        }

        startReadyCheck()
        w.removeCallbacks(injectLoop)
        w.postDelayed(injectLoop, 250)
    }
    // 页面里有频道列表（如北京时间右侧「卡酷少儿」），裁剪后点不到，注入脚本自动点一次
    private fun clickTextJs(text: String): String {
        val safe = text.replace("\\", "").replace("'", "")
        return """
        ;(function () {
          if (window.__opClickedText) return 'ok';
          var t = '$safe';
          var els = document.querySelectorAll('div,li,a,span,p');
          var best = null;
          for (var i = 0; i < els.length; i++) {
            var e = els[i];
            if ((e.textContent || '').trim() !== t) continue;
            if (!e.childElementCount) { best = e; break; }
            if (!best) best = e;
          }
          if (!best) return 'none';
          window.__opClickedText = 1;
          var el = best.closest('li,a,button,[role=tab]') || best.parentElement || best;
          // 只派发一次 click：再补 el.click() 相当于点了两下，
          // 有的 Vue 页面会连续重建两次播放器，旧的被 dispose 后还收到事件就报错
          ['mousedown', 'mouseup', 'click'].forEach(function (n) {
            try {
              el.dispatchEvent(new MouseEvent(n, { bubbles: true, cancelable: true, view: window }));
            } catch (err) {}
          });
          console.log('CLICK_TEXT ' + t);
          return 'clicked';
        })();
        """
    }

    // ---- 「其他」分栏的直链流：ExoPlayer 播放 ----
    // 与央视/卫视的 WebView 播放彻底分开：ExoPlayer 自己拉流、自己解码，
    // 不依赖 WebView 的网络栈（hls.js 方案会出现整批请求突然秒失败的问题）。
    private var exo: ExoPlayer? = null
    private var playerView: PlayerView? = null
    private val main = Handler(Looper.getMainLooper())

    private fun ensurePlayerView(): PlayerView {
        playerView?.let { return it }
        val pv = PlayerView(this)
        pv.useController = false
        pv.setBackgroundColor(Color.BLACK)
        pv.visibility = View.GONE
        playerLayer.addView(pv, 0, FrameLayout.LayoutParams(-1, -1))
        playerView = pv
        return pv
    }

    private fun ensureExo(): ExoPlayer {
        exo?.let { return it }
        val p = ExoPlayer.Builder(this).build()
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (!playing || !streamMode) return
                when (state) {
                    Player.STATE_READY -> {
                        if (!streamReady) {
                            streamReady = true
                            hideLoading()
                            hideTitle()
                            Log.i("CCTV_SW", "stream playing: ${currentChannel?.name}")
                        }
                    }
                    Player.STATE_ENDED -> retryOrStop(currentChannel, "ended")
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.w("CCTV_SW", "exo error: ${error.errorCodeName} ${error.message}")
                retryOrStop(currentChannel, error.errorCodeName)
            }
        })
        exo = p
        return p
    }

    // 偶发失败（CDN 抽风、签名失效）：重取地址再试，最多两次；仍失败才提示
    private fun retryOrStop(ch: Channel?, reason: String) {
        if (!playing) return
        if (ch != null && streamRetries < 2) {
            streamRetries++
            retryStage = streamRetries
            Log.w("CCTV_SW", "stream retry #$streamRetries ${ch.name} ($reason)")
            lastStreamSlug = null  // 自动重试不受连点去重限制
            if (streamRetries >= 2) {
                // 连续失败：重建播放器，丢掉可能卡住的数据源
                exo?.release()
                exo = null
                playerView?.player = null
            }
            main.postDelayed({
                if (playing && currentChannel === ch) {
                    if (ch.slug == "other_jxtv6") {
                        // 江西少儿：重新签一次 token
                        streamMode = true
                        playStream(ch)
                    } else if (ch.slug.startsWith("other_gdtv")) {
                        // 嘉佳卡通 / 广东少儿：t_token 十来分钟就过期，重新开页面抓一次
                        streamMode = true
                        playStream(ch)
                    } else if (ch.slug.startsWith("other_kk")) {
                        // 东方卫视 / 哈哈炫动：token 绑 UA 且到节目结束失效，重新开页面抓一次
                        streamMode = true
                        playStream(ch)
                    } else if (ch.slug == "other_fjtv_sepd") {
                        // 福建少儿：第一次重新签一次；仍失败就回落到官方网页播放
                        if (streamRetries == 1) {
                            streamMode = true
                            playStream(ch)
                        } else {
                            play(ch.copy(stream = null))
                        }
                    } else if (streamMode) {
                        playStream(ch)
                    }
                }
            }, if (streamRetries == 1) 1000L else 2000L)
        } else {
            hideLoading()
            toast("这条直播流暂时无法播放")
            stopPlay()
        }
    }

    // 25 秒还没出画：视为失败，走重试
    private val streamWatchdog = object : Runnable {
        override fun run() {
            if (!playing || !streamMode || streamReady) return
            Log.w("CCTV_SW", "stream timeout: ${currentChannel?.name}")
            retryOrStop(currentChannel, "timeout")
        }
    }

    // ---- 需要“借官方页面取地址”的频道 ----
    // 广东台：接口签名是 wasm 生成的，App 内没法复算；t_token 还只有十来分钟有效期。
    // 东方卫视（看看新闻）：接口要 kapi 签名，播放地址是加密的 live_address，播放器自己解。
    // 共同做法：开一个不可见 WebView 打开官方页面，页面自己完成签名/解密并发出 m3u8 请求，
    // 拦住这条请求就销毁 WebView，把地址交给 ExoPlayer。
    // 注意：看看新闻的 token 绑定了 UA（ua_hash），所以这里的 UA 必须和 ExoPlayer 的完全一致。
    private var harvestWeb: XWalkView? = null

    private fun harvestPage(ch: Channel, page: String, host: String, label: String) {
        destroyHarvest()
        val wv = XWalkView(this, this)
        wv.setBackgroundColor(Color.TRANSPARENT)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            userAgentString = DESKTOP_UA
            // 只要地址，不要图片；允许自动播是为了让播放器一定去请求 m3u8，
            // 声音在上面的页面脚本里被静音掉了
            blockNetworkImage = true
            mediaPlaybackRequiresUserGesture = false
            cacheMode = XWalkSettings.LOAD_DEFAULT
        }
        // 尽早改掉 play()：页面播放器一创建就是静音的，抓到地址前不会突然出声
        val muteJs = "(function(){if(window.__gdMuted)return;window.__gdMuted=1;" +
                "var p=HTMLMediaElement.prototype.play;" +
                "HTMLMediaElement.prototype.play=function(){try{this.muted=true}catch(e){}" +
                "return p.apply(this,arguments)}})();"
        wv.setResourceClient(object : XWalkResourceClient(wv) {
            override fun onLoadStarted(view: XWalkView?, url: String?) {
                evalJs(view, muteJs)
            }

            override fun shouldInterceptLoadRequest(
                view: XWalkView?, url: String?
            ): android.webkit.WebResourceResponse? {
                val u = url ?: return null
                if (u.contains(host) && u.contains(".m3u8")) {
                    Log.i("CCTV_SW", "$label m3u8 caught ${u.take(100)}")
                    main.post {
                        if (!playing || !streamMode || currentChannel !== ch) return@post
                        destroyHarvest()
                        startStreamPlayback(ch, u)
                    }
                }
                return null
            }
        })
        harvestWeb = wv
        playerLayer.addView(wv, FrameLayout.LayoutParams(1, 1))
        Log.i("CCTV_SW", "$label harvest open $page")
        wv.loadUrl(page)
        main.postDelayed({
            if (harvestWeb === wv && !streamReady) retryOrStop(ch, "$label harvest timeout")
        }, 20000)
    }

    private fun destroyHarvest() {
        harvestWeb?.let {
            try {
                it.stopLoading()
                (it.parent as? ViewGroup)?.removeView(it)
                it.onDestroy()
            } catch (e: Exception) {
                Log.w("CCTV_SW", "destroy harvest web fail: ${e.message}")
            }
        }
        harvestWeb = null
    }

    private fun startStreamPlayback(ch: Channel, url: String) {
        val pv = ensurePlayerView()
        pv.visibility = View.VISIBLE
        web?.visibility = View.GONE
        val p = ensureExo()
        pv.player = p

        // 两个 CDN 都校验 Referer，缺了直接 403；兜底流不需要
        val referer = when {
            ch.slug == "other_jxtv6" -> "https://www.jxntv.cn/"
            ch.slug == "other_cztv108" -> "https://www.cztv.com/"
            ch.slug == "other_nmtv2318" -> "https://www.nmtv.cn/"
            ch.slug.startsWith("other_gdtv") -> "https://www.gdtv.cn/"
            ch.slug.startsWith("other_kk") -> "https://live.kankanews.com/"
            ch.slug == "other_fjtv_sepd" -> "https://live.fjtv.net/"
            ch.iqiluCid != null -> "https://v.iqilu.com/"
            ch.mgtvCid != null -> "https://www.mgtv.com/"
            else -> null
        }
        val ua = if (ch.slug == "other_jxtv6") JX_UA_DESKTOP else DESKTOP_UA
        val headers = mutableMapOf("User-Agent" to ua)
        if (referer != null) headers["Referer"] = referer
        val dataSource = DefaultHttpDataSource.Factory()
            .setDefaultRequestProperties(headers)
            .setAllowCrossProtocolRedirects(true)
        val source = HlsMediaSource.Factory(dataSource)
            .setAllowChunklessPreparation(true)
            .createMediaSource(MediaItem.fromUri(url))

        p.stop()
        p.clearMediaItems()
        p.setMediaSource(source)
        p.prepare()
        p.playWhenReady = true

        main.removeCallbacks(streamWatchdog)
        main.postDelayed(streamWatchdog, 25000)
    }

    // ---- 江西少儿鉴权重放 ----
    // 页面算法：Authorization = md5(t + stream + etag + 固定串)，etag 为 8 位随机串。
    // WebView 直连时 sec-ch-ua 会暴露 Android WebView，服务端签出的 token 全是废的（m3u8 403）。
    // 这里由 App 用桌面 Chrome 一致的头部重放鉴权，再探一次 m3u8 状态，确认可用才交给播放器。
    private fun jxAuthUrl(): String? {
        val stream = "tv_jxtv6.m3u8"
        return try {
            val t = System.currentTimeMillis() / 1000
            val r = java.util.Random()
            val uuid = (1..12).map { "0123456789abcdef"[r.nextInt(16)] }.joinToString("")
            val etag = (1..8).map { JX_ALPHA[r.nextInt(JX_ALPHA.length)] }.joinToString("")
            val auth = md5Hex("$t$stream$etag$JX_TAIL")
            Log.i("CCTV_SW", "jx auth t=$t etag=$etag uuid=$uuid auth=$auth")

            val conn = URL("https://cdnauth.jxgdw.com/liveauth/pc").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "application/json, text/plain, */*")
            conn.setRequestProperty("Authorization", auth)
            conn.setRequestProperty("etag", etag)
            conn.setRequestProperty("GPU", JX_GPU)
            conn.setRequestProperty("Origin", "https://www.jxntv.cn")
            conn.setRequestProperty("Referer", "https://www.jxntv.cn/")
            conn.setRequestProperty("User-Agent", JX_UA_DESKTOP)
            conn.setRequestProperty("sec-ch-ua", JX_CHUA)
            conn.setRequestProperty("sec-ch-ua-mobile", "?0")
            conn.setRequestProperty("sec-ch-ua-platform", "\"Windows\"")
            conn.outputStream.use {
                it.write("""{"t":$t,"stream":"$stream","uuid":"$uuid"}""".toByteArray())
            }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()
            Log.i("CCTV_SW", "jx auth http=$code body=${text.take(120)}")
            val json = JSONObject(text)
            val tt = json.optString("t")
            val token = json.optString("token")
            if (tt.isEmpty() || token.isEmpty()) return null
            val url = "https://yun-live.jxtvcn.com.cn/live-jxtv/$stream?source=pc&t=$tt&token=$token&uuid=$uuid"
            val probe = jxProbe(url)
            Log.i("CCTV_SW", "jx probe http=$probe")
            if (probe in 200..206) url else null
        } catch (e: Exception) {
            Log.w("CCTV_SW", "jx auth fail: ${e.message}")
            null
        }
    }

    // 只取状态码，不读流内容
    private fun jxProbe(url: String): Int {
        return try {
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 6000
            c.readTimeout = 6000
            c.setRequestProperty("User-Agent", JX_UA_DESKTOP)
            c.setRequestProperty("Referer", "https://www.jxntv.cn/")
            val code = c.responseCode
            c.disconnect()
            code
        } catch (e: Exception) {
            Log.w("CCTV_SW", "jx probe fail: ${e.message}")
            -1
        }
    }

    // 屏蔽 HEVC/AV1，逼播放器选 H.264；江西少儿的流只有 H.265，屏蔽后无流可选，跳过
    private fun injectCaps(view: XWalkView?) {
        if (currentChannel?.slug == "other_jxtv6") return
        evalJs(view, CAP_JS)
    }

    // 停掉 ExoPlayer，收起播放器层
    private fun stopExo() {
        main.removeCallbacks(streamWatchdog)
        exo?.let {
            it.stop()
            it.clearMediaItems()
        }
        // 先把播放器从 PlayerView 上摘掉再隐藏，避免 SurfaceView 残留一层黑
        playerView?.let {
            it.player = null
            it.visibility = View.GONE
        }
    }

    // 「其他」分栏：直链 / 齐鲁 / 芒果流，用 ExoPlayer 播放，不经过 WebView
    private fun playStream(ch: Channel) {
        Log.i("CCTV_SW", "playStream ${ch.name} retries=$streamRetries caller=" +
                (Throwable().stackTrace.getOrNull(1)?.let {
                    it.className.substringAfterLast('.') + "." + it.methodName + ":" + it.lineNumber
                } ?: "?"))
        // 连点同一个频道 1.5 秒内只处理一次
        val now = SystemClock.uptimeMillis()
        if (lastStreamSlug == ch.slug && now - lastStreamAt < 1500) return
        lastStreamSlug = ch.slug
        lastStreamAt = now

        // 换频道才清零重试计数（同频道自动重试时保留）
        if (streamRetrySlug != ch.slug) {
            streamRetrySlug = ch.slug
            streamRetries = 0
            retryStage = 0
        }

        // 收起 WebView，停掉央视页那套轮询任务
        web?.let {
            it.removeCallbacks(injectLoop)
            it.removeCallbacks(dumpTask)
            it.removeCallbacks(readyCheck)
            it.removeCallbacks(progTask)
            it.removeCallbacks(resTask)
            it.stopLoading()
            // 把旧页面里的 video 全部暂停静音，避免切到 ExoPlayer 后残留声音/画面
            evalJs(it, STOP_JS)
            it.onHide()
            it.visibility = View.GONE
        }

        loadedUrl = null
        readyDone = true
        streamReady = false
        streamMode = true

        currentChannel = ch
        playing = true
        quality = null
        progName = null
        if (::pickerPanel.isInitialized) pickerPanel.visibility = View.GONE
        playerLayer.visibility = View.VISIBLE
        enterPlayerFocus()
        setControlsVisible(true)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        enterImmersive()
        showLoading()
        updateTitleText()
        updateQualityBtn()

        main.removeCallbacks(streamWatchdog)
        main.postDelayed(streamWatchdog, 25000)

        val cid = ch.iqiluCid
        val mcid = ch.mgtvCid
        when {
            ch.slug == "other_jxtv6" -> {
                // 江西少儿：WebView 的 sec-ch-ua 会暴露 Android WebView，服务端签出的 token 一律 403。
                // 这里由 App 用桌面 Chrome 的完整头部重放一次鉴权，拿到合法地址再交给 ExoPlayer
                Thread {
                    val u = jxAuthUrl()
                    runOnUiThread {
                        if (!playing || !streamMode || currentChannel !== ch) return@runOnUiThread
                        if (u == null) retryOrStop(ch, "jx auth failed")
                        else startStreamPlayback(ch, u)
                    }
                }.start()
            }
            cid != null || mcid != null -> {
                // 齐鲁网 / 芒果 TV：m3u8 地址带签名和时效，必须现取，不能写死
                Thread {
                    val u = if (cid != null) resolveIqilu(cid) else resolveMgtv(mcid!!)
                    runOnUiThread {
                        if (!playing || !streamMode || currentChannel !== ch) return@runOnUiThread
                        if (u == null) retryOrStop(ch, "resolve failed")
                        else startStreamPlayback(ch, u)
                    }
                }.start()
            }
            ch.slug == "other_cztv108" -> {
                // 浙江少儿：官方接口 + 本地 md5 现算 auth_key，直接出直链
                Thread {
                    val u = resolveCztv("108")
                    runOnUiThread {
                        if (!playing || !streamMode || currentChannel !== ch) return@runOnUiThread
                        if (u == null) retryOrStop(ch, "cztv resolve failed")
                        else startStreamPlayback(ch, u)
                    }
                }.start()
            }
            ch.slug == "other_nmtv2318" -> {
                // 内蒙古少儿：POST broadcast/list（XXTEA 加密），解出 streamUrl
                Thread {
                    val u = resolveNmtv()
                    runOnUiThread {
                        if (!playing || !streamMode || currentChannel !== ch) return@runOnUiThread
                        if (u == null) retryOrStop(ch, "nmtv resolve failed")
                        else startStreamPlayback(ch, u)
                    }
                }.start()
            }
            ch.slug == "other_fjtv_sepd" -> {
                // 福建少儿：签名接口拿带 _upt 的 m3u8（裸地址会被 CDN 302 到 127.0.0.1）
                Thread {
                    val u = resolveFjtv()
                    runOnUiThread {
                        if (!playing || !streamMode || currentChannel !== ch) return@runOnUiThread
                        if (u == null) retryOrStop(ch, "fjtv resolve failed")
                        else startStreamPlayback(ch, u)
                    }
                }.start()
            }
            ch.slug.startsWith("other_gdtv") ->
                harvestPage(ch, ch.pageUrl!!, "tcdn.itouchtv.cn", "gdtv")
            ch.slug.startsWith("other_kk") ->
                harvestPage(ch, ch.pageUrl!!, "kksmg.com", "kankan")
            else -> startStreamPlayback(ch, ch.stream ?: ch.fallback ?: return)
        }
    }

    // ---- 芒果 TV 直播地址换取 ----
    // 页面逻辑：GET /v1/live/source，参数按 key 排序拼成 key+value 后前后各加盐做 MD5（大写）。
    private fun resolveMgtv(cameraId: String): String? {
        return try {
            val t = System.currentTimeMillis().toString()
            val params = linkedMapOf(
                "cameraId" to cameraId, "activityId" to "", "platform" to "4",
                "appVersion" to MGTV_APP_VERSION, "clientKey" to "pcweb",
                "auth_mode" to "1", "local_definition" to "", "init_definition" to "2",
                "did" to mgtvDid(), "uid" to "", "token" to "", "_t" to t,
                "deviceId" to mgtvDid(), "hdts" to "h264", "lls" to "1",
                "supportFlv" to "1"
            )
            val plain = params.keys.sorted().joinToString("") { it + params[it] }
            val sign = md5Hex(MGTV_SALT + plain + MGTV_SALT).uppercase()
            val qs = params.entries.joinToString("&") { "${it.key}=${Uri.encode(it.value)}" }
            val url = "$MGTV_API?_support=10000000&$qs&sign=$sign"

            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.setRequestProperty("Referer", "https://www.mgtv.com/")
            conn.setRequestProperty("User-Agent", DESKTOP_UA)
            val text = conn.inputStream.bufferedReader().readText()
            conn.disconnect()

            val json = JSONObject(text)
            if (json.optInt("code") != 0) {
                Log.w("CCTV_SW", "mgtv code=${json.optInt("code")} msg=${json.optString("msg")}")
                return null
            }
            val sources = json.optJSONObject("data")?.optJSONArray("sources") ?: return null
            for (i in 0 until sources.length()) {
                val u = sources.optJSONObject(i)?.optString("url")
                if (!u.isNullOrBlank() && u.startsWith("http")) return u
            }
            null
        } catch (e: Exception) {
            Log.w("CCTV_SW", "mgtv fail: ${e.message}")
            null
        }
    }

    // 芒果接口要求稳定的设备 id，首次生成后存在本地
    private fun mgtvDid(): String {
        val p = getSharedPreferences(PREF, MODE_PRIVATE)
        p.getString("mgtv_did", null)?.let { return it }
        val id = java.util.UUID.randomUUID().toString()
        p.edit().putString("mgtv_did", id).apply()
        return id
    }

    // ---- 齐鲁网（iqilu）直播地址换取 ----
    // 页面逻辑：POST /v1/auth/exchange?t=<毫秒>&s=md5(cid+t+mxpx)，
    // body 与返回体都是 AES-128-CBC（key=aly, iv="0"*16, PKCS7）的 base64。
    private fun resolveIqilu(cid: String): String? {
        return try {
            val t = System.currentTimeMillis()
            val sig = md5Hex(cid + t + IQILU_MXPX)
            val body = iqiluCrypto("{\"channelMark\":\"$cid\"}", true) ?: return null
            val conn = URL("$IQILU_API?t=$t&s=$sig").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "text/plain;charset=UTF-8")
            conn.setRequestProperty("Referer", "https://v.iqilu.com/")
            conn.outputStream.use { it.write(body.toByteArray()) }
            val resp = conn.inputStream.bufferedReader().readText().trim()
            conn.disconnect()
            val json = iqiluCrypto(resp, false) ?: return null
            Log.i("CCTV_SW", "iqilu exchange=$json")
            val obj = JSONObject(json)
            if (obj.optInt("code") != 1) return null
            obj.optString("data").takeIf { it.startsWith("http") }
        } catch (e: Exception) {
            Log.w("CCTV_SW", "iqilu fail: ${e.message}")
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
        Log.w("CCTV_SW", "iqilu aes: ${e.message}")
        null
    }

    // ---- 浙江台（中国蓝 / 新蓝网）直播地址换取 ----
    // 官方 playInfo 接口直接返回各码率的 m3u8，auth_key 由页面自己拼：
    //   md5(path + "-" + 毫秒时间戳 + "-0-0-CHWr9VybUeBZE1VB")
    // 全程没有服务端签名，App 每次播放现算即可，速度跟江西少儿一样快。
    private fun resolveCztv(cid: String): String? {
        return try {
            val conn = URL("https://zlive-das.cztv.com/zapp/live/tv/channel/playInfo?channelId=$cid&platform=WEB")
                .openConnection() as HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.setRequestProperty("Referer", "https://www.cztv.com/")
            conn.setRequestProperty("User-Agent", DESKTOP_UA)
            val text = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            val list = JSONObject(text).optJSONObject("data")
                ?.optJSONArray("multiBitrateStreamList") ?: return null
            // 按用户选的档位取，720P 优先兜底（1080P 是放大出来的，不一定更清楚）
            var base: String? = null
            for (want in arrayOf(cztvQuality(), "720P", "1080P")) {
                for (i in 0 until list.length()) {
                    val o = list.optJSONObject(i) ?: continue
                    if (o.optString("bitrateCode") != want) continue
                    base = o.optJSONArray("urlList")?.optString(0)?.takeIf { it.startsWith("http") }
                    if (base != null) break
                }
                if (base != null) break
            }
            val url = base ?: return null
            val ts = System.currentTimeMillis()
            val path = URL(url).path
            val sig = md5Hex("$path-$ts-0-0-CHWr9VybUeBZE1VB")
            "$url?auth_key=$ts-0-0-$sig"
        } catch (e: Exception) {
            Log.w("CCTV_SW", "cztv fail: ${e.message}")
            null
        }
    }

    // ---- 内蒙古台（奔腾融媒）直播地址换取 ----
    // 接口 POST /broadcast/list，请求体和响应体都是 XXTEA + base64：
    //   body = base64(XXTEA(JSON.stringify({type:1,size:100})))
    //   resp = base64(XXTEA(JSON))，key 固定 "5b28bae827e651b3"
    private fun resolveNmtv(): String? {
        return try {
            val body = Base64.encodeToString(
                xxteaEncrypt("""{"type":1,"size":100}""".toByteArray(), NM_KEY.toByteArray()),
                Base64.NO_WRAP
            )
            val conn = URL("https://api-bt.nmtv.cn/broadcast/list").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Client-Type", "web")
            conn.setRequestProperty("Origin", "https://www.nmtv.cn")
            conn.setRequestProperty("Referer", "https://www.nmtv.cn/")
            conn.setRequestProperty("User-Agent", DESKTOP_UA)
            conn.outputStream.use { it.write(body.toByteArray()) }
            val raw = conn.inputStream.bufferedReader().readText().trim()
            conn.disconnect()
            // 响应是一个 JSON 字符串字面量，外面包着引号
            val b64 = raw.removeSurrounding("\"")
            val plain = xxteaDecrypt(Base64.decode(b64, Base64.DEFAULT), NM_KEY.toByteArray())
                ?: return null
            val arr = JSONObject(String(plain)).optJSONArray("data") ?: return null
            // 2318 = 少儿频道
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optInt("id") != 2318) continue
                val u = o.optJSONObject("data")?.optString("streamUrl").orEmpty()
                return u.takeIf { it.startsWith("http") }
            }
            null
        } catch (e: Exception) {
            Log.w("CCTV_SW", "nmtv fail: ${e.message}")
            null
        }
    }

    // ---- 福建台（海博TV）直播地址换取 ----
    // 页面 goLive() 调 /m2o/channel/channel_info.php，请求头带 md5 签名：
    //   sign = md5(KEY & KEY2 & "1.0.0" & 秒级时间戳)
    // 返回的 m3u8 带 _upt；裸地址会被 CDN 302 到 http://127.0.0.1（假地址）
    private fun resolveFjtv(): String? {
        return try {
            val ts = System.currentTimeMillis() / 1000
            val sign = md5Hex("$FJ_KEY&$FJ_KEY2&$FJ_VER&$ts")
            val conn = URL("$FJ_API?channel_id=$FJ_CHILD_ID")
                .openConnection() as HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.setRequestProperty("X-API-TIMESTAMP", ts.toString())
            conn.setRequestProperty("X-API-KEY", FJ_KEY)
            conn.setRequestProperty("X-AUTH-TYPE", "md5")
            conn.setRequestProperty("X-API-VERSION", FJ_VER)
            conn.setRequestProperty("X-API-SIGNATURE", sign)
            conn.setRequestProperty("Referer", "https://live.fjtv.net/sepd/")
            conn.setRequestProperty("Origin", "https://live.fjtv.net")
            conn.setRequestProperty("User-Agent", DESKTOP_UA)
            val text = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            val arr = org.json.JSONArray(text)
            val u = arr.optJSONObject(0)?.optString("m3u8").orEmpty()
            Log.i("CCTV_SW", "fjtv m3u8=${u.take(110)}")
            u.takeIf { it.startsWith("http") }
        } catch (e: Exception) {
            Log.w("CCTV_SW", "fjtv fail: ${e.message}")
            null
        }
    }

    // XXTEA（与网页里那份实现逐位一致，32 位运算用 Long 掩码模拟）
    private fun xxteaWords(src: ByteArray, includeLength: Boolean): LongArray {
        val n = (src.size + 3) / 4
        val out = LongArray(if (includeLength) n + 1 else n)
        for (i in src.indices) {
            out[i ushr 2] = out[i ushr 2] or
                    ((src[i].toLong() and 0xFF) shl ((i and 3) shl 3))
        }
        if (includeLength) out[n] = src.size.toLong()
        return out
    }

    private fun xxteaMx(sum: Long, y: Long, z: Long, p: Int, e: Int, k: LongArray): Long =
        ((((z ushr 5) xor (y shl 2)) + ((y ushr 3) xor (z shl 4))) xor
                ((sum xor y) + (k[(p and 3) xor e] xor z))) and MASK32

    private fun xxteaEncrypt(src: ByteArray, key: ByteArray): ByteArray {
        val v = xxteaWords(src, true)
        val k = xxteaWords(key, false)
        val n = v.size - 1
        if (n < 1) return ByteArray(0)
        var z = v[n]
        var sum = 0L
        var q = 6 + 52 / (n + 1)
        while (q-- > 0) {
            sum = (sum + DELTA) and MASK32
            val e = ((sum ushr 2) and 3).toInt()
            for (p in 0 until n) {
                val y = v[p + 1]
                v[p] = (v[p] + xxteaMx(sum, y, z, p, e, k)) and MASK32
                z = v[p]
            }
            val y = v[0]
            v[n] = (v[n] + xxteaMx(sum, y, z, n, e, k)) and MASK32
            z = v[n]
        }
        return xxteaToBytes(v, false)
    }

    private fun xxteaDecrypt(src: ByteArray, key: ByteArray): ByteArray? {
        val v = xxteaWords(src, false)
        val k = xxteaWords(key, false)
        val n = v.size - 1
        if (n < 1) return null
        var y = v[0]
        val q = 6 + 52 / (n + 1)
        var sum = (q * DELTA) and MASK32
        while (sum != 0L) {
            val e = ((sum ushr 2) and 3).toInt()
            var p = n
            while (p > 0) {
                val z = v[p - 1]
                v[p] = (v[p] - xxteaMx(sum, y, z, p, e, k)) and MASK32
                y = v[p]
                p--
            }
            val z = v[n]
            v[0] = (v[0] - xxteaMx(sum, y, z, 0, e, k)) and MASK32
            y = v[0]
            sum = (sum - DELTA) and MASK32
        }
        return xxteaToBytes(v, true)
    }

    private fun xxteaToBytes(v: LongArray, trim: Boolean): ByteArray {
        val all = ByteArray(v.size * 4)
        for (i in v.indices) {
            val w = v[i]
            all[i * 4] = (w and 0xFF).toByte()
            all[i * 4 + 1] = ((w ushr 8) and 0xFF).toByte()
            all[i * 4 + 2] = ((w ushr 16) and 0xFF).toByte()
            all[i * 4 + 3] = ((w ushr 24) and 0xFF).toByte()
        }
        if (!trim) return all
        val len = (v.last() and MASK32).toInt()
        return if (len in 0..all.size) all.copyOf(len) else all
    }

    private fun md5Hex(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray())
            .joinToString("") { "%02x".format(it) }

    /** 重新开始出画检测（页面每次导航都会重启一次） */
    private fun startReadyCheck() {        val w = web ?: return
        if (!playing || streamMode) return
        readyDone = false
        readyAttempt = 0
        streamErrStreak = 0
        w.removeCallbacks(readyCheck)
        w.postDelayed(readyCheck, 100)
    }

    private fun onVideoReady(w: XWalkView) {
        Log.i("CCTV_SW", "video ready")
        hideLoading()
        hideTitle()
        progName = null
        quality = null
        // 页面节目单稍后才渲染，轮询取当前节目名（不主动弹标题，点画面才显示）
        progTries = 0
        w.removeCallbacks(progTask)
        w.postDelayed(progTask, 500)
        // 央视频源顶栏显示清晰度：出画后读一次分辨率
        w.removeCallbacks(resTask)
        w.postDelayed(resTask, 600)
        w.postDelayed(resTask, 3000)
        w.postDelayed(resTask, 6000)
        evalJs(w, injectJs)
        evalJs(w, PLAY_JS)
        w.postDelayed({
            if (playing) evalJs(w, PLAY_JS)
        }, 2000)
        w.visibility = View.VISIBLE
    }

    private fun stopPlay() {
        playing = false
        readyDone = true
        awaitingPage = false
        progName = null
        destroyHarvest()
        web?.let {
            it.removeCallbacks(injectLoop)
            it.removeCallbacks(dumpTask)
            it.removeCallbacks(readyCheck)
            it.removeCallbacks(progTask)
            it.removeCallbacks(resTask)
            it.onHide()
            evalJs(it, STOP_JS)
        }
        playerLayer.visibility = View.GONE
        stopExo()
        streamMode = false
        streamReady = true
        if (::pickerPanel.isInitialized) pickerPanel.visibility = View.GONE
        hideLoading()
        hideTitle()
        setControlsVisible(false)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        exitImmersive()
        // 遥控器焦点交回刚才播放的频道卡片（找不到就第一张）
        val rv = findViewById<RecyclerView>(R.id.channelList)
        val slug = currentChannel?.slug
        val pos = displayChannels.indexOfFirst { it.slug == slug }
        if (pos >= 0) {
            // 卡片可能已经滑出屏幕，先滚过去再等一帧拿视图
            rv.layoutManager?.scrollToPosition(pos)
            rv.post {
                rv.layoutManager?.findViewByPosition(pos)?.requestFocus()
            }
        } else {
            rv.post {
                rv.layoutManager?.findViewByPosition(0)?.requestFocus()
            }
        }
    }

    // 预加载当前分栏第一张卡片的页面：WebView 引擎、页面脚本、播放器脚本全部提前跑完。
    // 之后点开这个频道走 play() 的「同一个频道」分支，不重新导航，直接出画。
    private fun preloadTopChannel() {
        // 预热总开关关闭：不在后台提前加载网页 / 拉流解密
        if (!ChannelPrewarm.ENABLED) return
        // Activity 已经销毁/结束时绝不能再建引擎，否则必崩
        if (isFinishing || isDestroyed) return
        if (playing) return
        val ch = displayChannels.firstOrNull { !isStreamChannel(it) } ?: return
        // 走原生播放的频道不需要预热网页
        if (LocalHlsServer.supports(ch.slug)) return
        val target = urlOf(ch)
        if (warmSlug == ch.slug && warmUrl == target && web != null) return

        val w = web ?: createWeb()?.also { web = it } ?: return
        injectJs = if (ch.clickText != null) INJECT_JS + clickTextJs(ch.clickText) else INJECT_JS
        // 央视网页源统一用桌面 Chrome UA（同 play()，骗过移动页的客户端检测）
        w.settings.userAgentString = when {
            ch.pageUrl != null -> if (ch.pageDesktop) DESKTOP_UA else VIVO_UA
            else -> DESKTOP_UA
        }
        warmSlug = ch.slug
        warmUrl = target
        loadedUrl = target
        awaitingPage = true
        readyDone = true
        w.visibility = View.INVISIBLE
        w.loadUrl(target)
        Log.i("CCTV_SW", "preload ${ch.name} $target")
    }

    // 预热中的页面（还没正式播放）：页面会自己自动播放，先静音再暂停，避免列表页突然出声
    private fun pauseWarmPage(w: XWalkView) {
        evalJs(w, WARM_JS)
        w.postDelayed({ if (warmSlug != null && !playing) evalJs(w, STOP_JS) }, 2500)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWeb(): XWalkView? {
        // Chromium 的 ApplicationStatus 只允许一个进程内初始化一次 Activity 状态。
        // Activity 被销毁后在同一进程里重建时，这里会抛 AssertionError，
        // 且无法恢复，只能重启应用，否则之后所有播放都起不来
        if (engineCreated) {
            Log.e("CCTV_WV", "本 Activity 已建过引擎，拒绝重复创建，重启应用")
            restartApp()
            return null
        }
        val wv = try {
            XWalkView(this, this)
        } catch (t: Throwable) {
            Log.e("CCTV_WV", "XWalkView 初始化失败，重启应用", t)
            restartApp()
            return null
        }
        engineCreated = true
        wv.setBackgroundColor(Color.BLACK)

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            cacheMode = XWalkSettings.LOAD_DEFAULT
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(false)
            builtInZoomControls = false
            setSupportMultipleWindows(false)
            // 页面里的图片正常加载；之前为了提速禁掉了，导致播放页上的图片全都不显示
            blockNetworkImage = false
        }

        // 网页只负责出画面：触摸全部吃掉，不让页面的点击脚本在主线程上跑（点一下卡一下的根源）
        wv.setOnTouchListener { _, _ -> true }

        wv.setResourceClient(object : XWalkResourceClient(wv) {
            override fun doUpdateVisitedHistory(view: XWalkView?, url: String?, isReload: Boolean) {
                Log.i("CCTV_YSP", "history -> ${url?.take(160)}")
            }

            override fun shouldOverrideUrlLoading(view: XWalkView?, url: String?): Boolean =
                blockNav(url)

            private fun blockNav(u: String?): Boolean {
                if (u == null) return false
                // 江西台页面在手机 UA 下会自己跳去下载页，拦掉，留在直播页
                if (u.startsWith("https://wapsite.yun.jxntv.cn/")) return true
                return !(u.startsWith("http://") || u.startsWith("https://") || u.startsWith("file://"))
            }

            // 只保留播放器：图片/字体/统计广告脚本全部不加载，页面就绪能快很多
            override fun shouldInterceptLoadRequest(
                view: XWalkView?, url: String?
            ): android.webkit.WebResourceResponse? {
                val u = url?.let { Uri.parse(it) } ?: return null
                return intercept(u)
            }

            private fun intercept(u: Uri?): android.webkit.WebResourceResponse? {
                u ?: return null

                val host = (u.host ?: "").lowercase()
                val path = (u.path ?: "").lowercase()

                // 直播流相关的请求打出来，方便看用的是哪条流、有没有被拦
                if (path.contains("m3u8") || path.endsWith(".ts") || path.endsWith(".m4s") ||
                    host.contains("liveplay") || host.contains("vdn") || host.contains("myhwcdn")
                ) {
                    Log.i("CCTV_NET", "${u.host}${u.path}")
                }

                if (BLOCK_HOSTS.any { host.contains(it) }) return emptyResponse()

                // 弹幕/评论/埋点脚本：请求直接掐掉，页面就不会起轮询定时器
                if (path.contains("/comment/") || path.contains("danmaku") ||
                    path.contains("barrage") || path.contains("monitor.js") ||
                    path.contains("sensors") || path.contains("weblog") ||
                    path.contains("/log/") || path.endsWith("/log")
                ) {
                    return emptyResponse()
                }

                // CCTV-5+ 会优先取 AV1 流，但这台设备的 WebView 解不了 AV1，
                // 会卡十几秒再靠看门狗重载换成 H.264。这里把 AV1 取流打回空响应，
                // 播放器第一次就会走 CDRM 的 H.264 备选流。
                if (path.contains("/av1/")) {
                    Log.i("CCTV_NET", "block av1 ${u.host}${u.path}")
                    return emptyResponse()
                }

                val ext = path.substringAfterLast('.', "")
                if (ext in BLOCK_EXTS) return emptyResponse()

                return null
            }

            // Crosswalk 没有 renderer 崩溃回调，页面加载失败只记日志，
            // 真正的兜底交给 30 秒出画超时
            override fun onReceivedLoadError(view: XWalkView?, errorCode: Int, description: String?, failingUrl: String?) {
                Log.w("CCTV_WV", "load error $errorCode $description ${failingUrl?.take(80)}")
            }
        })

        val cc = object : XWalkUIClient(wv) {
            // 页面级开始加载。注意 ResourceClient.onLoadStarted 是每个子资源都回调，
            // 用它会把播放层反复设成 INVISIBLE，必须用 UIClient 这个
            override fun onPageLoadStarted(view: XWalkView?, url: String?) {
                if (!playing) {
                    // 预加载阶段：只做 HEVC 屏蔽，其余检测流程等真正点开再跑
                    if (warmSlug != null) injectCaps(view)
                    return
                }
                Log.i("CCTV_SW", "page started ${url?.take(60)}")
                awaitingPage = false
                // 尽量早地把 HEVC 屏蔽掉，让播放器一开始就选 H.264
                injectCaps(view)
                view?.visibility = View.INVISIBLE
                view?.removeCallbacks(dumpTask)
                view?.removeCallbacks(progTask)
                startReadyCheck()
            }

            override fun onPageLoadStopped(
                view: XWalkView?, url: String?, status: XWalkUIClient.LoadStatus?
            ) {
                if (!playing) {
                    if (warmSlug != null) {
                        Log.i("CCTV_SW", "preload finished ${url?.take(60)}")
                        injectCaps(view)
                        evalJs(view, injectJs)
                        view?.let { pauseWarmPage(it) }
                    }
                    return
                }
                Log.i("CCTV_SW", "page finished")
                injectCaps(view)
                evalJs(view, injectJs) { r ->
                    if (useYsp) Log.i("CCTV_YSP", "inject=$r")
                }
                startReadyCheck()
                view?.removeCallbacks(dumpTask)
                view?.postDelayed(dumpTask, 4000)
                view?.postDelayed(dumpTask, 9000)
                view?.postDelayed(dumpTask, 15000)
            }

            override fun onConsoleMessage(
                view: XWalkView?, message: String?, lineNumber: Int, sourceId: String?,
                messageType: XWalkUIClient.ConsoleMessageType?
            ): Boolean {
                val text = message ?: return true
                if (text.startsWith("BAR_") || text.startsWith("CCTV_Q") ||
                    text.startsWith("CCTV_FRAME") || text.startsWith("CCTV_CAP")
                ) {
                    Log.i("CCTV_BAR", text)
                } else {
                    // 其余页面日志（播放器报错等）也打出来，方便定位取流失败
                    Log.i("CCTV_JS", text.take(300))
                }
                return true
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                if (fullView != null) {
                    callback.onCustomViewHidden()
                    return
                }
                playerLayer.addView(
                    view,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                )
                wv.visibility = View.GONE
                fullView = view
                fullCallback = callback
            }

            override fun onHideCustomView() {
                fullView?.let { playerLayer.removeView(it) }
                fullView = null
                wv.visibility = View.VISIBLE
                fullCallback?.onCustomViewHidden()
                fullCallback = null
            }
        }
        // 自己留引用给 onBackPressed 用
        webChrome = cc
        wv.setUIClient(cc)

        // 放在 index 0，保证上面的切换按钮/频道面板始终盖在 WebView 之上
        playerLayer.addView(wv, 0, FrameLayout.LayoutParams(-1, -1))
        return wv
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    // 内核状态已经错乱，唯一可靠的恢复方式是换个进程重来
    private fun restartApp() {
        runCatching {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            )
        }
        main.postDelayed({
            runCatching { android.os.Process.killProcess(android.os.Process.myPid()) }
        }, 600)
    }

    private fun dumpDom(w: XWalkView) {
        evalJs(w, DOM_DUMP_JS) { result ->
            val json = result
                ?.removeSurrounding("\"")
                ?.replace("\\\"", "\"")
                ?.replace("\\\\", "\\")
            if (json.isNullOrBlank()) {
                Log.w("CCTV_DOM", "dump empty")
            } else {
                // 一条日志太长会被 logcat 截断，分段打，保证浮层信息不丢
                var i = 0
                while (i < json.length) {
                    val end = minOf(i + 3000, json.length)
                    Log.i("CCTV_DOM", "[${i / 3000}] " + json.substring(i, end))
                    i = end
                }
            }
        }
    }

    // 找「当前节目名」用的诊断日志
    private fun dumpProg(w: XWalkView) {
        evalJs(w, PROG_DUMP_JS) { result ->
            val json = result
                ?.removeSurrounding("\"")
                ?.replace("\\\"", "\"")
                ?.replace("\\\\", "\\")
            Log.i("CCTV_PROG", json ?: "empty")
        }
    }

    // ---------------- 全屏 ----------------

    private fun enterImmersive() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun exitImmersive() {
        WindowCompat.setDecorFitsSystemWindows(window, true)
        WindowInsetsControllerCompat(window, window.decorView)
            .show(WindowInsetsCompat.Type.systemBars())
    }

    // ---------------- 生命周期 ----------------

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            // 频道面板开着时，返回先收起面板
            ::pickerPanel.isInitialized && pickerPanel.visibility == View.VISIBLE -> {
                pickerPanel.visibility = View.GONE
                setControlsVisible(true)
                if (::switchBtn.isInitialized) switchBtn.requestFocus()
            }
            fullView != null -> webChrome?.onHideCustomView()
            playing -> stopPlay()
            // Crosswalk 不允许 Activity 销毁后在同进程重建（会 AssertionError），
            // 退到列表再按返回时只把任务放到后台，不 finish
            else -> moveTaskToBack(true)
        }
    }

    // 右上角时钟：每秒刷新一次
    private val clockHandler = Handler(Looper.getMainLooper())
    private val clockFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
    private val clockTick = object : Runnable {
        override fun run() {
            findViewById<TextView>(R.id.tvClock)?.text = clockFormat.format(Date())
            clockHandler.postDelayed(this, 1000)
        }
    }

    override fun onPause() {
        // Crosswalk 没有 onPause/onResume，对应的是 onHide/onShow
        clockHandler.removeCallbacks(clockTick)
        window.decorView.removeCallbacks(prewarmFirstChannel)
        web?.onHide()
        exo?.pause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        // 时钟立刻走起来
        clockHandler.removeCallbacks(clockTick)
        clockTick.run()
        if (playing) web?.onShow()
        if (playing && streamMode) exo?.play()

        // 首页停留时预热 CCTV-1：延迟 2.5 秒，避开首帧和台标解码
        window.decorView.removeCallbacks(prewarmFirstChannel)
        window.decorView.postDelayed(prewarmFirstChannel, 2500)

        // 从设置页回来：播放源可能改过，重新读一次
        val sp = getSharedPreferences(PREF, MODE_PRIVATE)
        val ysp = sp.getBoolean(
            KEY_YSP, Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT
        )
        if (ysp != useYsp) {
            useYsp = ysp
            loadedUrl = null
            warmSlug = null
            fillChannels()
            updateCountText()
        }
        // 卡酷的 usid/lf 改过：作废旧页面，下次进入重新加载并写入新 cookie
        val kakuSig = sp.getString(KEY_KAKU_USID, null).orEmpty() + "|" +
                sp.getString(KEY_KAKU_LF, null).orEmpty()
        if (kakuSig != lastKakuSig) {
            lastKakuSig = kakuSig
            loadedUrl = null
            warmSlug = null
        }
    }

    override fun onDestroy() {
        window.decorView.removeCallbacks(preloadTask)
        window.decorView.removeCallbacks(prewarmFirstChannel)
        web?.let {
            it.removeCallbacks(injectLoop)
            it.removeCallbacks(dumpTask)
            it.removeCallbacks(readyCheck)
            it.removeCallbacks(progTask)
            it.removeCallbacks(resTask)
            it.onDestroy()
            (it.parent as? ViewGroup)?.removeView(it)
        }
        web = null
        destroyHarvest()
        main.removeCallbacks(streamWatchdog)
        exo?.release()
        exo = null
        playerView?.player = null
        logoExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Activity 不重建（Manifest 已配置 configChanges），WebView 保持存活
    }

    // Crosswalk 的全屏播放/文件选择需要宿主 Activity 转发这两个回调
    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        web?.onActivityResult(requestCode, resultCode, data)
        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        web?.onNewIntent(intent)
    }

    private fun dp(v: Int): Int =
        (v * resources.displayMetrics.density).toInt()

    // ---- JS 执行 ----
    // Crosswalk 内核自带 evaluateJavascript（内部就是 Chromium 53），
    // 不再受系统版本限制，也不需要 API 18 的 JS 桥兜底
    private fun evalJs(w: XWalkView?, js: String, cb: ((String?) -> Unit)? = null) {
        w ?: return
        if (cb != null) w.evaluateJavascript(js) { r -> cb(r) }
        else w.evaluateJavascript(js, null)
    }

    // ---- 遥控器焦点导航 ----
    // 在原有背景上叠一圈白边表示焦点，不覆盖卡片自身的渐变色
    private fun focusRingBg(
        base: android.graphics.drawable.Drawable?,
        radiusDp: Int,
        ringColor: Int = Color.WHITE
    ): android.graphics.drawable.Drawable {
        val layers = ArrayList<android.graphics.drawable.Drawable>()
        if (base != null) layers.add(base)
        // 叠一层很淡的白色，让聚焦的控件整体提亮
        layers.add(android.graphics.drawable.GradientDrawable().apply {
            setColor(0x26FFFFFF)
            cornerRadius = dp(radiusDp).toFloat()
        })
        layers.add(android.graphics.drawable.GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(5), ringColor)
        })
        return android.graphics.drawable.LayerDrawable(layers.toTypedArray())
    }

    // 给任意可点控件挂上遥控器焦点效果：白边 + 轻微放大 + 自动滚入可视区
    private fun attachTvFocus(
        v: View,
        radiusDp: Int = 18,
        scale: Float = 1.03f,
        ringColor: Int = Color.WHITE
    ) {
        v.isFocusable = true
        v.isFocusableInTouchMode = false
        val base = v.background
        // 焦点背景提前建好：按键切焦点时只换引用，
        // 不再每次 new LayerDrawable / GradientDrawable，低端盒子不会因 GC 抖动而变迟钝
        val focusedBg = focusRingBg(base, radiusDp, ringColor)
        v.setOnFocusChangeListener { view, has ->
            if (has) {
                view.background = focusedBg
                view.animate().scaleX(scale).scaleY(scale)
                    .setDuration(80).withLayer().start()
                view.requestRectangleOnScreen(
                    android.graphics.Rect(0, 0, view.width, view.height), false
                )
            } else {
                view.background = base
                view.animate().scaleX(1f).scaleY(1f).setDuration(80).start()
            }
        }
    }

    // 空白响应：系统 WebResourceResponse 在 API 18 只能构造 200，
    // 这里就是「给一个空的、解析不出内容的 body」，效果和 404 一致
    private fun emptyResponse() =
        android.webkit.WebResourceResponse(
            "text/plain", "utf-8", ByteArrayInputStream(ByteArray(0))
        )

    companion object {
        private const val BG = 0xFFFF7A00.toInt()

        // 当前频道的选中色
        private const val GREEN = 0xFF22C55E.toInt()

        // 这些后缀的资源与播放器无关，直接拦掉（图片、字体）
        private val BLOCK_EXTS = setOf(
            "png", "jpg", "jpeg", "gif", "webp", "bmp", "ico", "svg",
            "woff", "woff2", "ttf", "otf", "eot"
        )

        // 统计 / 广告域名，会拖慢页面就绪
        private val BLOCK_HOSTS = listOf(
            "pos.baidu.com", "hm.baidu.com", "cpro.baidu.com", "cbjs.baidu.com",
            "eclick.baidu.com", "baidustatic.com", "mta.qq.com", "pingjs.qq.com",
            "cnzz.com", "umeng.com", "google-analytics.com", "googletagmanager.com",
            "googlesyndication.com", "doubleclick.net", "growingio.com", "zhugeio.com",
            // 评论/弹幕（360 评论服务）与埋点上报
            "gcs.so.com", "sensorsdata.cn", "sensorsdata.com", "sdktrace", "webim"
        )

        // 手机端 UA：vivo 浏览器，移动版页面解码更稳
        private const val VIVO_UA =
            "Mozilla/5.0 (Linux; Android 14; V2309A Build/UP1A.231005.007) " +
                    "AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 " +
                    "Chrome/122.0.0.0 Mobile Safari/537.36 VivoBrowser/20.6.0.0"

        // 播放源设置
        private const val PREF = "video_prefs"
        private const val KEY_YSP = "use_yangshipin"
        // 界面模式：normal=原生（首页列表），simple=简洁（打开直接看 CCTV-1）
        const val KEY_UI_MODE = "ui_mode"
        const val MODE_NORMAL = "normal"
        const val MODE_SIMPLE = "simple"
        // 浙江少儿清晰度（1080P / 720P）
        private const val KEY_CZTV_QUALITY = "cztv_quality"

        // 北京时间（卡酷少儿）登录：只用到 usid + lf，两者都可在设置页修改
        const val KAKU_SLUG = "other_kaku"
        const val KEY_KAKU_USID = "kaku_usid"
        const val KEY_KAKU_LF = "kaku_lf"
        const val KAKU_DEFAULT_USID = "YOUR_USID_HERE"
        const val KAKU_DEFAULT_LF = "1"

        // 齐鲁网直播地址换取接口（页面里是明文常量，可直接复用）
        private const val IQILU_API = "https://feiying.litenews.cn/api/v1/auth/exchange"
        private const val IQILU_KEY = "BWRFYSNCOGIXUTPA"
        private const val IQILU_IV = "0000000000000000"
        private const val IQILU_MXPX = "QZMVKTRHPLXADJNE"

        // 福建台（海博TV）接口签名与少儿频道 id
        private const val FJ_API = "https://live.fjtv.net/m2o/channel/channel_info.php"
        private const val FJ_CHILD_ID = "665248553475870720"
        private const val FJ_KEY = "877a9ba7a98f75b90a9d49f53f15a858"
        private const val FJ_KEY2 = "NjhhMDRiODE3N2JkYzllNWUxNmE4OWU2Nzc3YTdiNjY="
        private const val FJ_VER = "1.0.0"

        // 内蒙古台接口的 XXTEA 固定密钥
        private const val NM_KEY = "5b28bae827e651b3"
        private const val DELTA = 0x9E3779B9L
        private const val MASK32 = 0xFFFFFFFFL

        // 芒果 TV 直播源接口
        private const val MGTV_API = "https://pwlp.bz.mgtv.com/v1/live/source"
        private const val MGTV_APP_VERSION = "imgotv-pch5-1.2.3"
        private const val MGTV_SALT = "LMFwh1k1m@pvt#Pt"

        // 解 evaluateJavascript 返回值里的转义（补救换行被压平）
        private val JS_ESC = Regex("\\\\(.)")

        // 电脑版 UA：部分频道（如 CCTV-6）移动版不给播
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                    "AppleWebKit/537.36 (KHTML, like Gecko) " +
                    "Chrome/131.0.0.0 Safari/537.36 Edg/131.0.0.0"

        // 江西少儿专用桌面 UA：鉴权要和 JX_CHUA 的 Chrome/154 保持一致，只给这个频道用
        private const val JX_UA_DESKTOP =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                    "AppleWebKit/537.36 (KHTML, like Gecko) " +
                    "Chrome/154.0.0.0 Safari/537.36 Edg/154.0.0.0"

        // 江西少儿鉴权：固定盐、etag 字符表、以及与桌面 UA 配套的客户端提示
        private const val JX_TAIL = "gXmNaQROStYfd"
        private const val JX_ALPHA = "ABCDEFGHJKMNPQRSTWXYZabcdefhijkmnprstwxyz2345678oOLl9gqVvUuI1"
        private const val JX_GPU = "Google Inc. (NVIDIA), ANGLE (NVIDIA, " +
                "NVIDIA GeForce GTX 1050 Direct3D11 vs_5_0 ps_5_0, D3D11)"
        private const val JX_CHUA =
            "\"Not.A/Brand\";v=\"8\", \"Chromium\";v=\"154\", \"Microsoft Edge\";v=\"154\""

        // 自适应裁剪：不认 #player，认 <video>
        private const val INJECT_JS = """
        (function () {
          // 是否处于播放态；返回列表时置 false，看门狗就不许再自动 play/重载
          window.__opPlaying = true;

          // 样式还在就跳过；被页面重建掉了要重新注入
          if (window.__opInit && document.getElementById('__op_style')) {
            return 'skip';
          }
          window.__opInit = true;

          var st = document.getElementById('__op_style');
          if (!st) {
            st = document.createElement('style');
            st.id = '__op_style';
            (document.head || document.documentElement).appendChild(st);
          }
          st.textContent = [
            'html,body{margin:0!important;padding:0!important;overflow:hidden!important;',
            'background:#000!important;width:100%!important;height:100%!important;}',
            '.__op_keep{position:fixed!important;top:0!important;left:0!important;',
            'width:100vw!important;height:100vh!important;z-index:2147483646!important;',
            'background:#000!important;}',
            '.__op_keep video,.__op_video{width:100%!important;height:100%!important;',
            'object-fit:contain!important;background:#000!important;}',
            '#pic_in_pic_player{display:none!important;}',
            // video.js 播放器的自带 UI：控制条、大播放按钮、封面、加载圈、字幕层
            '.vjs-control-bar,.vjs-big-play-button,.vjs-poster,.vjs-loading-spinner,',
            '.vjs-text-track-display,.vjs-error-display,.vjs-modal-dialog{',
            'display:none!important;opacity:0!important;visibility:hidden!important;',
            'pointer-events:none!important;}',
            // 播放器自带的底部控制条（原声/音轨）和加载提示：永久隐藏
            '#control_bar_player,#loading_player{display:none!important;',
            'opacity:0!important;visibility:hidden!important;',
            'pointer-events:none!important;}',
            // 兜底：播放器容器里除了 <video>（以及包含 video 的包裹层）之外，其余浮层全干掉
            '#player>*:not(video):not(:has(video)){display:none!important;opacity:0!important;',
            'visibility:hidden!important;pointer-events:none!important;}',
            // 弹幕/评论/聊天区：只留画面
            '#chat,#comment,#danmaku,#barrage,.chat,.comment,.danmaku,.barrage,',
            '.comment-list,.chat-list,[class*="danmaku"],[class*="barrage"],',
            '[id*="danmaku"],[id*="barrage"]{display:none!important;visibility:hidden!important;',
            'pointer-events:none!important;}'
          ].join('');

          function pickKeep() {
            // 移动版和 PC 版都有 #player，直接用它最稳
            var p = document.getElementById('player');
            if (p) return p;

            var v = document.querySelector('video');
            if (!v) return null;

            // 视口宽度可能是 0，逐级兜底
            var w = document.documentElement.clientWidth ||
                    window.innerWidth ||
                    screen.width || 360;

            // 从 video 向上，取“最近”的整屏容器，找到就停
            var el = v;
            while (el && el.parentElement && el !== document.body) {
              var r = el.getBoundingClientRect();
              if (r.width >= w * 0.7) return el;
              el = el.parentElement;
            }
            return v.parentElement || v;
          }

          // 播放器内部的按钮/浮层：除 <video> 及其祖先链，其余全部隐藏
          function hideExtras(keep) {
            var v = document.querySelector('video');
            if (!v || !keep.contains(v)) return;

            var chain = [];
            var e = v;
            while (e && e !== keep) {
              chain.push(e);
              e = e.parentElement;
            }
            if (e !== keep) return;

            var all = keep.querySelectorAll('*');
            for (var i = 0; i < all.length; i++) {
              var n = all[i];
              if (n === v) continue;
              if (chain.indexOf(n) !== -1) continue;
              if (n.contains(v)) continue;
              if (n.tagName === 'STYLE' || n.tagName === 'SCRIPT') continue;
              if (n.style.display !== 'none') {
                // 被我们隐藏掉的东西如果是底部横条，记一次日志（同一元素不重复刷）
                try {
                  if (!window.__opSeen) window.__opSeen = new WeakSet();
                  if (!window.__opSeen.has(n)) {
                    var r = n.getBoundingClientRect();
                    var cs = getComputedStyle(n);
                    var vh = window.innerHeight || 1;
                    if (r.width >= window.innerWidth * 0.4 &&
                        r.height >= 10 && r.height <= 260 &&
                        r.bottom >= vh * 0.7) {
                      window.__opSeen.add(n);
                      console.log('BAR_HIDDEN ' + JSON.stringify({
                        tag: n.tagName,
                        id: n.id || '',
                        cls: typeof n.className === 'string' ? n.className.slice(0, 120) : '',
                        rect: [Math.round(r.x), Math.round(r.y),
                               Math.round(r.width), Math.round(r.height)],
                        bg: cs.backgroundColor,
                        op: cs.opacity,
                        pos: cs.position,
                        z: cs.zIndex,
                        text: (n.innerText || '').slice(0, 60)
                      }));
                    }
                  }
                } catch (err) {}
                n.style.setProperty('display', 'none', 'important');
              }
            }
          }

          // 实测可视尺寸，按像素精确铺满（比 100vw/100vh 更稳）
          function fit(keep, v) {
            var w = document.documentElement.clientWidth ||
                    window.innerWidth || Math.round(screen.width);
            var h = document.documentElement.clientHeight ||
                    window.innerHeight || Math.round(screen.height);

            // 诊断：记录裁剪前后 keep / video 的真实尺寸，用来定位「画面小」
            var kb = keep.getBoundingClientRect();
            var vb = v ? v.getBoundingClientRect() : null;

            if (window.visualViewport) {
              w = Math.max(w, Math.round(window.visualViewport.width));
              h = Math.max(h, Math.round(window.visualViewport.height));
            }

            keep.style.setProperty('position', 'fixed', 'important');
            keep.style.setProperty('top', '0', 'important');
            keep.style.setProperty('left', '0', 'important');
            keep.style.setProperty('width', w + 'px', 'important');
            keep.style.setProperty('height', h + 'px', 'important');
            // 福建海博TV 等播放器会给 video 自己加 translate(-50%,-50%) 做居中，
            // 只清祖先的 transform 不够，会把画面推到左上角只露一部分（看起来像画面变小）
            keep.style.setProperty('transform', 'none', 'important');
            keep.style.setProperty('margin', '0', 'important');

            if (v) {
              v.style.setProperty('width', w + 'px', 'important');
              v.style.setProperty('height', h + 'px', 'important');
              v.style.setProperty('transform', 'none', 'important');
              v.style.setProperty('margin', '0', 'important');
              v.style.setProperty('object-fit', 'contain', 'important');
            }

            window.__opSize = [w, h];

            var fkey = w + 'x' + h;
            if (window.__opFitKey !== fkey) {
              window.__opFitKey = fkey;
              console.log('CCTV_FIT ' + JSON.stringify({
                keep: keep.tagName + '#' + (keep.id || '') + '.' +
                      (typeof keep.className === 'string' ? keep.className.slice(0, 80) : ''),
                keepBefore: [Math.round(kb.x), Math.round(kb.y),
                             Math.round(kb.width), Math.round(kb.height)],
                videoBefore: vb ? [Math.round(vb.x), Math.round(vb.y),
                                   Math.round(vb.width), Math.round(vb.height)] : null,
                videoAfter: v ? [Math.round(v.getBoundingClientRect().width),
                                 Math.round(v.getBoundingClientRect().height)] : null,
                viewport: [w, h],
                iframes: document.querySelectorAll('iframe').length
              }));
            }
          }

          function prune() {
            var keep = pickKeep();
            if (!keep) return;

            if (window.__opKeepEl && window.__opKeepEl !== keep) {
              window.__opKeepEl.classList.remove('__op_keep');
            }
            window.__opKeepEl = keep;
            keep.classList.add('__op_keep');

            // video.js 这类播放器自带控制条，CSS 之外再把 controls 关掉
            document.querySelectorAll('video').forEach(function (v) {
              if (v.controls) v.controls = false;
            });

            // 祖先上的 transform/filter 会让 position:fixed 失效
            var a = keep.parentElement;
            while (a && a !== document.body) {
              a.style.setProperty('transform', 'none', 'important');
              a.style.setProperty('filter', 'none', 'important');
              a = a.parentElement;
            }

            var el = keep;
            while (el && el.parentElement) {
              var p = el.parentElement;
              for (var i = 0; i < p.children.length; i++) {
                var c = p.children[i];
                if (c === el) continue;
                if (c.tagName === 'STYLE' || c.tagName === 'SCRIPT') continue;
                if (c.style.display !== 'none') {
                  c.style.setProperty('display', 'none', 'important');
                }
              }
              el = p;
            }

            hideExtras(keep);
            fit(keep, document.querySelector('video'));
            fitFrames();
          }

          // 有的官网把播放器放在同源 iframe 里（如福建海博TV），外层裁剪管不到里面，
          // 这里把 iframe 自身铺满，并把里面 video 也拉满；跨域 iframe 读不到就跳过。
          function fitFrames() {
            var fs = document.querySelectorAll('iframe');
            for (var i = 0; i < fs.length; i++) {
              var f = fs[i], d = null;
              try { d = f.contentDocument; } catch (e) { d = null; }
              if (!d || !d.documentElement) continue;
              try {
                var v = d.querySelector('video');
                if (!v) continue;
                d.documentElement.style.setProperty('overflow', 'hidden', 'important');
                if (d.body) d.body.style.setProperty('margin', '0', 'important');
                v.style.setProperty('width', '100%', 'important');
                v.style.setProperty('height', '100%', 'important');
                v.style.setProperty('object-fit', 'contain', 'important');
                f.style.setProperty('position', 'fixed', 'important');
                f.style.setProperty('top', '0', 'important');
                f.style.setProperty('left', '0', 'important');
                f.style.setProperty('width', '100vw', 'important');
                f.style.setProperty('height', '100vh', 'important');
              } catch (e) {}
            }
          }

          prune();

          // 尺寸变化（旋转、系统栏显隐）后重新计算
          if (!window.__opResizeHooked) {
            window.__opResizeHooked = true;
            window.addEventListener('resize', function () {
              setTimeout(prune, 150);
              setTimeout(prune, 600);
            });
            window.addEventListener('orientationchange', function () {
              setTimeout(prune, 300);
              setTimeout(prune, 900);
            });
          }

          // 点屏幕不再触发全量裁剪：以前每次点击都跑两遍 prune，
          // 页面节点多的时候就是一次明显卡顿。浮层交给 MutationObserver + 定时裁剪处理。

          if (window.__opObs) window.__opObs.disconnect();
          if (document.body) {
            // 合并短时间内的多次 DOM 变更，避免每来一个节点就全量 prune（页面掉帧的主因）
            window.__opObs = new MutationObserver(function () {
              if (window.__opObsTimer) return;
              window.__opObsTimer = setTimeout(function () {
                window.__opObsTimer = 0;
                prune();
              }, 300);
            });
            window.__opObs.observe(document.body, { childList: true, subtree: true });
          }

          if (window.__opTimer) clearInterval(window.__opTimer);
          window.__opTimer = setInterval(prune, 3000);

          // 探测底部横条
          function probeBars() {
            try {
              var vh = window.innerHeight || document.documentElement.clientHeight;
              if (!window.__opSeen) window.__opSeen = new WeakSet();
              var list = document.querySelectorAll('div,section,span,footer,p');
              for (var i = 0; i < list.length; i++) {
                var e = list[i];
                if (window.__opSeen.has(e)) continue;
                var r = e.getBoundingClientRect();
                var cs = getComputedStyle(e);
                if (r.width < window.innerWidth * 0.4) continue;
                if (r.height < 10 || r.height > 260) continue;
                if (r.bottom < vh * 0.7) continue;
                if (cs.display === 'none' || cs.visibility === 'hidden') continue;
                if (parseFloat(cs.opacity) < 0.05) continue;
                window.__opSeen.add(e);
                console.log('BAR_PROBE ' + JSON.stringify({
                  tag: e.tagName,
                  id: e.id || '',
                  cls: typeof e.className === 'string' ? e.className.slice(0, 120) : '',
                  rect: [Math.round(r.x), Math.round(r.y),
                         Math.round(r.width), Math.round(r.height)],
                  bg: cs.backgroundColor,
                  op: cs.opacity,
                  pos: cs.position,
                  z: cs.zIndex,
                  inKeep: !!(window.__opKeepEl && window.__opKeepEl.contains(e)),
                  text: (e.innerText || '').slice(0, 60)
                }));
              }
            } catch (err) {}
          }

          // 当前真实分辨率
          function probeQuality() {
            try {
              var v = document.querySelector('video');
              if (v) {
                var key = v.videoWidth + 'x' + v.videoHeight;
                if (key !== '0x0' && window.__opQKey !== key) {
                  window.__opQKey = key;
                  console.log('CCTV_Q ' + key);
                }
              }
              var root = document.getElementById('player');
              if (!root) return;
              if (!window.__opSeenQ) window.__opSeenQ = new WeakSet();
              var els = root.querySelectorAll('*');
              for (var i = 0; i < els.length && i < 400; i++) {
                var e = els[i];
                if (window.__opSeenQ.has(e)) continue;
                var t = (e.textContent || '').trim();
                if (!t || t.length > 6) continue;
                if (!/^(自动|标清|高清|超清|蓝光|流畅)$/.test(t)) continue;
                window.__opSeenQ.add(e);
                var r = e.getBoundingClientRect();
                console.log('BAR_QUALITY ' + JSON.stringify({
                  tag: e.tagName,
                  id: e.id || '',
                  cls: typeof e.className === 'string' ? e.className.slice(0, 100) : '',
                  text: t,
                  rect: [Math.round(r.x), Math.round(r.y), Math.round(r.width), Math.round(r.height)]
                }));
              }
            } catch (err) {}
          }
          if (window.__opProbe) clearInterval(window.__opProbe);
          window.__opProbe = setInterval(function () {
            // 北京时间这类整页 SPA 节点极多，全页扫描只会拖慢播放，直接跳过
            if (location.host.indexOf('btime.com') !== -1) return;
            probeBars();
            probeQuality();
          }, 6000);

          // 画面看门狗：用「已解码帧数」判断画面是否真的在动。
          // 有的频道（如 CCTV-5+ 电脑版）会出现音频在放、视频轨没解码、画面定格的情况，
          // 这里先 play() 自救，连续卡死就重载一次页面（30 秒内最多一次）。
          if (!window.__opWatch) {
            window.__opWatch = true;
            var lastFrames = -1, stalls = 0;
            setInterval(function () {
              try {
                // 已经返回列表（或未在播放），不要自动续播/重载
                if (!window.__opPlaying) return;
                var v = document.querySelector('video');
                if (!v) return;
                var q = v.getVideoPlaybackQuality ? v.getVideoPlaybackQuality() : null;
                var frames = q ? q.totalVideoFrames
                              : (v.webkitDecodedFrameCount || 0);
                console.log('CCTV_FRAME ' + JSON.stringify({
                  t: Math.round(v.currentTime * 10) / 10,
                  rs: v.readyState,
                  p: v.paused,
                  frames: frames,
                  dropped: q ? q.droppedVideoFrames : 0,
                  size: v.videoWidth + 'x' + v.videoHeight,
                  err: v.error ? v.error.code : 0
                }));
                if (v.paused) {
                  try { v.play(); } catch (e) {}
                  return;
                }
                if (frames > lastFrames) {
                  stalls = 0;
                } else {
                  stalls++;
                  if (stalls === 3) { try { v.play(); } catch (e) {} }
                  // 有元数据却一直不出帧（rs>=1），约 15 秒就自救重载；
                  // 还在 rs=0 的纯加载阶段放宽到 36 秒，避免误判
                  var limit = v.readyState >= 1 ? 5 : 12;
                  if (stalls >= limit) {
                    stalls = 0;
                    var now = Date.now();
                    var lastReload = +(sessionStorage.getItem('__opReloadAt') || 0);
                    var reloads = +(sessionStorage.getItem('__opReloads') || 0);
                    // 同一个页面最多重载 3 次，避免个别频道（如只有 AV1 流的 CCTV-5+）无限重载
                    if (reloads < 3 && now - lastReload > 15000) {
                      sessionStorage.setItem('__opReloadAt', now);
                      sessionStorage.setItem('__opReloads', reloads + 1);
                      try { location.reload(); } catch (e) {}
                    }
                  }
                }
                lastFrames = frames;
              } catch (e) {}
            }, 3000);
          }

          return 'ok';
        })();
        """

        // 轮询时顺手 play()，让缓冲尽早开始
        // 返回：'1' 已出画；'2' 播放器报 SRC_NOT_SUPPORTED（页面取不到流）；'0' 还没就绪
        private const val READY_JS =
            "(function(){var v=document.querySelector('#player video') || " +
                    "document.querySelector('video');" +
                    "if(!v)return '0';" +
                    "if(v.videoWidth > 0){try{if(v.paused)v.play();}catch(e){}return '1';}" +
                    "var s=v.currentSrc||v.src||'';" +
                    "if(!s)return '0';" +
                    "try{if(v.paused)v.play();}catch(e){}" +
                    "if(v.error && v.error.code === 4)return '2';" +
                    "return '0';})()"

        private const val PLAY_JS =
            "(function(){var v=document.querySelector('video');" +
                    "if(!v)return 'none';try{v.muted=false;}catch(e){}" +
                    "try{v.play();}catch(e){}" +
                    "return v.paused?'paused':'playing';})()"

        private const val PAUSE_JS =
            "(function(){var v=document.querySelector('video');" +
                    "if(v){try{v.pause();}catch(e){}}return 'ok';})()"

        // 返回列表：关掉播放态标志、静音并暂停所有 video，避免后台继续出声
        private const val STOP_JS =
            "(function(){window.__opPlaying=false;window.__opStall=0;" +
                    "var vs=document.querySelectorAll('video');" +
                    "for(var i=0;i<vs.length;i++){var v=vs[i];" +
                    "try{v.muted=true;}catch(e){}" +
                    "try{v.pause();}catch(e){}}return 'ok';})()"

        // 预加载页面静音：页面自动播放时不吵，视频继续缓冲，点开即可秒出画
        private const val WARM_JS =
            "(function(){window.__opPlaying=false;" +
                    "var vs=document.querySelectorAll('video');" +
                    "for(var i=0;i<vs.length;i++){try{vs[i].muted=true;}catch(e){}}return 'ok';})()"

        // CCTV 的直播播放器会优先选 HEVC（脚本里就有 hev1.2.4.L120.90 的探测）。
        // 这个 WebView 对 HEVC 是「声称支持、实际解不出来」：音频能走，视频轨不建解码器，
        // 画面定在第一帧、声音也跟着卡（CCTV-5+ 就是这样）。这里把 HEVC 屏蔽，逼它回落 H.264。
        private const val CAP_JS = """
        (function () {
          // 这台设备的 WebView 解不了 HEVC/AV1，却还声称支持，导致播放器选了不支持的流，
          // 画面卡在第一帧、声音跟着卡（CCTV-5+ 就是 AV1）。把它们都报成不支持，逼它回落。
          var re = /hvc1|hev1|hvc|hevc|dvh|av01|av1/i;
          try {
            var MS = window.MediaSource;
            if (MS && MS.isTypeSupported && !MS.__opCap) {
              var orig = MS.isTypeSupported;
              MS.isTypeSupported = function (t) {
                if (re.test(String(t))) {
                  console.log('CCTV_CAPQ ' + t);
                  return false;
                }
                return orig.call(MS, t);
              };
              MS.__opCap = 1;
              console.log('CCTV_CAP ' + JSON.stringify({
                hevc: orig.call(MS, 'video/mp4; codecs="hev1.2.4.L120.90"'),
                avc: orig.call(MS, 'video/mp4; codecs="avc1.64001f"'),
                av01: orig.call(MS, 'video/mp4; codecs="av01.0.05M.08"')
              }));
            }
          } catch (e) {}
          try {
            var proto = HTMLMediaElement.prototype;
            if (proto.canPlayType && !proto.canPlayType.__opCap) {
              var orig2 = proto.canPlayType;
              var fn = function (t) {
                if (re.test(String(t))) {
                  console.log('CCTV_CAPQ canPlayType ' + t);
                  return '';
                }
                return orig2.apply(this, arguments);
              };
              fn.__opCap = 1;
              proto.canPlayType = fn;
            }
          } catch (e) {}
          return 'cap';
        })();
        """

        // 读 video 的实际画面高度，换算成清晰度档位
        private const val RES_JS = """
        (function () {
          var v = document.querySelector('video');
          if (!v || !v.videoWidth || !v.videoHeight) return '';
          var h = v.videoHeight;
          if (h >= 2000) return '4K';
          if (h >= 1400) return '2K';
          if (h >= 1000) return '蓝光 1080p';
          if (h >= 700) return  '超清 720p';
          if (h >= 500) return  '高清 540p';
          return '标清';
        })()
        """

        // 取页面节目单里「正在直播」的节目名，如「寻古中国-丝绸记4」
        private const val PROG_JS = """        (function () {
          function clean(t) { return (t || '').replace(/\s+/g, ' ').trim(); }
          function parse(t) {
            t = clean(t);
            if (t.indexOf('直播中') < 0) return '';
            t = t.replace(/^\s*\d{1,2}:\d{2}\s*/, '');
            t = t.replace(/直播中.*$/, '').trim();
            return t;
          }
          var lis = document.querySelectorAll('li.cur');
          for (var i = 0; i < lis.length; i++) {
            var p = parse(lis[i].innerText);
            if (p) return p;
          }
          var all = document.querySelectorAll('li');
          for (var j = 0; j < all.length; j++) {
            var u = clean(all[j].innerText);
            if (/^\d{1,2}:\d{2}/.test(u)) {
              var q = parse(u);
              if (q) return q;
            }
          }
          return '';
        })()
        """

        // 诊断用：把「当前节目名」可能所在的节点打出来
        private const val PROG_DUMP_JS = """
        (function () {
          function info(e) {
            return {
              tag: e.tagName,
              id: e.id || '',
              cls: (typeof e.className === 'string' ? e.className : '').slice(0, 80),
              text: (e.innerText || '').replace(/\s+/g, ' ').trim().slice(0, 40)
            };
          }
          var out = { title: document.title };

          var bar = document.getElementById('control_bar_player');
          out.barText = bar
            ? (bar.innerText || '').replace(/\s+/g, ' ').trim().slice(0, 200)
            : null;

          // 整个页面可见文本样本，兜底用
          out.bodyText = (document.body.innerText || '')
            .replace(/\s+/g, ' ').trim().slice(0, 400);

          // 带「直播中」标记的节点
          var live = [];
          var all = document.querySelectorAll('div,span,li,p,a,em');
          for (var i = 0; i < all.length && live.length < 8; i++) {
            var t = all[i].innerText || '';
            if (t.indexOf('直播中') >= 0 && t.length < 40) live.push(info(all[i]));
          }
          out.liveMark = live;

          // 节目单里带 cur/on/active/play 类名的节点
          var cur = [];
          var cand = document.querySelectorAll(
            '[class*="cur"],[class*="active"],[class*="playing"],[class*="now"]'
          );
          for (var j = 0; j < cand.length && cur.length < 15; j++) {
            var ct = (cand[j].innerText || '').replace(/\s+/g, ' ').trim();
            if (ct && ct.length < 60) cur.push(info(cand[j]));
          }
          out.cur = cur;

          // 标题 / 节目名相关类名
          var names = [];
          var nc = document.querySelectorAll(
            '[class*="title"],[class*="program"],[class*="name"],[class*="tit"]'
          );
          for (var k = 0; k < nc.length && names.length < 20; k++) {
            var nt = (nc[k].innerText || '').replace(/\s+/g, ' ').trim();
            if (nt && nt.length >= 2 && nt.length < 50) names.push(info(nc[k]));
          }
          out.names = names;

          return JSON.stringify(out);
        })()
        """

        // 把页面结构打印成 JSON，方便日志里看
        private const val DOM_DUMP_JS = """
        (function () {
          function info(e) {
            var r = e.getBoundingClientRect();
            var cs = getComputedStyle(e);
            var o = {
              tag: e.tagName,
              id: e.id || '',
              cls: (typeof e.className === 'string' ? e.className : ''),
              x: Math.round(r.x), y: Math.round(r.y),
              w: Math.round(r.width), h: Math.round(r.height),
              display: cs.display,
              position: cs.position,
              z: cs.zIndex
            };
            if (e.tagName === 'IFRAME') o.src = e.src;
            return o;
          }

          var out = {};
          out.url = location.href;
          out.viewport = [window.innerWidth, window.innerHeight];
          out.appliedSize = window.__opSize || null;

          out.videos = Array.from(document.querySelectorAll('video')).map(function (v) {
            var o = info(v);
            o.videoWidth = v.videoWidth;
            o.videoHeight = v.videoHeight;
            o.controls = v.controls;
            o.paused = v.paused;
            o.currentSrc = (v.currentSrc || '').slice(0, 120);
            o.chain = [];
            var e = v;
            while (e && e !== document.body) {
              o.chain.push(e.tagName + '#' + (e.id || '') + '.' +
                (typeof e.className === 'string' ? e.className : ''));
              e = e.parentElement;
            }
            return o;
          });

          // 播放器在 iframe 里时，上面的 videos 会是空的：这里把 iframe 的地址和尺寸也打出来
          out.iframes = Array.from(document.querySelectorAll('iframe')).slice(0, 6)
            .map(function (f) {
              var o = info(f);
              o.src = (f.src || '').slice(0, 160);
              return o;
            });

          out.bodyChildren = Array.from(document.body.children).map(info);

          out.bottomBars = Array.from(document.querySelectorAll('div,section,span,footer,p'))
            .filter(function (e) {
              var r = e.getBoundingClientRect();
              var cs = getComputedStyle(e);
              return r.width >= window.innerWidth * 0.4 &&
                     r.height >= 10 && r.height <= 260 &&
                     r.bottom >= window.innerHeight * 0.7 &&
                     cs.display !== 'none' &&
                     cs.visibility !== 'hidden' &&
                     parseFloat(cs.opacity) >= 0.05;
            })
            .slice(0, 20)
            .map(function (e) {
              var o = info(e);
              var cs = getComputedStyle(e);
              o.bg = cs.backgroundColor;
              o.opacity = cs.opacity;
              o.inKeep = !!(window.__opKeepEl && window.__opKeepEl.contains(e));
              o.text = (e.innerText || '').slice(0, 60);
              return o;
            });

          // 盖在画面上的浮层：用来看还有哪些东西没被裁掉（如标题条、悬浮按钮、广告）
          out.overlays = Array.from(document.querySelectorAll('div,section,header,footer,nav,ul'))
            .filter(function (e) {
              var r = e.getBoundingClientRect();
              var cs = getComputedStyle(e);
              return r.width * r.height >= window.innerWidth * window.innerHeight * 0.08 &&
                     cs.display !== 'none' &&
                     cs.visibility !== 'hidden' &&
                     parseFloat(cs.opacity) >= 0.05 &&
                     cs.position !== 'static';
            })
            .slice(0, 30)
            .map(function (e) {
              var o = info(e);
              var cs = getComputedStyle(e);
              o.opacity = cs.opacity;
              o.bg = cs.backgroundColor;
              o.pe = cs.pointerEvents;
              o.inKeep = !!(window.__opKeepEl && window.__opKeepEl.contains(e));
              o.text = (e.innerText || '').slice(0, 50);
              return o;
            });

          out.keep = window.__opKeepEl ? info(window.__opKeepEl) : null;

          return JSON.stringify(out);
        })()
        """
    }
}

/**
 * 用户 CSS loader 的原生复刻（保证顺滑）：
 * 48px 圆、整体 rotateZ(45°)，白色 rotateX(70°)、橙色 rotateY(70°)，
 * box-shadow 0.2em（≈3.2px）沿 8 个点位 1s 线性循环，橙色延迟 0.4s。
 */
private class CssLoaderView(context: android.content.Context) : View(context) {

    private val density = resources.displayMetrics.density
    private val radiusPx = 24f * density                    // 48px 圆的半径
    private val offsetPx = 3.2f * density                   // 0.2em
    private val squash =
        kotlin.math.cos(Math.toRadians(70.0)).toFloat()     // ≈0.342
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private var progress = 0f

    private val animator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1000L
        repeatCount = android.animation.ValueAnimator.INFINITE
        interpolator = android.view.animation.LinearInterpolator()
        addUpdateListener {
            progress = it.animatedValue as Float
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (visibility == View.VISIBLE && !animator.isRunning) animator.start()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        // 加载层隐藏时停掉动画
        if (visibility == View.VISIBLE) {
            if (!animator.isRunning) animator.start()
        } else {
            animator.cancel()
        }
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        canvas.save()
        canvas.translate(width / 2f, height / 2f)
        canvas.rotate(45f)

        // 白色弧：rotateX(70deg)
        val w = offsetAt(progress)
        canvas.save()
        canvas.scale(1f, squash)
        paint.color = Color.WHITE
        drawCrescent(canvas, w[0], w[1])
        canvas.restore()

        // 橙色弧：rotateY(70deg)，延迟 0.4s
        val o = offsetAt(progress + 0.4f)
        canvas.save()
        canvas.scale(squash, 1f)
        paint.color = 0xFFFF3D00.toInt()
        drawCrescent(canvas, o[0], o[1])
        canvas.restore()

        canvas.restore()
    }

    /**
     * box-shadow 只保留圆框之外的那部分：
     * 偏移后的整圆 减去 原位置的圆，得到一条细月牙（弧线）。
     */
    private fun drawCrescent(canvas: android.graphics.Canvas, dx: Float, dy: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.KITKAT) {
            // API 18 没有 Path.op（19 才有），用加粗圆环模拟月牙，效果相近
            val ring = android.graphics.Paint(paint).apply {
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = radiusPx * 0.32f
                strokeCap = android.graphics.Paint.Cap.ROUND
            }
            canvas.drawCircle(dx, dy, radiusPx, ring)
            return
        }
        val shadow = android.graphics.Path().apply {
            addCircle(dx, dy, radiusPx, android.graphics.Path.Direction.CW)
        }
        val box = android.graphics.Path().apply {
            addCircle(0f, 0f, radiusPx, android.graphics.Path.Direction.CW)
        }
        shadow.op(box, android.graphics.Path.Op.DIFFERENCE)
        canvas.drawPath(shadow, paint)
    }

    // 对应 @keyframes spin 的 8 个点位，线性插值
    private fun offsetAt(p: Float): FloatArray {
        val phase = ((p % 1f) + 1f) % 1f
        var i = 0
        while (i < KEYS_T.size - 2 && phase >= KEYS_T[i + 1]) i++
        val span = KEYS_T[i + 1] - KEYS_T[i]
        val f = if (span <= 0f) 0f else (phase - KEYS_T[i]) / span
        val x = KEYS_X[i] + (KEYS_X[i + 1] - KEYS_X[i]) * f
        val y = KEYS_Y[i] + (KEYS_Y[i + 1] - KEYS_Y[i]) * f
        return floatArrayOf(x * offsetPx, y * offsetPx)
    }

    companion object {
        private val KEYS_T = floatArrayOf(0f, .12f, .25f, .37f, .5f, .62f, .75f, .87f, 1f)
        private val KEYS_X = floatArrayOf(1f, 1f, 0f, -1f, -1f, -1f, 0f, 1f, 1f)
        private val KEYS_Y = floatArrayOf(0f, 1f, 1f, 1f, 0f, -1f, -1f, -1f, 0f)
    }
}
