package com.video.myvideo

import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.google.android.exoplayer2.DefaultLoadControl
import com.google.android.exoplayer2.ExoPlayer
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.analytics.AnalyticsListener
import com.google.android.exoplayer2.audio.AudioAttributes
import com.google.android.exoplayer2.source.ProgressiveMediaSource
import com.google.android.exoplayer2.source.hls.HlsMediaSource
import com.google.android.exoplayer2.upstream.DefaultHttpDataSource

/**
 * CCTV 原生播放页：不经过 WebView / MSE。
 *
 * 链路：本机 [LocalHlsServer]（127.0.0.1）拉流并 TEA 解密
 *      → ExoPlayer 2 播放本地 m3u8。
 *
 * 为什么不用系统 MediaPlayer：4.3 的 HLS 实现起播要攒十几秒、窗口滑动时会跳播；
 * 也不用 media3：它在 API 18 依赖不到部分系统 API，PlayerView 会因 CaptioningManager 直接崩。
 * ExoPlayer 2 最后一个版本（2.19.1）仍支持 API 16，缓冲策略可控，这里只把画面接到 SurfaceView。
 */
class NativeLiveActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private lateinit var host: FrameLayout
    private lateinit var hint: TextView
    private lateinit var surface: SurfaceView

    /** ExoPlayer 2 内核；与系统 MediaPlayer 二选一，由全局设置决定 */
    private var exoPlayer: ExoPlayer? = null

    /** 系统 MediaPlayer 内核（老方案） */
    private var mediaPlayer: android.media.MediaPlayer? = null

    private val playing: Boolean get() = exoPlayer != null || mediaPlayer != null

    private var server: LocalHlsServer? = null
    private val main = Handler(Looper.getMainLooper())

    private var surfaceReady = false
    private var sourceReady = false
    private var started = false
    private var retries = 0
    private var channelId = "cctv1"
    private var channelName = "CCTV"

    /** 诊断用：直接播本地 TS 文件时的地址 */
    private var fileUrl: String? = null

    /** 央视频频道 pid（CCTV-16 走该源） */
    private var yspPid: String? = null

    // ---------------- 清晰度 / 播放器 ----------------

    private class QualityOption(val code: String, val label: String)

    /** 菜单项：清晰度档位或播放器内核 */
    private class MenuEntry(val label: String, val code: String, val isEngine: Boolean)

    /** 央视频档位（fhd/shd/hd/sd），普通 CCTV 频道不用 */
    private var yspDefn = DEFAULT_YSP_DEFN

    /** 普通 CCTV 频道档位（td/ud/hd/md） */
    private var hlsQuality = DEFAULT_HLS_QUALITY

    /** 全局播放器内核：exo / system */
    private var engine = DEFAULT_ENGINE

    /** ExoPlayer 起播失败后已自动切到系统播放器（本次播放页只切一次，避免来回跳） */
    private var autoSwitchedToSystem = false

    /** 是否已持有音频焦点（开机自启时部分盒子不主动要焦点会没声音） */
    private var audioFocusHeld = false

    private var qualityOptions: List<QualityOption> = emptyList()
    private var menuEntries: List<MenuEntry> = emptyList()
    private var menuIndex = 0
    private var menuPanel: LinearLayout? = null
    private val menuItems = ArrayList<TextView>()

    /** 是否走央视频源（决定档位代码和取流方式） */
    private val isYsp: Boolean get() = !yspPid.isNullOrEmpty()

    /** 齐鲁网 / 芒果 TV 这类明码 HLS 直链频道 */
    private val isOtherStream: Boolean get() = OtherStreamResolver.supports(channelId)

    /** 播放页内上下换台的频道列表（由列表页按当前分栏传进来） */
    private var switchSlugs: Array<String> = emptyArray()
    private var switchNames: Array<String> = emptyArray()
    private var switchPids: Array<String> = emptyArray()
    /** 简洁模式下每个频道所属的分类序号，以及分类名称（CCTV / 地方频道 / 其他 / 动画片） */
    private var switchGroupOf: IntArray = IntArray(0)
    private var switchGroupNames: Array<String> = emptyArray()
    private var switchIndex = 0
    /** 换台重建期间忽略重复按键 */
    private var switching = false
    /** 简洁模式下连续自动切台的次数，防止所有频道都失败时无限循环 */
    private var failoverCount = 0
    /** 返回键「再按一次」状态：第一次提示，第二次弹退出确认 */
    private var backArmed = false
    private val backDisarm = Runnable { backArmed = false }

    /** 简洁模式：按 OK 出左侧频道导航 */
    private var simpleMode = false
    /** 简洁模式：左侧分类 + 右侧频道两栏导航；模式切换放在最上面 */
    private var navPanel: View? = null
    private var navChanScroll: ScrollView? = null
    private var navChanCol: LinearLayout? = null
    /** 0=左栏分类，1=右栏频道 */
    private var navPane = 1
    /** 左栏：0=原生模式，1..=各分类 */
    private var navCatIndex = 0
    /** 右栏：当前分类里的频道序号 */
    private var navChanIndex = 0
    private val navCatItems = ArrayList<TextView>()
    private val navChanItems = ArrayList<TextView>()
    /** 每个分类包含的频道下标（对应 switchNames） */
    private var navGroupChannels: List<List<Int>> = emptyList()
    /** 左栏每一项对应的分类序号，-1 表示「原生模式」 */
    private var navCatGroups: List<Int> = emptyList()

    /** 右上角日期时间浮层：按功能键时出现、几秒后自动隐藏（仿盒子自带的时间 OSD） */
    private var clockView: TextView? = null
    private val clockTick = object : Runnable {
        override fun run() {
            val v = clockView ?: return
            if (v.visibility != View.VISIBLE) return
            v.text = clockText()
            main.postDelayed(this, 1000L)
        }
    }
    private val clockHide = Runnable {
        clockView?.visibility = View.GONE
        main.removeCallbacks(clockTick)
    }

    /** 时间点：进入页面、开始加载、准备完成，用于打印各阶段耗时 */
    private var createAt = 0L
    private var playAt = 0L
    private var preparedAt = 0L

    /** 诊断：累计丢帧数 / 音频欠载次数，判断卡顿来自解码能力还是缓冲不足 */
    private var droppedFrames = 0L
    private var audioUnderruns = 0

    /** 诊断用：列表点击时刻（MainActivity 传进来）、本地代理启动时刻、首片可用时刻 */
    private var clickAt = 0L
    private var serverAt = 0L
    private var sourceAt = 0L

    /** 加载提示的秒数计数与文案前缀 */
    private var loadSec = 0
    private var loadingPrefix = "正在为您加载"

    private val loadTick = object : Runnable {
        override fun run() {
            if (started || isFinishing) return
            loadSec++
            updateLoadingHint()
            main.postDelayed(this, 1000)
        }
    }

    /** 每 10 秒打印一次播放位置，方便一眼看出是否卡住 */
    private val heartbeat = object : Runnable {
        override fun run() {
            val ep = exoPlayer
            val mp = mediaPlayer
            if (ep == null && mp == null) return
            if (started) {
                val pos = try {
                    ep?.currentPosition ?: mp?.currentPosition ?: -1
                } catch (_: Throwable) { -1 }
                val buffered = try { ep?.totalBufferedDuration ?: -1L } catch (_: Throwable) { -1L }
                Log.i(
                    TAG,
                    "$channelId 播放中 位置=${pos}ms 缓冲=${buffered}ms " +
                        "丢帧=$droppedFrames 音频欠载=$audioUnderruns " +
                        "内核=${if (ep != null) "exo" else "system"} 总耗时=${System.currentTimeMillis() - playAt}ms"
                )
            }
            main.postDelayed(this, 10_000)
        }
    }

    /**
     * 起播看门狗：这台盒子偶发 ExoPlayer 卡在首片加载（加载中永远 true、不出画也不报错）。
     * 12 秒还没出第一帧且没切过内核，就直接换系统播放器，避免用户对着「正在加载」干等。
     */
    private val startWatchdog = object : Runnable {
        override fun run() {
            if (isFinishing || started || !playing) return
            if (!autoSwitchedToSystem && engine == ENGINE_EXO) {
                autoSwitchedToSystem = true
                engine = ENGINE_SYSTEM
                retries = 0
                Log.w(TAG, "$channelId 起播 12 秒未出画，自动切换系统播放器重试")
                restartLater()
            } else {
                Log.w(TAG, "$channelId 起播 12 秒仍未出画 内核=$engine")
                // 简洁模式：这个台起不来就直接换下一个
                if (!simpleFailover()) showErrorHint("起播超时，按返回键退出后重试")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 以进入页面时刻为基准统计总耗时
        createAt = System.currentTimeMillis()
        channelId = intent.getStringExtra(EXTRA_CHANNEL) ?: "cctv1"
        channelName = intent.getStringExtra(EXTRA_NAME) ?: channelId
        clickAt = intent.getLongExtra(EXTRA_CLICK_AT, 0L).takeIf { it > 0L } ?: createAt
        // 诊断期打开 ExoPlayer 内部日志：卡在首片加载时要靠 HlsMediaChunk/Loader 的日志定位
        if (DIAG_VERBOSE_EXO) {
            com.google.android.exoplayer2.util.Log.setLogLevel(
                com.google.android.exoplayer2.util.Log.LOG_LEVEL_ALL
            )
        }
        // 播放页内上下换台用的频道列表
        switchSlugs = intent.getStringArrayExtra(EXTRA_SWITCH_SLUGS) ?: emptyArray()
        switchNames = intent.getStringArrayExtra(EXTRA_SWITCH_NAMES) ?: emptyArray()
        switchPids = intent.getStringArrayExtra(EXTRA_SWITCH_PIDS) ?: emptyArray()
        switchGroupOf = intent.getIntArrayExtra(EXTRA_SWITCH_GROUP_OF) ?: IntArray(0)
        switchGroupNames = intent.getStringArrayExtra(EXTRA_SWITCH_GROUP_NAMES) ?: emptyArray()
        failoverCount = intent.getIntExtra(EXTRA_FAILOVER_COUNT, 0)
        switchIndex = intent.getIntExtra(EXTRA_SWITCH_INDEX, -1)
        if (switchIndex !in switchSlugs.indices) {
            switchIndex = switchSlugs.indexOf(channelId).coerceAtLeast(0)
        }
        Log.i(
            TAG,
            "$channelId 进入播放页 点击→页面创建=${createAt - clickAt}ms"
        )
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        enterFullscreen()

        setContentView(R.layout.activity_native_live)
        host = findViewById(R.id.nativePlayerHost)
        hint = findViewById(R.id.tvNativeHint)
        // 加载提示：红色、加粗、字号约为页面高度的 30%
        hint.setTextColor(0xFFFF2D2D.toInt())
        hint.setTypeface(Typeface.DEFAULT_BOLD)
        hint.maxLines = 1

        // CCTV-16 官方 AV1 源解不了；有 explicitUrl 或 yspPid 时改走央视频 H.264 + wasm 解密
        val explicitUrl = intent.getStringExtra(EXTRA_URL)
        yspPid = intent.getStringExtra(EXTRA_YSP_PID)
        initQuality()
        if (channelId == "cctv16" && explicitUrl.isNullOrEmpty() && yspPid.isNullOrEmpty()) {
            hint.text = "CCTV-16 采用 AV1 编码，本机无法解码画面"
            fitHintText(hint.text.toString())
            Log.w(TAG, "$channelId AV1 编码，本机不支持，直接提示")
            return
        }

        showLoadingHint()

        // 诊断用：直接播本地 TS 文件，不经过本地 HLS 代理
        if (!explicitUrl.isNullOrEmpty() && explicitUrl.startsWith("file://")) {
            fileUrl = explicitUrl
            sourceReady = true
        }

        surface = SurfaceView(this)
        surface.holder.addCallback(this)
        host.addView(surface, FrameLayout.LayoutParams(-1, -1))
        buildQualityMenu()
        simpleMode = getSharedPreferences(PREF, MODE_PRIVATE)
            .getString(MainActivity.KEY_UI_MODE, MainActivity.MODE_NORMAL) == MainActivity.MODE_SIMPLE
        if (simpleMode) buildChannelNav()
        buildClockOverlay()

        if (explicitUrl.isNullOrEmpty() && isOtherStream) {
            // 山东少儿 / 金鹰卡通：地址带时效签名，必须在播放页现取
            Thread({
                val u = OtherStreamResolver.resolve(applicationContext, channelId)
                Log.i(TAG, "$channelId 取流完成 耗时=${System.currentTimeMillis() - createAt}ms")
                runOnUiThread {
                    if (isFinishing) return@runOnUiThread
                    if (u.isNullOrEmpty()) {
                        if (!simpleFailover()) showErrorHint("直播源解析失败，请稍后重试")
                        Log.w(TAG, "$channelId 直链解析失败")
                    } else {
                        startServer(u)
                    }
                }
            }, "other-resolve").start()
            return
        }

        if (explicitUrl.isNullOrEmpty() && !yspPid.isNullOrEmpty()) {
            // 只有 CCTV-16 有预热实例；卫视等其它央视频频道按需现取
            val warm = if (ChannelPrewarm.ENABLED && channelId == "cctv16" && yspDefn == DEFAULT_YSP_DEFN) YspPrewarm.get() else null
            if (warm != null) {
                Log.i(TAG, "$channelId 命中预热实例 耗时=${System.currentTimeMillis() - createAt}ms")
                startServer(null)
                return
            }
            if (channelId == "cctv16" && YspPrewarm.get() != null) YspPrewarm.shutdown()
            // 先原生换取央视频 H.264 地址，再启动本地代理（通常已命中地址缓存）
            // 秒数继续往上走，不重置（否则会再显示一次「1秒」）
            Thread({
                val u = YangshipinApi.resolveLiveUrl(
                    yspPid!!,
                    cnlid = YangshipinApi.cnlidFor(yspPid!!),
                    defn = yspDefn
                )
                Log.i(TAG, "$channelId 取流完成 档位=$yspDefn 耗时=${System.currentTimeMillis() - createAt}ms")
                runOnUiThread {
                    if (isFinishing) return@runOnUiThread
                    if (u.isNullOrEmpty()) {
                        if (!simpleFailover()) showErrorHint("央视频取流失败，请稍后重试")
                        Log.w(TAG, "$channelId 央视频取流失败")
                    } else {
                        startServer(u)
                    }
                }
            }, "ysp-resolve").start()
            return
        }

        startServer(explicitUrl)
    }

    private fun startServer(url: String?) {
        if (fileUrl != null) {
            maybeStart()
            return
        }
        val s: LocalHlsServer
        if (isOtherStream) {
            // 齐鲁网 / 芒果 TV：明码 HLS，只做本地转发（带 Referer），不解密
            s = LocalHlsServer(
                channelId = channelId,
                quality = "",
                explicitUrl = url,
                plainHls = true,
                referer = OtherStreamResolver.refererFor(channelId),
                appContext = applicationContext
            )
        } else if (isYsp) {
            // CCTV-16 在默认档位时可以复用 App 启动时的预热实例；
            // 卫视等其它央视频频道自带地址，单独建一个本地代理
            val canWarm = ChannelPrewarm.ENABLED && channelId == "cctv16" && yspDefn == DEFAULT_YSP_DEFN
            s = if (canWarm) {
                YspPrewarm.get() ?: url?.let { YspPrewarm.obtain(this, it) }
            } else {
                url?.let { buildYspServer(it) }
            } ?: run {
                if (!simpleFailover()) showErrorHint("央视频取流失败，请稍后重试")
                return
            }
        } else {
            // 首页预热过同一个频道且档位一致时直接复用，省掉取流和等首片的时间
            if (hlsQuality != DEFAULT_HLS_QUALITY) ChannelPrewarm.shutdown()
            s = (if (ChannelPrewarm.ENABLED && hlsQuality == DEFAULT_HLS_QUALITY) ChannelPrewarm.take(channelId) else null)
                ?: LocalHlsServer(
                    channelId = channelId,
                    quality = hlsQuality,
                    explicitUrl = url,
                    useYspDecryptor = false,
                    appContext = applicationContext
                )
        }
        server = s
        serverAt = System.currentTimeMillis()
        if (!s.isRunning) {
            s.start()
        }
        Log.i(
            TAG,
            "$channelId 本地代理=${s.playlistUrl} running=${s.isRunning} " +
                "创建→代理启动=${serverAt - createAt}ms 从点击=${serverAt - clickAt}ms"
        )
        if (!s.isRunning) {
            if (!simpleFailover()) showErrorHint("本地播放服务启动失败，按返回键退出后重试")
            return
        }
        waitForSource(0)
    }

    /** 等本地代理解出第一片再起播 */
    private fun waitForSource(attempt: Int) {
        if (isFinishing) return
        val s = server ?: return
        // 至少攒 3 片（系统播放器按经验要 4 片约 16 秒）再起播：只有 1 片时播放器吃完
        // 就得等下一次播放列表刷新，容易触发 ExoPlayer 的 "Playback stuck"（ERROR_CODE_TIMEOUT）。
        // 上游只给一两片时最多等 6 秒兜底，避免一直起不来。
        val need = if (engine == ENGINE_SYSTEM) 4 else 3
        val enough = s.readyCount >= need || (attempt >= 60 && s.isReady)
        if (enough) {
            sourceReady = true
            sourceAt = System.currentTimeMillis()
            Log.i(
                TAG,
                "$channelId 分片就绪 ${s.readyCount}片 代理启动→就绪=${sourceAt - serverAt}ms " +
                    "创建→就绪=${sourceAt - createAt}ms 点击→就绪=${sourceAt - clickAt}ms"
            )
            maybeStart()
            return
        }
        if (attempt >= 80) { // 20 秒还拿不到流
            if (!simpleFailover()) showErrorHint("直播源准备超时，按返回键退出后重试")
            return
        }
        main.postDelayed({ waitForSource(attempt + 1) }, 100)
    }

    // ---------------- 清晰度切换 ----------------

    /** 按频道类型准备档位列表，并读取上次选择和全局播放器设置 */
    private fun initQuality() {
        qualityOptions = if (isOtherStream) {
            // 直链频道只有一档，不给清晰度选项
            emptyList()
        } else if (isYsp) {
            listOf(
                QualityOption("fhd", "1080P"),
                QualityOption("shd", "720P"),
                QualityOption("hd", "高清"),
                QualityOption("sd", "标清")
            )
        } else {
            listOf(
                QualityOption("td", "超清"),
                QualityOption("ud", "高清"),
                QualityOption("hd", "标清"),
                QualityOption("md", "流畅")
            )
        }
        val prefs = getSharedPreferences(PREF, MODE_PRIVATE)
        if (isYsp && channelId != "cctv16" && !prefs.getBoolean(KEY_SAT_QUALITY_MIGRATED, false)) {
            // 卫视以前默认 1080P：wasm 解密在这台 4.3 盒子上跟不上实时码率
            // （一片 6~8 秒要解 12~20 秒），缓冲必然被吃空、然后一直重连。
            // 这里一次性清掉旧档位记忆，让卫视按新的默认档位起播。
            val ed = prefs.edit()
            prefs.all.keys.filter { it.startsWith("native_quality_sat_") }.forEach { ed.remove(it) }
            ed.putBoolean(KEY_SAT_QUALITY_MIGRATED, true).apply()
        }
        val saved = prefs.getString(qualityKey(), null)
        if (isYsp) {
            val defn = if (channelId == "cctv16") DEFAULT_YSP_DEFN else DEFAULT_SAT_DEFN
            yspDefn = saved?.takeIf { c -> qualityOptions.any { it.code == c } } ?: defn
        } else {
            hlsQuality = saved?.takeIf { c -> qualityOptions.any { it.code == c } } ?: DEFAULT_HLS_QUALITY
        }
        engine = prefs.getString(KEY_ENGINE, DEFAULT_ENGINE)
            ?.takeIf { it == ENGINE_EXO || it == ENGINE_SYSTEM } ?: DEFAULT_ENGINE
        // 旧版本可能存过已删除的内核（vlc/wlmedia），统一改写成当前默认内核
        if (prefs.getString(KEY_ENGINE, null) != engine) {
            prefs.edit().putString(KEY_ENGINE, engine).apply()
        }

        menuEntries = qualityOptions.map { MenuEntry(it.label, it.code, false) } +
            listOf(
                MenuEntry("ExoPlayer", ENGINE_EXO, true),
                MenuEntry("系统播放器", ENGINE_SYSTEM, true)
            )
        val current = currentQualityCode()
        menuIndex = qualityOptions.indexOfFirst { it.code == current }.coerceAtLeast(0)
    }

    private fun currentQualityCode() = if (isYsp) yspDefn else hlsQuality

    private fun qualityKey() = "native_quality_$channelId"

    private fun buildYspServer(url: String) = LocalHlsServer(
        channelId = channelId,
        explicitUrl = url,
        useYspDecryptor = true,
        appContext = applicationContext,
        urlRefresher = {
            YangshipinApi.resolveLiveUrl(
                yspPid!!,
                cnlid = YangshipinApi.cnlidFor(yspPid!!),
                defn = yspDefn,
                force = true
            )
        }
    )

    /** 右侧播放设置面板：清晰度 + 播放器内核，深色磨砂底 + 焦点橙底黑字 */
    private fun buildQualityMenu() {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(18))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(0xE6120C07.toInt())
                setStroke(dp(2), 0x66FFB066)
            }
            visibility = View.GONE
        }
        fun addHeader(title: String) {
            panel.addView(TextView(this).apply {
                text = title
                setTextColor(0xFFFFB066.toInt())
                textSize = 20f
                setTypeface(Typeface.DEFAULT_BOLD)
                setPadding(dp(8), dp(10), dp(8), dp(6))
            })
        }
        // 标题：按 OK 打开面板时显示当前频道名（CCTV-1 / 北京卫视 / 山东少儿…）
        panel.addView(TextView(this).apply {
            text = channelName
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 26f
            setTypeface(Typeface.DEFAULT_BOLD)
            setPadding(dp(8), 0, dp(8), dp(10))
        })
        if (menuEntries.any { !it.isEngine }) {
            addHeader("清晰度")
        }
        menuItems.clear()
        for (e in menuEntries) {
            if (e.isEngine) continue
            panel.addView(buildMenuRow(e.label))
        }
        addHeader("播放器")
        for (e in menuEntries) {
            if (e.isEngine) panel.addView(buildMenuRow(e.label))
        }
        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            rightMargin = dp(48)
        }
        host.addView(panel, lp)
        menuPanel = panel
        updateMenuSelection()
    }

    /** 简洁模式的侧边栏导航：左侧分类（含最上面的「原生模式」），右侧当前分类的频道 */
    private fun buildChannelNav() {
        if (switchNames.isEmpty()) return
        val groupCount = switchGroupNames.size.coerceAtLeast(1)
        val groups = List(groupCount) { ArrayList<Int>() }
        switchNames.indices.forEach { i ->
            val g = (switchGroupOf.getOrNull(i) ?: 0).coerceIn(0, groupCount - 1)
            groups[g].add(i)
        }
        navGroupChannels = groups
        navCatGroups = listOf(-1) + groups.indices.toList()

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(0xF2120C07.toInt())
                setStroke(dp(2), 0x66FFB066)
            }
            visibility = View.GONE
        }
        panel.addView(TextView(this).apply {
            text = "正在播放：$channelName"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 20f
            setTypeface(Typeface.DEFAULT_BOLD)
            setPadding(dp(10), 0, dp(10), dp(10))
        })
        val body = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        // 左栏：最上面是模式切换，下面是分类
        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(dp(150), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        navCatItems.clear()
        navCatGroups.forEach { g ->
            val tv = TextView(this).apply {
                text = if (g < 0) "原生模式" else (switchGroupNames.getOrNull(g) ?: "")
                textSize = 18f
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(18), 0, dp(18), 0)
                layoutParams = LinearLayout.LayoutParams(dp(150), dp(44)).apply { topMargin = dp(4) }
            }
            navCatItems.add(tv)
            left.addView(tv)
        }

        // 右栏：当前分类的频道列表，可滚动
        val chanCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        navChanCol = chanCol
        navChanScroll = ScrollView(this).apply {
            isFillViewport = false
            // 不让 ScrollView 自己抢焦点/吃上下键
            isFocusable = false
            isFocusableInTouchMode = false
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            addView(chanCol)
            layoutParams = LinearLayout.LayoutParams(dp(230), dp(360))
        }

        body.addView(left)
        body.addView(navChanScroll)
        panel.addView(body)

        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            leftMargin = dp(36)
        }
        host.addView(panel, lp)
        navPanel = panel

        // 默认定位到当前频道所属分类与频道
        val curGroup = switchGroupOf.getOrNull(switchIndex) ?: 0
        navCatIndex = navCatGroups.indexOf(curGroup).coerceAtLeast(0)
        navPane = 1
        rebuildNavChannels()
        val idxs = currentGroupChannels()
        navChanIndex = idxs.indexOf(switchIndex).coerceAtLeast(0)
        updateNavSelection()
    }

    private fun currentGroupChannels(): List<Int> {
        val g = navCatGroups.getOrNull(navCatIndex) ?: -1
        return if (g >= 0) navGroupChannels.getOrNull(g) ?: emptyList() else emptyList()
    }

    /** 按当前选中的分类重建右栏频道列表 */
    private fun rebuildNavChannels() {
        val col = navChanCol ?: return
        col.removeAllViews()
        navChanItems.clear()
        currentGroupChannels().forEach { ch ->
            val tv = TextView(this).apply {
                text = switchNames.getOrNull(ch) ?: ""
                textSize = 18f
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), 0, dp(16), 0)
                layoutParams = LinearLayout.LayoutParams(dp(230), dp(44)).apply { topMargin = dp(4) }
            }
            navChanItems.add(tv)
            col.addView(tv)
        }
        navChanIndex = navChanIndex.coerceIn(0, (navChanItems.size - 1).coerceAtLeast(0))
        updateNavSelection()
        scrollNavChanToFocus()
    }

    private fun showChannelNav(show: Boolean) {
        val p = navPanel ?: return
        p.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            val curGroup = switchGroupOf.getOrNull(switchIndex) ?: 0
            navCatIndex = navCatGroups.indexOf(curGroup).coerceAtLeast(0)
            navPane = 1
            rebuildNavChannels()
            navChanIndex = currentGroupChannels().indexOf(switchIndex).coerceAtLeast(0)
            updateNavSelection()
            scrollNavChanToFocus()
        }
    }

    private fun moveNav(delta: Int) {
        if (navPane == 0) {
            if (navCatItems.isEmpty()) return
            val target = (navCatIndex + delta).coerceIn(0, navCatItems.size - 1)
            if (target == navCatIndex) return
            navCatIndex = target
            navChanIndex = 0
            rebuildNavChannels()
        } else {
            if (navChanItems.isEmpty()) return
            navChanIndex = (navChanIndex + delta).coerceIn(0, navChanItems.size - 1)
            updateNavSelection()
            scrollNavChanToFocus()
        }
    }

    /** 左右键在分类栏和频道栏之间切换 */
    private fun moveNavPane(toLeft: Boolean) {
        navPane = if (toLeft) 0 else 1
        updateNavSelection()
        if (navPane == 1) scrollNavChanToFocus()
    }

    private fun scrollNavChanToFocus() {
        val p = navChanScroll ?: return
        val item = navChanItems.getOrNull(navChanIndex) ?: return
        p.post {
            val top = item.top
            val bottom = item.bottom
            val viewH = p.height
            val cur = p.scrollY
            val target = when {
                top < cur + dp(8) -> top - dp(8)
                bottom > cur + viewH - dp(8) -> bottom - viewH + dp(8)
                else -> cur
            }
            if (target != cur) p.scrollTo(0, target.coerceAtLeast(0))
        }
    }

    private fun updateNavSelection() {
        navCatItems.forEachIndexed { i, tv ->
            val selected = i == navCatIndex
            val focused = navPane == 0 && selected
            tv.setTextColor(if (selected) 0xFF1A0F00.toInt() else 0xFFF5EFE6.toInt())
            tv.background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                when {
                    focused -> setColor(0xFFFFB066.toInt())
                    selected -> setColor(0xFFF5EFE6.toInt())
                    else -> setColor(0x22FFFFFF)
                }
            }
        }
        val idxs = currentGroupChannels()
        navChanItems.forEachIndexed { i, tv ->
            val ch = idxs.getOrNull(i) ?: -1
            val focused = navPane == 1 && i == navChanIndex
            val current = ch == switchIndex
            tv.text = if (current && ch >= 0) "${switchNames[ch]}  ✓" else (switchNames.getOrNull(ch) ?: "")
            tv.setTextColor(if (focused) 0xFF1A0F00.toInt() else 0xFFF5EFE6.toInt())
            tv.background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                when {
                    focused -> setColor(0xFFFFB066.toInt())
                    current -> setColor(0x33FFB066)
                    else -> setColor(0x22FFFFFF)
                }
            }
        }
    }

    private fun applyNav() {
        if (navPane == 0) {
            val g = navCatGroups.getOrNull(navCatIndex) ?: -1
            if (g < 0) {
                // 切回原生模式：写回配置并回到首页
                getSharedPreferences(PREF, MODE_PRIVATE).edit()
                    .putString(MainActivity.KEY_UI_MODE, MainActivity.MODE_NORMAL).apply()
                startActivity(Intent(this, MainActivity::class.java))
                finish()
                return
            }
            // 选中分类后进入右栏
            navPane = 1
            navChanIndex = 0
            rebuildNavChannels()
            return
        }
        val ch = currentGroupChannels().getOrNull(navChanIndex) ?: return
        if (ch == switchIndex) {
            showChannelNav(false)
            return
        }
        showChannelNav(false)
        switchTo(ch)
    }

    /** 返回两下后弹出：确定退出 / 取消继续看 */
    private fun showExitConfirm() {
        AlertDialog.Builder(this)
            .setTitle("退出播放")
            .setMessage("确定要退出吗？")
            .setPositiveButton("确定") { _, _ -> finish() }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 右上角日期/时间浮层：默认隐藏，按键时显示 4 秒 */
    private fun buildClockOverlay() {
        val tv = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 22f
            gravity = Gravity.END
            setShadowLayer(6f, 0f, 2f, 0xAA000000.toInt())
            setLineSpacing(0f, 1.15f)
            visibility = View.GONE
        }
        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.END or Gravity.TOP
            topMargin = dp(24)
            rightMargin = dp(32)
        }
        host.addView(tv, lp)
        clockView = tv
    }

    private fun clockText(): String {
        val now = Date()
        val day = SimpleDateFormat("MM月dd日 E", Locale.CHINA).format(now)
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(now)
        return "$day\n$time"
    }

    private fun showClock() {
        val v = clockView ?: return
        v.text = clockText()
        v.visibility = View.VISIBLE
        main.removeCallbacks(clockTick)
        main.removeCallbacks(clockHide)
        main.postDelayed(clockTick, 1000L)
        main.postDelayed(clockHide, 4000L)
    }

    /** 菜单行，返回的 TextView 顺序与 menuEntries 一一对应 */
    private fun buildMenuRow(label: String): TextView {
        val tv = TextView(this).apply {
            text = label
            textSize = 22f
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), 0, dp(18), 0)
            layoutParams = LinearLayout.LayoutParams(dp(200), dp(52)).apply { topMargin = dp(8) }
        }
        menuItems.add(tv)
        return tv
    }

    private fun toggleQualityMenu(show: Boolean) {
        if (menuItems.isEmpty()) return
        menuPanel?.visibility = if (show) View.VISIBLE else View.GONE
        if (show) updateMenuSelection()
    }

    private fun updateMenuSelection() {
        val quality = currentQualityCode()
        menuItems.forEachIndexed { i, tv ->
            val e = menuEntries.getOrNull(i) ?: return@forEachIndexed
            val current = if (e.isEngine) e.code == engine else e.code == quality
            tv.text = if (current) "${e.label}  ✓" else e.label
            val focused = i == menuIndex
            tv.setTextColor(if (focused) 0xFF1A0F00.toInt() else 0xFFF5EFE6.toInt())
            tv.background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                if (focused) setColor(0xFFFFB066.toInt()) else setColor(0x33FFFFFF)
            }
        }
    }

    private fun moveMenu(delta: Int) {
        if (menuEntries.isEmpty()) return
        menuIndex = (menuIndex + delta + menuEntries.size) % menuEntries.size
        updateMenuSelection()
    }

    private fun applyEntry(index: Int) {
        if (index !in menuEntries.indices) return
        // 本地诊断文件没有多档位，忽略切换
        if (fileUrl != null) {
            toggleQualityMenu(false)
            return
        }
        toggleQualityMenu(false)
        val e = menuEntries[index]
        if (e.isEngine) {
            if (e.code == engine) return
            engine = e.code
            getSharedPreferences(PREF, MODE_PRIVATE).edit().putString(KEY_ENGINE, engine).apply()
            Log.i(TAG, "$channelId 切换播放器 -> $engine（全局）")
            restartPlayerOnly()
            return
        }
        if (e.code == currentQualityCode()) return
        if (isYsp) yspDefn = e.code else hlsQuality = e.code
        getSharedPreferences(PREF, MODE_PRIVATE).edit().putString(qualityKey(), e.code).apply()
        Log.i(TAG, "$channelId 切换清晰度 -> ${e.code}")
        restartWithQuality()
    }

    /** 只换播放内核：本地代理不动，直接重建播放器 */
    private fun restartPlayerOnly() {
        if (isFinishing) return
        releasePlayer()
        retries = 0
        preparedAt = 0L
        showLoadingHint()
        maybeStart()
    }

    /** 换档：停掉当前播放器和本地代理，按新档位重新取流、等首片、再起播 */
    private fun restartWithQuality() {
        if (isFinishing) return
        releasePlayer()
        retries = 0
        preparedAt = 0L
        sourceReady = false
        val old = server
        server = null
        // 只释放与本频道相关的预热实例；卫视等央视频频道不能被误停 CCTV-16 的预热
        if (channelId == "cctv16") YspPrewarm.shutdown()
        if (!isYsp) ChannelPrewarm.shutdown()
        if (old != null && !old.keepWarm) old.stop()
        showLoadingHint()
        if (isYsp) {
            Thread({
                val u = YangshipinApi.resolveLiveUrl(
                    yspPid!!,
                    cnlid = YangshipinApi.cnlidFor(yspPid!!),
                    defn = yspDefn
                )
                runOnUiThread {
                    if (isFinishing) return@runOnUiThread
                    if (u.isNullOrEmpty()) {
                        if (!simpleFailover()) showErrorHint("央视频取流失败，请稍后重试")
                    } else {
                        startServer(u)
                    }
                }
            }, "ysp-quality").start()
        } else {
            startServer(null)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // ---------------- 加载提示 ----------------

    private fun showLoadingHint(reset: Boolean = true) {
        if (reset) {
            loadingPrefix = "正在为您加载"
            // 一出现就带秒数，不显示没有秒的版本
            loadSec = 1
            hint.text = updateLoadingHint()
            fitHintText(hint.text.toString())
        }
        hint.visibility = View.VISIBLE
        main.removeCallbacks(loadTick)
        if (!started) main.postDelayed(loadTick, 1000)
    }

    private fun updateLoadingHint(): String {
        val text = "$loadingPrefix $channelName ${loadSec}秒"
        hint.text = text
        return text
    }

    private fun showErrorHint(msg: String) {
        main.removeCallbacks(loadTick)
        hint.visibility = View.VISIBLE
        hint.text = msg
        fitHintText(msg)
    }

    private fun stopLoadingHint() {
        main.removeCallbacks(loadTick)
        hint.visibility = View.GONE
    }

    /** 字号约为页面高度的 30%，按文字长度自适应，保证一行放得下 */
    private fun fitHintText(t: String) {
        val dm = resources.displayMetrics
        val byHeight = dm.heightPixels * 0.30f
        var units = 0f
        for (c in t) units += if (c.code < 0x2E80) 0.55f else 1f
        val byWidth = dm.widthPixels * 0.94f / units.coerceAtLeast(1f)
        hint.setTextSize(
            android.util.TypedValue.COMPLEX_UNIT_PX,
            kotlin.math.min(byHeight, byWidth)
        )
    }

    // ---------------- 播放 ----------------

    private fun maybeStart() {
        if (!surfaceReady || !sourceReady || isFinishing) return
        if (playing) return
        ensureAudibleAudio()
        val target = fileUrl ?: server?.playlistUrl ?: return
        // 已经在倒计时就接着走，不重置回 1 秒
        showLoadingHint(reset = false)

        if (engine == ENGINE_SYSTEM) {
            startSystemPlayer(target)
            return
        }

        val loadControl = DefaultLoadControl.Builder()
            // 最小缓冲 2 秒、最多 20 秒；起播门槛 800ms。
            // 注意 minBufferMs 必须 >= bufferForPlaybackAfterRebufferMs，否则 ExoPlayer 直接抛异常
            .setBufferDurationsMs(2000, 20_000, 800, 1500)
            .build()
        val p = ExoPlayer.Builder(this).setLoadControl(loadControl).build()
        exoPlayer = p
        playAt = System.currentTimeMillis()
        droppedFrames = 0L
        audioUnderruns = 0

        p.setAudioAttributes(AudioAttributes.DEFAULT, true)
        p.setVideoSurfaceView(surface)
        // 诊断：丢帧说明解码跟不上（多为软解/CPU 不足），音频欠载说明是缓冲被吃空
        p.addAnalyticsListener(object : AnalyticsListener {
            override fun onDroppedVideoFrames(
                eventTime: AnalyticsListener.EventTime,
                droppedFramesCount: Int,
                elapsedMs: Long
            ) {
                droppedFrames += droppedFramesCount
                Log.w(TAG, "$channelId 丢帧 +$droppedFramesCount 累计=$droppedFrames")
            }

            override fun onAudioUnderrun(
                eventTime: AnalyticsListener.EventTime,
                bufferSize: Int,
                bufferSizeMs: Long,
                elapsedSinceLastFeedMs: Long
            ) {
                audioUnderruns++
                Log.w(TAG, "$channelId 音频欠载 +1 累计=$audioUnderruns 已缓冲=${bufferSizeMs}ms")
            }
        })
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_BUFFERING) {
                    Log.i(TAG, "$channelId 缓冲中 位置=${p.currentPosition}ms 已缓冲=${p.totalBufferedDuration}ms")
                }
                if (state == Player.STATE_READY && preparedAt == 0L) {
                    preparedAt = System.currentTimeMillis()
                    Log.i(
                        TAG,
                        "$channelId 准备完成 加载耗时=${preparedAt - playAt}ms 地址=$target"
                    )
                }
                if (state == Player.STATE_ENDED) {
                    Log.w(TAG, "$channelId 播放结束（直播断流）已播=${System.currentTimeMillis() - playAt}ms")
                    restartLater()
                }
            }

            override fun onIsLoadingChanged(isLoading: Boolean) {
                Log.i(
                    TAG,
                    "$channelId 加载中=$isLoading 位置=${p.currentPosition}ms 已缓冲=${p.totalBufferedDuration}ms"
                )
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.w(
                    TAG,
                    "$channelId 播放错误 ${error.errorCodeName} 已重试=$retries 地址=$target"
                )
                var c: Throwable? = error.cause
                while (c != null) {
                    Log.w(TAG, "$channelId 错误原因 ${c.javaClass.simpleName}: ${c.message}")
                    c = c.cause
                }
                // 老盒子上 ExoPlayer 偶发起播卡死（ERROR_CODE_TIMEOUT 等）；
                // 先自动切到系统播放器试一次，比反复重启 ExoPlayer 更可能出画
                if (!autoSwitchedToSystem && !started && engine == ENGINE_EXO && !isFinishing) {
                    autoSwitchedToSystem = true
                    engine = ENGINE_SYSTEM
                    retries = 0
                    Log.w(TAG, "$channelId ExoPlayer 起播失败，自动切换到系统播放器重试")
                }
                restartLater()
            }

            override fun onVideoSizeChanged(videoSize: com.google.android.exoplayer2.video.VideoSize) {
                Log.i(TAG, "$channelId 视频尺寸 ${videoSize.width}x${videoSize.height}")
            }

            override fun onRenderedFirstFrame() {
                started = true
                retries = 0
                failoverCount = 0
                saveLastChannel()
                main.removeCallbacks(startWatchdog)
                stopLoadingHint()
                val now = System.currentTimeMillis()
                val prep = if (preparedAt > 0L) preparedAt - playAt else -1L
                val prepToFrame = if (preparedAt > 0L) now - preparedAt else -1L
                Log.i(
                    TAG,
                    "$channelId 播放成功 " +
                        "点击→出画=${now - clickAt}ms 创建→出画=${now - createAt}ms " +
                        "代理启动→首片=${sourceAt - serverAt}ms 首片→prepare=${playAt - sourceAt}ms " +
                        "prepare→准备完成=${prep}ms 准备完成→出画=${prepToFrame}ms " +
                        "首帧耗时=${now - playAt}ms"
                )
            }
        })

        val dataSource = DefaultHttpDataSource.Factory()
            .setUserAgent(UA)
            .setConnectTimeoutMs(8_000)
            .setReadTimeoutMs(8_000)
        val mediaSource = if (fileUrl != null) {
            ProgressiveMediaSource.Factory(dataSource)
                .createMediaSource(MediaItem.fromUri(Uri.parse(fileUrl)))
        } else {
            HlsMediaSource.Factory(dataSource)
                // 老盒子上「免下载分片预准备」偶发建轨失败（表现为一直缓冲、最后 ERROR_CODE_TIMEOUT），
                // TS 码流本来就必须先下首片才能解析，关掉它更稳
                .setAllowChunklessPreparation(false)
                .createMediaSource(MediaItem.fromUri(target))
        }

        try {
            p.setMediaSource(mediaSource)
            p.prepare()
            p.playWhenReady = true
            Log.i(
                TAG,
                "$channelId 开始加载 第${retries + 1}次 地址=$target " +
                    "从点击=${System.currentTimeMillis() - clickAt}ms"
            )
            main.removeCallbacks(heartbeat)
            main.postDelayed(heartbeat, 10_000)
            main.removeCallbacks(startWatchdog)
            main.postDelayed(startWatchdog, 12_000)
        } catch (t: Throwable) {
            Log.w(TAG, "$channelId 启动失败 ${t.javaClass.simpleName}: ${t.message}")
            restartLater()
        }
    }

    private fun restartLater() {
        releasePlayer()
        if (isFinishing) return
        // 简洁模式下失败就尽快换台，不在这里反复重连
        val maxRetries = if (simpleMode) 2 else 6
        if (retries >= maxRetries) {
            Log.w(TAG, "$channelId 重试 $maxRetries 次仍失败，已停止")
            if (!simpleFailover()) showErrorHint("播放失败，按返回键退出后重试")
            return
        }
        retries++
        showLoadingHint()
        Log.w(TAG, "$channelId ${retries * 1500}ms 后第 $retries 次重连")
        main.postDelayed({
            if (!isFinishing) {
                sourceReady = fileUrl != null || server?.isRunning == true
                maybeStart()
            }
        }, 1500L * retries)
    }

    /**
     * 开机自启场景的音频兜底：
     * 部分 4.3 盒子在开机后、HDMI 音频还没完全就绪时要收到一次音量事件才会真正打开功放输出，
     * 表现就是「App 自动打开、画面有、就是没声音」。这里在起播前主动回写一次当前音量，
     * 并申请一次 STREAM_MUSIC 的音频焦点，保证播放器拿到的输出是活的。
     */
    private fun ensureAudibleAudio() {
        try {
            val am = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
            // 开机自启时 STREAM_MUSIC 可能仍处于静音态，仅回写音量不会解除静音，这里先强制取消静音
            am.setStreamMute(android.media.AudioManager.STREAM_MUSIC, false)
            var v = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
            if (v <= 0) v = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC) / 2
            am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, v, 0)
            if (!audioFocusHeld) {
                am.requestAudioFocus(
                    null,
                    android.media.AudioManager.STREAM_MUSIC,
                    android.media.AudioManager.AUDIOFOCUS_GAIN
                )
                audioFocusHeld = true
            }
        } catch (_: Throwable) {
        }
    }

    private fun abandonAudibleAudio() {
        if (!audioFocusHeld) return
        audioFocusHeld = false
        try {
            val am = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
            am.abandonAudioFocus(null)
        } catch (_: Throwable) {
        }
    }

    private fun releasePlayer() {
        main.removeCallbacks(heartbeat)
        main.removeCallbacks(startWatchdog)
        started = false
        exoPlayer?.let {
            exoPlayer = null
            try { it.release() } catch (_: Throwable) {}
        }
        mediaPlayer?.let {
            mediaPlayer = null
            try { it.reset() } catch (_: Throwable) {}
            try { it.release() } catch (_: Throwable) {}
        }
    }

    /**
     * 系统 MediaPlayer 内核（老方案）：直接播本地代理的 m3u8。
     * 4.3 的 HLS 实现起播慢、缓冲策略不可控，但兼容性最好，留给用户作为兜底选择。
     */
    private fun startSystemPlayer(target: String) {
        val mp = android.media.MediaPlayer()
        mediaPlayer = mp
        playAt = System.currentTimeMillis()
        preparedAt = 0L
        droppedFrames = 0L
        audioUnderruns = 0
        try {
            mp.setAudioStreamType(android.media.AudioManager.STREAM_MUSIC)
            mp.setDisplay(surface.holder)
            mp.setOnPreparedListener { prepared ->
                preparedAt = System.currentTimeMillis()
                Log.i(
                    TAG,
                    "$channelId 准备完成(系统播放器) 加载耗时=${preparedAt - playAt}ms 地址=$target"
                )
                try {
                    prepared.start()
                } catch (t: Throwable) {
                    Log.w(TAG, "$channelId 系统播放器启动失败 ${t.javaClass.simpleName}: ${t.message}")
                    restartLater()
                }
            }
            mp.setOnInfoListener { _, what, _ ->
                if (what == android.media.MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                    started = true
                    retries = 0
                    failoverCount = 0
                    saveLastChannel()
                    stopLoadingHint()
                    Log.i(
                        TAG,
                        "$channelId 播放成功(系统播放器) 首帧耗时=${System.currentTimeMillis() - playAt}ms"
                    )
                    main.removeCallbacks(heartbeat)
                    main.postDelayed(heartbeat, 10_000)
                }
                false
            }
            mp.setOnVideoSizeChangedListener { _, w, h ->
                Log.i(TAG, "$channelId 视频尺寸(系统播放器) ${w}x${h}")
            }
            mp.setOnErrorListener { _, what, extra ->
                Log.w(TAG, "$channelId 播放错误(系统播放器) what=$what extra=$extra 已重试=$retries")
                restartLater()
                true
            }
            mp.setOnCompletionListener {
                Log.w(TAG, "$channelId 播放结束(系统播放器) 已播=${System.currentTimeMillis() - playAt}ms")
                restartLater()
            }
            mp.setDataSource(target)
            mp.prepareAsync()
            Log.i(
                TAG,
                "$channelId 开始加载 第${retries + 1}次(系统播放器) 地址=$target " +
                    "从点击=${System.currentTimeMillis() - clickAt}ms"
            )
            main.removeCallbacks(heartbeat)
            main.postDelayed(heartbeat, 10_000)
        } catch (t: Throwable) {
            Log.w(TAG, "$channelId 系统播放器启动失败 ${t.javaClass.simpleName}: ${t.message}")
            restartLater()
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        maybeStart()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        releasePlayer()
    }

    private fun enterFullscreen() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
            )
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean =
        handleKey(keyCode) || super.onKeyDown(keyCode, event)

    /**
     * 抢在视图分发之前拦截按键：
     * 频道导航的 ScrollView 一旦拿到焦点，会在 Activity.onKeyDown 之前把上下键吃掉用来滚动，
     * 表现就是「按下键没切台，列表自己向下滑」。
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 长按返回键只算一次，避免重复触发退出确认
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.repeatCount > 0) return true
        if (event.action == KeyEvent.ACTION_DOWN && handleKey(event.keyCode)) return true
        return super.dispatchKeyEvent(event)
    }

    private fun handleKey(keyCode: Int): Boolean {
        val menuShown = menuPanel?.visibility == View.VISIBLE
        val navShown = navPanel?.visibility == View.VISIBLE
        // 和盒子遥控器一致：按功能键时右上角亮一下日期时间
        when (keyCode) {
            KeyEvent.KEYCODE_BACK,
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_MENU -> showClock()
        }
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (!navShown) return false
                moveNavPane(true)
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (!navShown) return false
                moveNavPane(false)
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                if (navShown) {
                    backArmed = false
                    showChannelNav(false)
                    return true
                }
                if (menuShown) {
                    backArmed = false
                    toggleQualityMenu(false)
                    return true
                }
                // 第一次返回提示，第二次返回弹确认框
                if (backArmed) {
                    backArmed = false
                    main.removeCallbacks(backDisarm)
                    showExitConfirm()
                } else {
                    backArmed = true
                    Toast.makeText(this, "再按一次返回键退出", Toast.LENGTH_SHORT).show()
                    main.removeCallbacks(backDisarm)
                    main.postDelayed(backDisarm, 2500L)
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                when {
                    navShown -> moveNav(-1)
                    menuShown -> moveMenu(-1)
                    else -> switchChannel(-1)
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                when {
                    navShown -> moveNav(1)
                    menuShown -> moveMenu(1)
                    else -> switchChannel(1)
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                when {
                    // 简洁模式：OK 出左侧频道导航；导航打开时 OK 切台
                    navShown -> applyNav()
                    menuShown -> applyEntry(menuIndex)
                    simpleMode && navPanel != null -> showChannelNav(true)
                    else -> toggleQualityMenu(true)
                }
                return true
            }
            KeyEvent.KEYCODE_MENU -> {
                if (navShown) {
                    showChannelNav(false)
                } else {
                    toggleQualityMenu(!menuShown)
                }
                return true
            }
        }
        return false
    }

    /** 播放页内上下换台：到顶/到底时提示，不循环 */
    private fun switchChannel(delta: Int) {
        if (switching || switchSlugs.isEmpty()) return
        val target = switchIndex + delta
        if (target !in switchSlugs.indices) {
            Toast.makeText(this, if (delta < 0) "已经到顶" else "已经到底", Toast.LENGTH_SHORT).show()
            return
        }
        switchTo(target)
    }

    /** 切到列表中的第 target 个频道（会让 Activity 重建，Intent 里同步新的频道信息） */
    private fun switchTo(target: Int, failover: Int = 0) {
        if (switching || target !in switchSlugs.indices) return
        switching = true
        val slug = switchSlugs[target]
        val name = switchNames.getOrNull(target) ?: slug
        val pid = switchPids.getOrNull(target).orEmpty()
        // 与列表页换台保持一致：离开预热频道后停掉后台预热，避免抢 CPU/带宽
        if (slug != "cctv16") YspPrewarm.shutdown()
        if (slug != "cctv1") ChannelPrewarm.shutdown()
        Log.i(TAG, "$channelId 上下换台 -> $name($slug) 位置=${target + 1}/${switchSlugs.size}")
        intent.putExtra(EXTRA_CHANNEL, slug)
        intent.putExtra(EXTRA_NAME, name)
        intent.putExtra(EXTRA_CLICK_AT, System.currentTimeMillis())
        intent.putExtra(EXTRA_SWITCH_INDEX, target)
        intent.putExtra(EXTRA_FAILOVER_COUNT, failover)
        intent.removeExtra(EXTRA_YSP_PID)
        intent.removeExtra(EXTRA_URL)
        if (pid.isNotEmpty()) intent.putExtra(EXTRA_YSP_PID, pid)
        recreate()
    }

    /**
     * 简洁模式：当前频道起播失败时自动切到列表里的下一个频道，最多连续切 3 次。
     * 返回 true 表示已经触发切台，调用方不要再弹错误提示。
     */
    private fun simpleFailover(): Boolean {
        if (!simpleMode || switchSlugs.size <= 1 || failoverCount >= 3) return false
        val next = (switchIndex + 1) % switchSlugs.size
        if (next == switchIndex) return false
        Log.w(
            TAG,
            "$channelId 播放失败，自动切到 ${switchNames.getOrNull(next)}" +
                "（第${failoverCount + 1}次）"
        )
        switchTo(next, failoverCount + 1)
        return true
    }

    /** 简洁模式记住最近一次成功播出的频道，下次开机自启接着播 */
    private fun saveLastChannel() {
        if (!simpleMode) return
        try {
            getSharedPreferences(PREF, MODE_PRIVATE).edit()
                .putString(KEY_LAST_CHANNEL, channelId)
                .apply()
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        releasePlayer()
        abandonAudibleAudio()
        val s = server
        server = null
        // 预热实例保留给下次进入直接复用，空闲后由服务端自己回收
        if (s != null && !s.keepWarm) s.stop()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "CCTV_NATIVE"
        const val EXTRA_CHANNEL = "channel"
        const val EXTRA_NAME = "name"
        const val EXTRA_URL = "url"
        const val EXTRA_YSP_PID = "ysp_pid"
        /** 列表里的点击时刻，用于统计「点击 → 出画」的总耗时 */
        const val EXTRA_CLICK_AT = "click_at"
        /** 播放页内上下换台：当前分栏可原生播放的频道列表与当前位置 */
        const val EXTRA_SWITCH_SLUGS = "switch_slugs"
        const val EXTRA_SWITCH_NAMES = "switch_names"
        const val EXTRA_SWITCH_PIDS = "switch_pids"
        const val EXTRA_SWITCH_INDEX = "switch_index"
        /** 简洁模式换台导航的分类分组：每个频道所属分类序号 + 分类名称 */
        const val EXTRA_SWITCH_GROUP_OF = "switch_group_of"
        const val EXTRA_SWITCH_GROUP_NAMES = "switch_group_names"
        /** 简洁模式自动切台次数（防止所有频道都失败时无限循环） */
        const val EXTRA_FAILOVER_COUNT = "failover_count"
        /** 简洁模式记住的最近一个成功播出的频道，开机自启时接着播 */
        const val KEY_LAST_CHANNEL = "last_channel_slug"

        private const val PREF = "video_prefs"
        /** 全局播放器内核设置：exo=ExoPlayer 2，system=系统 MediaPlayer */
        private const val KEY_ENGINE = "player_engine"
        private const val ENGINE_EXO = "exo"
        private const val ENGINE_SYSTEM = "system"
        /** 默认内核：这台 4.3 盒子上系统 MediaPlayer 才是验证过能稳定出画的方案 */
        private const val DEFAULT_ENGINE = ENGINE_SYSTEM

        /** 诊断开关：打开后输出 ExoPlayer 内部日志（定位卡在首片加载的问题，稳定后可关掉） */
        private const val DIAG_VERBOSE_EXO = true
        /** 央视频默认档位：与预热实例保持一致，改这里要同步改 YangshipinApi.DEFAULT_DEFN */
        private const val DEFAULT_YSP_DEFN = YangshipinApi.DEFAULT_DEFN
        /** 普通 CCTV 频道默认档位：LocalHlsServer 的 td=超清 */
        private const val DEFAULT_HLS_QUALITY = "td"

        /**
         * 卫视默认档位：1080P(fhd) 的 wasm 解密在这台盒子上只有约 0.4~0.6 倍实时速度，
         * 缓冲会持续变少直到卡住重连，所以默认用「高清」；想试更高画质可在播放页菜单里手动切。
         */
        private const val DEFAULT_SAT_DEFN = "hd"
        private const val KEY_SAT_QUALITY_MIGRATED = "sat_quality_migrated_v2"

        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/120.0.0.0 Safari/537.36"
    }
}
