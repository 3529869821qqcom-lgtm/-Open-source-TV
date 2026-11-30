package com.video.myvideo

import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowInsetsControllerCompat

/**
 * 独立设置页：目前只有播放源切换，改动写入同一个 SharedPreferences，
 * 返回 MainActivity 后由 onResume 检测变更并刷新列表。
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var rowCctv: View
    private lateinit var rowYsp: View
    private lateinit var radioCctv: View
    private lateinit var radioYsp: View

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        supportActionBar?.hide()
        // statusBarColor / navigationBarColor 是 API 21 的方法
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
            window.statusBarColor = BG
            window.navigationBarColor = BG
        }
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        setContentView(R.layout.activity_settings)

        rowCctv = findViewById(R.id.rowCctv)
        rowYsp = findViewById(R.id.rowYsp)
        radioCctv = findViewById(R.id.radioCctv)
        radioYsp = findViewById(R.id.radioYsp)

        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }
        // 右上角：打开隔离的北京时间页面，登录另一个账号后复制它的 usid
        findViewById<View>(R.id.btnGetUsid).setOnClickListener {
            startActivity(Intent(this, UsidProbeActivity::class.java))
        }
        rowCctv.setOnClickListener { select(false) }
        rowYsp.setOnClickListener { select(true) }

        render(prefs().getBoolean(KEY_YSP, true))
        bindKakuCookie()

        // 电视遥控：进页面时焦点直接落在当前选中的播放源上，按上下键就能换项
        val current = if (prefs().getBoolean(KEY_YSP, true)) rowYsp else rowCctv
        current.post { current.requestFocus() }

        findViewById<TextView>(R.id.tvVersion).text = runCatching {
            "v" + packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull() ?: "v1.0"
    }

    private fun prefs() = getSharedPreferences(PREF, MODE_PRIVATE)

    private fun select(ysp: Boolean) {
        prefs().edit().putBoolean(KEY_YSP, ysp).apply()
        render(ysp)
    }

    // 行背景是 selector（普通 / 焦点 / 选中 / 选中+焦点），这里只切选中态和单选框
    private fun render(ysp: Boolean) {
        rowCctv.isSelected = !ysp
        rowYsp.isSelected = ysp
        radioCctv.setBackgroundResource(
            if (ysp) R.drawable.bg_settings_radio_off else R.drawable.bg_settings_radio_on
        )
        radioYsp.setBackgroundResource(
            if (ysp) R.drawable.bg_settings_radio_on else R.drawable.bg_settings_radio_off
        )
    }

    // 卡酷少儿（北京时间）登录凭据：usid / lf 边输入边存，留空回退到内置默认值
    private fun bindKakuCookie() {
        bindPref(R.id.etKakuUsid, MainActivity.KEY_KAKU_USID, MainActivity.KAKU_DEFAULT_USID)
        bindPref(R.id.etKakuLf, MainActivity.KEY_KAKU_LF, MainActivity.KAKU_DEFAULT_LF)
        bindPaste()
        refreshKakuPreview()
    }

    // 输入框下面绿色实时显示最终会写进 WebView 的 cookie
    private fun refreshKakuPreview() {
        val tv = findViewById<TextView>(R.id.tvKakuPreview)
        val u = findViewById<EditText>(R.id.etKakuUsid).text.toString().trim()
            .ifEmpty { MainActivity.KAKU_DEFAULT_USID }
        val lf = findViewById<EditText>(R.id.etKakuLf).text.toString().trim()
            .ifEmpty { MainActivity.KAKU_DEFAULT_LF }
        tv.text = "实际写入：usid=$u; lf=$lf"
    }

    // 一键粘贴：支持整条 cookie，自动拆出 usid 和 lf 两项
    private fun bindPaste() {
        val etUsid = findViewById<EditText>(R.id.etKakuUsid)
        val etLf = findViewById<EditText>(R.id.etKakuLf)
        findViewById<View>(R.id.btnPasteUsid).setOnClickListener {
            val cm = getSystemService(ClipboardManager::class.java)
            val clip = cm?.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(this)?.toString()
                ?.trim().orEmpty()
            if (clip.isEmpty()) {
                Toast.makeText(this, "剪贴板是空的", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val usid = Regex("usid=([^;\\s]+)").find(clip)?.groupValues?.get(1)
                ?: clip.takeIf { !it.contains('=') }
            val lf = Regex("lf=([^;\\s]+)").find(clip)?.groupValues?.get(1)
            if (usid == null) {
                Toast.makeText(this, "没找到 usid，请检查粘贴内容", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            etUsid.setText(usid)
            etUsid.setSelection(etUsid.text.length)
            if (lf != null) {
                etLf.setText(lf)
                etLf.setSelection(etLf.text.length)
            }
            Toast.makeText(this, "已粘贴", Toast.LENGTH_SHORT).show()
        }
    }

    private fun bindPref(id: Int, key: String, def: String) {
        val et = findViewById<EditText>(id)
        et.setText(prefs().getString(key, null) ?: def)
        et.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val v = s?.toString()?.trim().orEmpty()
                val e = prefs().edit()
                // 空值或等于默认值都不落盘，播放时自动用内置默认
                if (v.isEmpty() || v == def) e.remove(key) else e.putString(key, v)
                e.apply()
                refreshKakuPreview()
            }
        })
    }

    companion object {
        private const val BG = 0xFF0B0B0F.toInt()
        private const val PREF = "video_prefs"
        private const val KEY_YSP = "use_yangshipin"
    }
}
