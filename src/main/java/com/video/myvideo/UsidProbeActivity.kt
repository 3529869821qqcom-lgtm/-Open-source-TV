package com.video.myvideo

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import org.xwalk.core.XWalkCookieManager
import org.xwalk.core.XWalkResourceClient
import org.xwalk.core.XWalkUIClient
import org.xwalk.core.XWalkView
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowInsetsControllerCompat

/**
 * 「获取 usid」页面：独立进程 + 独立 WebView 数据目录，打开北京时间原版页面。
 * 这里不注入任何 cookie、不做视频裁剪，用于登录另一个账号并读取它的 usid。
 * 由于 cookie 存储与主播放器隔离，测试新账号不会影响卡酷的播放登录态。
 */
class UsidProbeActivity : AppCompatActivity() {

    private lateinit var web: XWalkView
    private lateinit var status: TextView
    private lateinit var btnWebBack: TextView
    private lateinit var btnWebForward: TextView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        supportActionBar?.hide()
        // statusBarColor / navigationBarColor 是 API 21 的方法
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            window.statusBarColor = BG
            window.navigationBarColor = BG
        }
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        setContentView(R.layout.activity_usid_probe)

        status = findViewById(R.id.tvProbeStatus)
        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<View>(R.id.btnCopyUsid).setOnClickListener { copyUsid() }

        // 悬浮的前进/后退：控制这个隔离页面的浏览历史
        btnWebBack = findViewById(R.id.btnWebBack)
        btnWebForward = findViewById(R.id.btnWebForward)
        btnWebBack.setOnClickListener {
            val h = web.navigationHistory
            if (h.canGoBack()) h.navigate(org.xwalk.core.XWalkNavigationHistory.Direction.BACKWARD, 1)
        }
        btnWebForward.setOnClickListener {
            val h = web.navigationHistory
            if (h.canGoForward()) h.navigate(org.xwalk.core.XWalkNavigationHistory.Direction.FORWARD, 1)
        }

        web = XWalkView(this, this)
        // index 0：WebView 放在底层，否则会盖住底部悬浮的前进/后退按钮
        (findViewById<FrameLayout>(R.id.webHost)).addView(
            web, 0, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            // 卡酷入口只在电脑版页面有，用桌面 UA 打开
            userAgentString = DESKTOP_UA
            // 按电脑版宽度排版，超出屏幕靠拖动查看，并可双指缩放
            useWideViewPort = true
            loadWithOverviewMode = false
            setSupportZoom(true)
            builtInZoomControls = true
        }
        web.setUIClient(XWalkUIClient(web))
        web.setResourceClient(object : XWalkResourceClient(web) {
            override fun onLoadFinished(view: XWalkView?, url: String?) {
                unlockScroll(view)
                // 每次页面加载完成都读一次，登录成功后会立刻显示出来
                renderUsidStatus(readUsid(), false)
                updateNav()
            }

            override fun doUpdateVisitedHistory(view: XWalkView?, url: String?, isReload: Boolean) {
                updateNav()
            }
        })
        web.loadUrl(PAGE_URL)
        renderUsidStatus(null, false)
        updateNav()
    }

    // 解锁页面横向滚动：电脑版有的站点把 body 锁死，导致右侧内容拖不到
    private fun unlockScroll(view: XWalkView?) {
        view ?: return
        val js = """
            (function () {
              try {
                var s = document.createElement('style');
                s.textContent = 'html,body{overflow:auto !important;height:auto !important;}' +
                  'body{min-width:1280px !important;}';
                (document.head || document.documentElement).appendChild(s);
              } catch (e) {}
              return 'ok';
            })();
        """.trimIndent()
        // Crosswalk 内核自带 evaluateJavascript，不受系统版本限制
        view.evaluateJavascript(js, null)
    }

    // 没有可前进/后退的历史时按钮变淡
    private fun updateNav() {
        val h = web.navigationHistory
        btnWebBack.alpha = if (h.canGoBack()) 1f else 0.35f
        btnWebForward.alpha = if (h.canGoForward()) 1f else 0.35f
    }

    // 实时读取 usid：多查几个域，避免 cookie 写在子域里读不到
    private fun readUsid(): String? {
        val cm = XWalkCookieManager()
        cm.flushCookieStore()
        val hosts = listOf(
            PAGE_URL,
            "https://www.btime.com/",
            "https://api.btime.com/",
            "https://user.btime.com/"
        )
        for (h in hosts) {
            val c = cm.getCookie(h).orEmpty()
            Regex("usid=([^;\\s]+)").find(c)?.groupValues?.get(1)
                ?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return null
    }

    // 状态栏：usid 有值就显示值，为空就只显示 usid 本身；
    // 右侧提示复制入口，末尾的「未复制 / 已复制」用灰色 / 绿色区分
    private fun renderUsidStatus(usid: String?, copied: Boolean) {
        val base = "usid：" + (usid ?: "") + "〘点击右上角复制『usid』〙"
        val state = if (copied) "已复制" else "未复制"
        val s = SpannableString(base + state)
        status.setTextColor(if (usid.isNullOrEmpty()) NORMAL else WHITE)
        s.setSpan(
            ForegroundColorSpan(if (copied) OK else NORMAL),
            base.length, s.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        status.text = s
    }

    // 点击右上角：有 usid 就显示并复制，没有就明确提示为空
    private fun copyUsid() {
        val usid = readUsid()
        if (usid.isNullOrEmpty()) {
            renderUsidStatus(null, false)
            Toast.makeText(this, "还没读到 usid，请先登录", Toast.LENGTH_SHORT).show()
            return
        }
        val cm = getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText("usid", usid))
        renderUsidStatus(usid, true)
        Toast.makeText(this, "已复制 usid", Toast.LENGTH_SHORT).show()
    }

    override fun onPause() {
        // Crosswalk 没有 onPause/onResume，对应的是 onHide/onShow
        web.onHide()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        web.onShow()
    }

    override fun onDestroy() {
        (web.parent as? FrameLayout)?.removeView(web)
        web.onDestroy()
        super.onDestroy()
    }

    companion object {
        private const val BG = 0xFF0B0B0F.toInt()
        // usid 读到时用绿色，读到空用普通灰
        private const val OK = 0xFF22C55E.toInt()
        private const val NORMAL = 0xFFB4B4C4.toInt()
        private const val WHITE = 0xFFFFFFFF.toInt()
        private const val PAGE_URL = "https://www.btime.com/btv/btvsy_index"
        // 卡酷少儿只在电脑版页面里有入口
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                    "AppleWebKit/537.36 (KHTML, like Gecko) " +
                    "Chrome/131.0.0.0 Safari/537.36 Edg/131.0.0.0"
    }
}
