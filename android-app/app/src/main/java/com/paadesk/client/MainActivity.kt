package com.paadesk.client

import android.app.AlertDialog
import android.app.Dialog
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.Vibrator
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.Toast
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.viewpager2.widget.ViewPager2
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.PrintWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.random.Random

class MainActivity : AppCompatActivity() {

    private lateinit var viewPager: ViewPager2
    private lateinit var pageIndicator: LinearLayout
    private lateinit var blackoutOverlay: View
    private lateinit var debugText: TextView
    private lateinit var rootLayout: View
    private lateinit var vignetteOverlay: View
    private lateinit var pageNameText: TextView
    private lateinit var statusPill: TextView
    private lateinit var clockOverlay: TextView
    private var pageNames: List<String> = emptyList()
    @Volatile private var lastPages: JSONArray = JSONArray()
    private var pageCount: Int = 0
    private var lastAppearanceKey: String = ""
    private var mediaVolumeDragging = false
    private var lastVolumeSendAt: Long = 0L
    private var burnInStep = 0

    @Volatile private var socket: Socket? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var connectionJob: Job? = null

    private lateinit var vibrator: Vibrator
    private val handler = Handler(Looper.getMainLooper())
    private var isBlackout = false
    private var isFading = false

    private var normalBrightness = NORMAL_BRIGHTNESS

    private var sleepPrevent = true
    private var fadeEnabled = true
    private var fadeTimeoutMs = 60_000L
    private var blackoutBrightness = true

    // ★ v0.7: 切断後スリープ / 接続時自動点灯 / 接続状態ドット
    private var disconnectSleepEnabled = false
    private var disconnectSleepSec = 15
    private var wakeOnConnect = false
    private var showStatusDot = true
    private var blackoutByDisconnect = false
    private lateinit var statusDot: View

    private var pagerAdapter: ButtonPagerAdapter? = null
    @Volatile private var lastLayoutHash: String = ""
    @Volatile private var lastMediaAvailableAt: Long = 0L

    // ★ メディアポップアップ用: 最新のメディア情報とダイアログ状態
    @Volatile private var latestMedia: JSONObject? = null
    @Volatile private var latestMediaAt: Long = 0L
    // PC は音量を media とは別に info "volume" {level, muted} で送る。
    // ポップアップの音量スライダー初期値用に直近値を保持する。
    @Volatile private var latestVolumeLevel: Int = -1
    @Volatile private var latestVolumeMuted: Boolean = false
    private var mediaDialog: Dialog? = null
    private var mediaSeekDragging = false
    // ★ YouTube Musicリストパネル（プレイヤーパネルと切り替え）
    private var ytListMode = "queue"
    private var ytListItems: JSONArray = JSONArray()
    private var ytListAdapter: YtListAdapter? = null
    private var ytListShowing = false
    private var ytListQueueSig = ""
    private var ytListRequestSeq = 0
    private var ytListLastRequest: JSONObject? = null
    private var ytQueueCenteredIndex = -1
    // ★ 仮想Precision Touchpadモード
    private var touchpadShowing = false
    private var touchpadButtonDown = false
    private var touchpadLastContacts: JSONArray = JSONArray()
    private var touchpadLastSendAt = 0L
    private var touchpadPending: JSONObject? = null
    private val touchpadFlushRunnable = Runnable {
        touchpadPending?.let { sendTouchpadTouch(it) }
        touchpadPending = null
    }
    // プレイヤー歌詞の行送りアニメーション用（行番号で判定する。同文の繰り返しでも送る）
    private var playerLyricIndex = Int.MIN_VALUE
    private var playerLyricTrackKey = ""
    private var playerLyricAnimUntil = 0L
    private val mediaRefreshRunnable = object : Runnable {
        override fun run() {
            if (mediaDialog?.isShowing == true) {
                updateMediaPopup()
                handler.postDelayed(this, 100)
            }
        }
    }

    private var pageChangeCallback: ViewPager2.OnPageChangeCallback? = null

    // ★ 高速化: info 更新はフレーム単位でまとめて適用する（バースト時の多重バインド防止）。
    //   ack / layout はまとめず即時適用する。
    private val pendingInfo = linkedMapOf<String, JSONObject>()
    private var pendingSnapshot: JSONObject? = null
    private var infoFlushPosted = false
    private val infoFlushRunnable = Runnable {
        synchronized(pendingInfo) {
            infoFlushPosted = false
            val snapshot = pendingSnapshot
            pendingSnapshot = null
            val batch = pendingInfo.toList()
            pendingInfo.clear()
            if (snapshot != null) pagerAdapter?.updateInfoSnapshot(snapshot)
            for ((k, v) in batch) pagerAdapter?.updateInfo(k, v)
        }
    }

    private fun queueInfo(key: String, data: JSONObject) {
        synchronized(pendingInfo) {
            pendingInfo[key] = data
            if (!infoFlushPosted) {
                infoFlushPosted = true
                handler.post(infoFlushRunnable)
            }
        }
    }

    private fun queueSnapshot(data: JSONObject) {
        synchronized(pendingInfo) {
            pendingSnapshot = data
            if (!infoFlushPosted) {
                infoFlushPosted = true
                handler.post(infoFlushRunnable)
            }
        }
    }

    private val settingsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            Log.i(TAG, "設定変更ブロードキャスト受信")
            loadSettings()
            applySettings()
            // ★ 無操作タイマーを確実にリセット（新しい値で）
            resetInactivityTimer()
        }
    }

    companion object {
        private const val TAG = "PaaDesk"
        private const val PORT = 8765
        private const val PREFS = "paadesk_prefs"
        private const val NORMAL_BRIGHTNESS = 0.7f
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // ★ ステータスバー透過（最優先で設定）
        setupWindowTransparency()

        // ★ ロック画面の上に表示できるようにし、画面点灯リクエストを受けられるようにする
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyFullscreen()
        setContentView(R.layout.activity_main)

        rootLayout = findViewById(R.id.rootLayout)
        vignetteOverlay = findViewById(R.id.vignetteOverlay)
        pageNameText = findViewById(R.id.pageNameText)
        statusPill = findViewById(R.id.statusPill)
        clockOverlay = findViewById(R.id.clockOverlay)
        viewPager = findViewById(R.id.viewPager)
        pageIndicator = findViewById(R.id.pageIndicator)
        blackoutOverlay = findViewById(R.id.blackoutOverlay)
        debugText = findViewById(R.id.debugText)
        statusDot = findViewById(R.id.statusDot)
        vibrator = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator

        loadSettings()
        updateStatusDot(false)
        setScreenBrightness(normalBrightness)
        blackoutOverlay.setOnClickListener { onUserActivity() }
        // ★ オーバーレイ自体もタッチを消費しない（下のボタンが反応する前に真っ暗にしてるだけなので）
        blackoutOverlay.isClickable = true
        blackoutOverlay.isFocusable = true

        viewPager.setPageTransformer { page, position ->
            page.alpha = 1f - kotlin.math.abs(position) * 0.3f
            page.scaleY = 1f - kotlin.math.abs(position) * 0.1f
        }

        pagerAdapter = ButtonPagerAdapter(this, vibrator, { msg -> setDebug(msg) }, { showMediaPopup() })
        viewPager.adapter = pagerAdapter
        // 危険操作の確認ダイアログ（グリッドから呼ばれる）
        PaaState.confirmHandler = { message, proceed ->
            runOnUiThread {
                AlertDialog.Builder(this)
                    .setTitle("確認")
                    .setMessage(message)
                    .setPositiveButton("実行") { _, _ -> proceed() }
                    .setNegativeButton("キャンセル", null)
                    .show()
            }
        }
        applyAppearance()
        handler.postDelayed(tickRunnable, 100)

        findViewById<ImageButton>(R.id.btnTouchpad).setOnClickListener { showTouchpad() }
        findViewById<ImageButton>(R.id.btnTouchpadClose).setOnClickListener { hideTouchpad() }
        setupTouchpadPad()
        findViewById<ImageButton>(R.id.btnSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        startConnectionLoop()
        resetInactivityTimer()
    }

    // ============================================================
    // ★ ステータスバー透過 + 拡張レイアウト
    // ============================================================
    private fun setupWindowTransparency() {
        // コンテンツがシステムバーの下まで描画されるように
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS)
        window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            // ★ 完全透過（黒じゃなく透明）
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
        }
    }

    override fun onResume() {
        super.onResume()
        loadSettings()
        applySettings()
        resetInactivityTimer()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(settingsReceiver, IntentFilter(SettingsActivity.ACTION_SETTINGS_CHANGED),
                Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(settingsReceiver, IntentFilter(SettingsActivity.ACTION_SETTINGS_CHANGED))
        }

        if (PaaConnection.isConnected()) {
            PaaConnection.send(helloJson(), PaaConnection.PRIORITY_URGENT)
        }
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(blackoutRunnable)
        handler.removeCallbacks(disconnectSleepRunnable)
        try { mediaDialog?.dismiss() } catch (_: Exception) {}
        if (touchpadShowing) hideTouchpad()
        try { unregisterReceiver(settingsReceiver) } catch (_: Exception) {}
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(tickRunnable)
        handler.removeCallbacks(autoHomeRunnable)
        handler.removeCallbacks(autoDimRunnable)
        handler.removeCallbacks(burnInRunnable)
        handler.removeCallbacks(blackoutRunnable)
        handler.removeCallbacks(disconnectSleepRunnable)
        pageChangeCallback?.let { cb ->
            try { viewPager.unregisterOnPageChangeCallback(cb) } catch (_: Exception) {}
        }
        pageChangeCallback = null
        scope.coroutineContext[Job]?.cancel()
        connectionJob?.cancel()
        try { socket?.close() } catch (_: Exception) {}
        PaaConnection.clearWriter()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        setupWindowTransparency()
        applyFullscreen()
        try { pagerAdapter?.notifyDataSetChanged() } catch (_: Exception) {}
    }


    // ============================================================
    // ★ 仮想Precision Touchpadモード
    // 指の絶対座標（最大5本）をPCへ送り、PC側が仮想タッチパッドとして
    // Windowsに提示する。スクロール/3・4本指ジェスチャはWindows標準処理。
    // ============================================================
    private fun showTouchpad() {
        if (!PaaConnection.isConnected()) {
            Toast.makeText(this, "PCに接続されていません", Toast.LENGTH_SHORT).show()
            return
        }
        touchpadShowing = true
        findViewById<View>(R.id.touchpadOverlay).visibility = View.VISIBLE
        findViewById<TextView>(R.id.touchpadStatus).text =
            "タッチパッド起動中…（PCでUACを許可）"
        val pad = findViewById<View>(R.id.touchpadPad)
        pad.post {
            val aspect = if (pad.width > 0 && pad.height > 0)
                pad.height.toDouble() / pad.width.toDouble() else 0.56
            val widthMm = 170.0
            val heightMm = (widthMm * aspect).coerceIn(50.0, 220.0)
            val json = JSONObject().apply {
                put("type", "touchpad"); put("op", "start")
                put("widthMm", widthMm); put("heightMm", heightMm)
            }
            PaaConnection.send(json.toString(), PaaConnection.PRIORITY_URGENT)
        }
        resetInactivityTimer()
    }

    private fun hideTouchpad() {
        if (!touchpadShowing) return
        touchpadShowing = false
        touchpadButtonDown = false
        touchpadLastContacts = JSONArray()
        handler.removeCallbacks(touchpadFlushRunnable)
        touchpadPending = null
        findViewById<View>(R.id.touchpadOverlay).visibility = View.GONE
        val json = JSONObject().apply {
            put("type", "touchpad"); put("op", "stop")
        }
        PaaConnection.send(json.toString(), PaaConnection.PRIORITY_URGENT)
    }

    private fun onTouchpadStatus(state: String, error: String) {
        val tv = findViewById<TextView>(R.id.touchpadStatus) ?: return
        tv.text = when (state) {
            "ready" -> "タッチパッド有効（Windowsに認識済み）"
            "starting" -> "タッチパッド起動中…（PCでUACを許可）"
            "error" -> "エラー: $error"
            "stopped" -> "タッチパッド停止"
            else -> tv.text
        }
        if (state == "error" && touchpadShowing) {
            Toast.makeText(this, "タッチパッド: $error", Toast.LENGTH_LONG).show()
        }
    }

    private fun setupTouchpadPad() {
        val pad = findViewById<View>(R.id.touchpadPad)
        pad.setOnTouchListener { v, ev ->
            if (!touchpadShowing) return@setOnTouchListener false
            onUserActivity()
            val contacts = JSONArray()
            if (ev.actionMasked != MotionEvent.ACTION_UP &&
                ev.actionMasked != MotionEvent.ACTION_CANCEL) {
                val upIndex = if (ev.actionMasked == MotionEvent.ACTION_POINTER_UP)
                    ev.actionIndex else -1
                for (i in 0 until ev.pointerCount) {
                    if (i == upIndex) continue
                    if (contacts.length() >= 5) break
                    contacts.put(JSONObject().apply {
                        put("id", ev.getPointerId(i) % 16)
                        put("x", (ev.getX(i) / v.width.coerceAtLeast(1)).coerceIn(0f, 1f).toDouble())
                        put("y", (ev.getY(i) / v.height.coerceAtLeast(1)).coerceIn(0f, 1f).toDouble())
                    })
                }
            }
            touchpadLastContacts = contacts
            queueTouchpadTouch(contacts)
            true
        }
        val bar = findViewById<View>(R.id.touchpadButtonBar)
        bar.setOnTouchListener { _, ev ->
            if (!touchpadShowing) return@setOnTouchListener false
            onUserActivity()
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchpadButtonDown = true
                    bar.alpha = 0.6f
                    queueTouchpadTouch(touchpadLastContacts, force = true)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    touchpadButtonDown = false
                    bar.alpha = 1f
                    queueTouchpadTouch(touchpadLastContacts, force = true)
                }
            }
            true
        }
    }

    private fun queueTouchpadTouch(contacts: JSONArray, force: Boolean = false) {
        val json = JSONObject().apply {
            put("type", "touchpad"); put("op", "touch")
            put("button", touchpadButtonDown)
            put("contacts", contacts)
        }
        val now = SystemClock.elapsedRealtime()
        if (force || now - touchpadLastSendAt >= 8) {
            handler.removeCallbacks(touchpadFlushRunnable)
            touchpadPending = null
            sendTouchpadTouch(json)
        } else {
            touchpadPending = json
            handler.removeCallbacks(touchpadFlushRunnable)
            handler.postDelayed(touchpadFlushRunnable, 8)
        }
    }

    private fun sendTouchpadTouch(json: JSONObject) {
        touchpadLastSendAt = SystemClock.elapsedRealtime()
        PaaConnection.send(json.toString(), PaaConnection.PRIORITY_URGENT)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (touchpadShowing) hideTouchpad() else super.onBackPressed()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.action == MotionEvent.ACTION_DOWN) onUserActivity()
        return super.dispatchTouchEvent(ev)
    }

    private var lastClockTickSec: Long = -1L
    private val tickRunnable = object : Runnable {
        override fun run() {
            try {
                // ★ 高速化: 100ms間隔でメディア進捗/歌詞を補間表示（表示中タイルのみ・直接更新）
                if (!isBlackout) pagerAdapter?.tick()
                val nowSec = SystemClock.elapsedRealtime() / 1000
                if (nowSec != lastClockTickSec) {
                    lastClockTickSec = nowSec
                    updateClockOverlay()
                }
            } catch (_: Exception) {}
            // 再生中/プレイヤー表示中だけ100ms、それ以外は500msでCPUを抑える
            val fast = mediaDialog?.isShowing == true ||
                (latestMedia?.optBoolean("playing", false) == true)
            handler.postDelayed(this, if (fast) 100 else 500)
        }
    }

    private val clockFmt = SimpleDateFormat("HH:mm", Locale.JAPAN)
    private fun updateClockOverlay() {
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean("clock_overlay", false)) {
            clockOverlay.visibility = View.VISIBLE
            clockOverlay.text = clockFmt.format(Date())
        } else {
            clockOverlay.visibility = View.GONE
        }
    }

    private fun loadSettings() {
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sleepPrevent = prefs.getBoolean("sleep_prevent", true)
        fadeEnabled = prefs.getBoolean("fade_enabled", true)
        fadeTimeoutMs = prefs.getLong("fade_timeout_ms", 60_000L)
        blackoutBrightness = prefs.getBoolean("blackout_brightness", true)
        disconnectSleepEnabled = prefs.getBoolean("disconnect_sleep_enabled", false)
        disconnectSleepSec = prefs.getInt("disconnect_sleep_sec", 15).coerceIn(5, 60)
        wakeOnConnect = prefs.getBoolean("wake_on_connect", false)
        showStatusDot = prefs.getBoolean("show_status_dot", true)
        val brightnessPercent = prefs.getInt("normal_brightness_percent", 70).coerceIn(10, 100)
        normalBrightness = brightnessPercent / 100f
        Log.i(TAG, "設定読込: fadeEnabled=$fadeEnabled timeout=${fadeTimeoutMs}ms brightness=$blackoutBrightness discSleep=$disconnectSleepEnabled/${disconnectSleepSec}s wake=$wakeOnConnect")
    }

    private fun applySettings() {
        if (sleepPrevent) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (::statusDot.isInitialized) updateStatusDot(PaaConnection.isConnected())
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // 画面向き固定
        requestedOrientation = when (prefs.getInt("orientation_lock", 0)) {
            1 -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            2 -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            3 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        applySwipeSensitivity(prefs.getInt("swipe_sensitivity", 50))
        updateClockOverlay()
        // 焼き付き防止
        handler.removeCallbacks(burnInRunnable)
        if (prefs.getBoolean("burn_in_shift", false)) {
            handler.postDelayed(burnInRunnable, 60_000)
        } else if (::viewPager.isInitialized) {
            viewPager.translationX = 0f
            viewPager.translationY = 0f
        }
        if (!isBlackout) setScreenBrightness(normalBrightness)
        scheduleAutoHome()
        resetInactivityTimer()
        // ローカル設定（歌詞ON/OFF・文字サイズ・アートぼかし/暗さ・押下アニメ等）を
        // タイルへ即反映する。再描画しないと旧表示（歌詞/アート）が残り続ける。
        pagerAdapter?.refreshAllTiles()
        if (mediaDialog?.isShowing == true) updateMediaPopup()
    }

    private fun applySwipeSensitivity(sensitivity: Int) {
        // ViewPager2 内部 RecyclerView の touchSlop を調整（失敗しても無害）
        try {
            val rvField = ViewPager2::class.java.getDeclaredField("mRecyclerView")
            rvField.isAccessible = true
            val rv = rvField.get(viewPager) ?: return
            var cls: Class<*>? = rv.javaClass
            var slopField: java.lang.reflect.Field? = null
            while (cls != null && slopField == null) {
                slopField = try { cls.getDeclaredField("mTouchSlop") } catch (_: Exception) { null }
                cls = cls.superclass
            }
            if (slopField == null) return
            slopField.isAccessible = true
            val base = android.view.ViewConfiguration.get(this).scaledTouchSlop
            val factor = 1.6f - sensitivity.coerceIn(0, 100) / 100f * 1.2f
            slopField.setInt(rv, (base * factor).toInt().coerceAtLeast(4))
        } catch (_: Exception) {}
    }

    private val burnInRunnable = object : Runnable {
        override fun run() {
            burnInStep = (burnInStep + 1) % 4
            val d = 2f * resources.displayMetrics.density
            viewPager.translationX = when (burnInStep) { 1 -> d; 3 -> -d; else -> 0f }
            viewPager.translationY = when (burnInStep) { 2 -> d; 0 -> -d; else -> 0f }
            handler.postDelayed(this, 60_000)
        }
    }

    private val autoDimRunnable = Runnable {
        // 音楽画面を開いている間は暗くしない
        if (!isBlackout && mediaDialog?.isShowing != true)
            setScreenBrightness((normalBrightness * 0.3f).coerceAtLeast(0.05f))
    }

    private val autoHomeRunnable = Runnable {
        val home = PaaState.layoutInt("homePage", 0).coerceIn(0, maxOf(0, pageCount - 1))
        if (pageCount > 0 && viewPager.currentItem != home) {
            viewPager.setCurrentItem(home, true)
        }
    }

    private fun scheduleAutoHome() {
        handler.removeCallbacks(autoHomeRunnable)
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val local = prefs.getInt("auto_home_sec_local", -1)
        val sec = if (local > 0) local else PaaState.layoutInt("autoReturnPageSec", 0)
        if (sec > 0) handler.postDelayed(autoHomeRunnable, sec * 1000L)
    }

    /** appearance 全反映: 背景/ビネット/遷移/インジケーター/ページ名/ステータス。 */
    private fun applyAppearance() {
        if (!::rootLayout.isInitialized) return
        val ap = PaaState.appearance
        val bg1 = PaaUi.color(ap.bgColor, Color.BLACK)
        val bg2 = PaaUi.color(ap.bgColor2, bg1)
        rootLayout.background = GradientDrawable(
            PaaUi.orientation(ap.bgGradientAngle), intArrayOf(bg1, bg2))
        if (ap.bgVignette > 0) {
            vignetteOverlay.visibility = View.VISIBLE
            vignetteOverlay.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                gradientType = GradientDrawable.RADIAL_GRADIENT
                gradientRadius = resources.displayMetrics.widthPixels * 0.85f
                colors = intArrayOf(Color.TRANSPARENT,
                    Color.argb((255 * ap.bgVignette / 100f).toInt(), 0, 0, 0))
            }
        } else {
            vignetteOverlay.visibility = View.GONE
        }
        viewPager.setPageTransformer { page, position ->
            when (ap.pageTransition) {
                "fade" -> { page.alpha = 1f - kotlin.math.abs(position); page.scaleY = 1f; page.scaleX = 1f }
                "scale" -> {
                    val sc = 1f - kotlin.math.abs(position) * 0.15f
                    page.scaleX = sc; page.scaleY = sc
                    page.alpha = 1f - kotlin.math.abs(position) * 0.4f
                }
                "none" -> { page.alpha = 1f; page.scaleX = 1f; page.scaleY = 1f }
                else -> {
                    page.alpha = 1f - kotlin.math.abs(position) * 0.3f
                    page.scaleY = 1f - kotlin.math.abs(position) * 0.1f
                    page.scaleX = 1f
                }
            }
        }
        updateStatusDot(PaaConnection.isConnected())
        updatePageName(viewPager.currentItem)
        if (pageCount > 0) setupPageIndicator(pageCount)
    }

    private fun updatePageName(position: Int) {
        if (!::pageNameText.isInitialized) return
        val name = pageNames.getOrNull(position) ?: ""
        if (PaaState.appearance.showPageName && name.isNotEmpty()) {
            pageNameText.text = name
            pageNameText.visibility = View.VISIBLE
            pageNameText.setTextColor(PaaUi.color(PaaState.appearance.accent, Color.WHITE))
        } else {
            pageNameText.visibility = View.GONE
        }
    }

    // ★ 接続状態ドット（左上）: 緑=接続中 / 赤=切断
    private fun updateStatusDot(connected: Boolean) {
        PaaState.connected = connected
        if (!::statusDot.isInitialized) return
        val style = if (PaaState.hasAppearance) PaaState.appearance.statusStyle else "dot"
        if (!showStatusDot || style == "none") {
            statusDot.visibility = View.GONE
            if (::statusPill.isInitialized) statusPill.visibility = View.GONE
            return
        }
        if (style == "pill") {
            statusDot.visibility = View.GONE
            if (::statusPill.isInitialized) {
                statusPill.visibility = View.VISIBLE
                val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val lat = if (prefs.getBoolean("show_latency", false) && PaaState.latencyMs >= 0)
                    " ${PaaState.latencyMs}ms" else ""
                statusPill.text = (if (connected) "● 接続中" else "● 切断") + lat
                statusPill.setTextColor(if (connected)
                    PaaUi.color(PaaState.appearance.accent, Color.GREEN) else Color.rgb(255, 120, 120))
            }
            return
        }
        if (::statusPill.isInitialized) statusPill.visibility = View.GONE
        statusDot.visibility = View.VISIBLE
        statusDot.setBackgroundResource(if (connected) R.drawable.status_dot_on else R.drawable.status_dot_off)
    }

    @Suppress("DEPRECATION")
    private fun applyFullscreen() {
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            setupWindowTransparency()
            applyFullscreen()
        }
    }

    private fun setScreenBrightness(brightness: Float) {
        try {
            val lp = window.attributes
            lp.screenBrightness = brightness
            window.attributes = lp
            Log.i(TAG, "輝度設定: $brightness")
        } catch (e: Exception) { Log.w(TAG, "輝度設定失敗", e) }
    }

    private val blackoutRunnable = Runnable { startBlackout() }
    private val disconnectSleepRunnable = Runnable { performDisconnectSleep() }

    private fun resetInactivityTimer() {
        handler.removeCallbacks(blackoutRunnable)
        handler.removeCallbacks(autoDimRunnable)
        val prefsDim = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefsDim.getBoolean("auto_dim_enabled", false) && !isBlackout &&
            mediaDialog?.isShowing != true) {
            setScreenBrightness(normalBrightness)
            handler.postDelayed(autoDimRunnable,
                prefsDim.getInt("auto_dim_sec", 30).coerceIn(10, 580) * 1000L)
        }
        // 切断スリープによる消灯は、無操作タイマーでは復帰させない（接続時設定かタッチで復帰）
        if (isBlackout && !blackoutByDisconnect) restoreScreen()
        if (fadeEnabled && mediaDialog?.isShowing != true) {
            handler.postDelayed(blackoutRunnable, fadeTimeoutMs)
            Log.d(TAG, "無操作タイマー開始: ${fadeTimeoutMs}ms")
        } else {
            Log.d(TAG, "無操作タイマー無効")
        }
    }

    private fun onUserActivity() {
        handler.removeCallbacks(disconnectSleepRunnable)
        if (isBlackout) restoreScreen()
        resetInactivityTimer()
    }

    private fun startBlackout() {
        if (isBlackout || isFading || !fadeEnabled) return
        blackoutByDisconnect = false
        doBlackout()
    }

    // ★ 切断後スリープ: デバイス管理が有効なら本物の端末スリープ（画面オフ＋ロック）、
    //   未許可ならブラックアウト（真っ黒＋輝度0）で代用する
    private fun performDisconnectSleep() {
        if (isDeviceAdminActive()) {
            try {
                val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
                dpm.lockNow()
                Log.i(TAG, "★ 端末スリープ (lockNow)")
                return
            } catch (e: Exception) {
                Log.w(TAG, "lockNow 失敗、ブラックアウトで代用: ${e.message}")
            }
        }
        startDisconnectBlackout()
    }

    private fun isDeviceAdminActive(): Boolean {
        return try {
            val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            dpm.isAdminActive(ComponentName(this, PaaDeviceAdminReceiver::class.java))
        } catch (_: Exception) { false }
    }

    // ★ 切断後スリープ（代用）: 無操作フェードの設定とは独立に画面を消す
    private fun startDisconnectBlackout() {
        if (isBlackout || isFading) return
        blackoutByDisconnect = true
        doBlackout()
    }

    private fun doBlackout() {
        Log.i(TAG, "★ ブラックアウト開始 (disconnect=$blackoutByDisconnect)")
        isFading = true
        blackoutOverlay.alpha = 0f
        blackoutOverlay.visibility = View.VISIBLE
        blackoutOverlay.bringToFront()
        blackoutOverlay.animate().alpha(1f).setDuration(800).withEndAction {
            isBlackout = true
            isFading = false
            if (blackoutBrightness) {
                setScreenBrightness(0f)
            }
            Log.i(TAG, "★ ブラックアウト完了 (brightness=$blackoutBrightness)")
        }.start()
    }

    private fun restoreScreen() {
        handler.removeCallbacks(blackoutRunnable)
        handler.removeCallbacks(disconnectSleepRunnable)
        blackoutOverlay.animate().cancel()
        blackoutOverlay.alpha = 0f
        blackoutOverlay.visibility = View.GONE
        setScreenBrightness(normalBrightness)
        isBlackout = false
        isFading = false
        blackoutByDisconnect = false
        resetInactivityTimer()
    }

    // ★ 接続が確立した時
    private fun onConnected() {
        handler.removeCallbacks(disconnectSleepRunnable)
        updateStatusDot(true)
        // 切断スリープ（本物のスリープ含む）からの復帰: 設定がオンなら画面を点灯させる
        if (wakeOnConnect) wakeScreen()
        if (isBlackout) {
            // 切断スリープで消灯中なら「接続時自動点灯」がオンの時だけ起こす。
            // 無操作フェードの消灯は従来どおり接続で復帰する。
            if (!blackoutByDisconnect || wakeOnConnect) restoreScreen()
        }
        resetInactivityTimer()
    }

    // ★ 画面が消えている場合に WakeLock で点灯させる（接続時自動点灯）
    private fun wakeScreen() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isInteractive) {
                @Suppress("DEPRECATION")
                val wl = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                        PowerManager.ACQUIRE_CAUSES_WAKEUP or
                        PowerManager.ON_AFTER_RELEASE,
                    "PaaDesk:wakeOnConnect"
                )
                wl.acquire(5000)
                Log.i(TAG, "★ WakeLock で画面点灯")
            }
        } catch (e: Exception) {
            Log.w(TAG, "画面点灯失敗: ${e.message}")
        }
    }

    // ★ 接続が切れた時
    private fun onDisconnected() {
        updateStatusDot(false)
        if (disconnectSleepEnabled) {
            handler.removeCallbacks(disconnectSleepRunnable)
            handler.postDelayed(disconnectSleepRunnable, disconnectSleepSec * 1000L)
            Log.i(TAG, "切断: ${disconnectSleepSec}秒後にスリープ予約")
        } else if (isBlackout && !blackoutByDisconnect) {
            restoreScreen()
        }
    }

    private fun setDebug(msg: String) {
        // ★ デバッグ表示無効化（ログのみ）
        Log.d(TAG, "[Debug] $msg")
    }

    private fun helloJson(): String = JSONObject().apply {
        put("type", "hello"); put("app", "PaaDesk"); put("version", "2.0.0")
        put("caps", JSONArray(listOf("artwork", "lyrics", "theme", "ping", "pressSeq")))
    }.toString()

    /**
     * ★ 高速化: 64KBチャンクで読み、改行位置を走査する（1バイトずつ読まない）。
     * 8MB 上限付き。超えたら例外→切断して再接続。
     */
    private class LineReader(private val input: BufferedInputStream) {
        private val chunk = ByteArray(64 * 1024)
        private var start = 0
        private var end = 0
        private var pending: ByteArrayOutputStream? = null

        fun readLine(): String? {
            while (true) {
                if (start >= end) {
                    val n = input.read(chunk)
                    if (n == -1) {
                        val p = pending ?: return null
                        pending = null
                        return if (p.size() == 0) null else p.toString("UTF-8").trimEnd('\r')
                    }
                    start = 0
                    end = n
                }
                var i = start
                while (i < end && chunk[i] != '\n'.code.toByte()) i++
                if (i < end) {
                    // 改行発見
                    val line: String
                    val p = pending
                    if (p == null) {
                        line = String(chunk, start, i - start, Charsets.UTF_8)
                    } else {
                        p.write(chunk, start, i - start)
                        if (p.size() > 8 * 1024 * 1024) throw Exception("受信バッファ上限超過")
                        line = p.toString("UTF-8")
                        pending = null
                    }
                    start = i + 1
                    return line.trimEnd('\r')
                } else {
                    // チャンク全体が1行の途中
                    val p = pending ?: ByteArrayOutputStream().also { pending = it }
                    p.write(chunk, start, end - start)
                    if (p.size() > 8 * 1024 * 1024) throw Exception("受信バッファ上限超過")
                    start = end
                }
            }
        }
    }

    private fun startConnectionLoop() {
        connectionJob = scope.launch {
            val retryBaseSec = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getInt("retry_interval_sec", 1).coerceIn(1, 15)
            var backoffMs = retryBaseSec * 1000L
            while (isActive) {
                var connectedFlag = false
                try {
                    setDebug("接続中...")
                    val sock = Socket()
                    sock.tcpNoDelay = true
                    sock.keepAlive = true
                    try {
                        sock.receiveBufferSize = 256 * 1024
                        sock.sendBufferSize = 64 * 1024
                    } catch (_: Exception) {}
                    sock.connect(InetSocketAddress("127.0.0.1", PORT), 3000)
                    socket = sock
                    val writer = PrintWriter(sock.getOutputStream(), true)

                    PaaConnection.setWriter(writer)

                    val input = BufferedInputStream(sock.getInputStream(), 64 * 1024)

                    Log.i(TAG, "接続成功")
                    connectedFlag = true
                    backoffMs = retryBaseSec * 1000L
                    setDebug("接続OK")
                    writer.println(helloJson())
                    writer.flush()
                    withContext(Dispatchers.Main) { onConnected() }

                    val reader = LineReader(input)
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        val l = line ?: continue
                        if (l.isNotEmpty()) handleMessage(l)
                    }
                } catch (e: Exception) {
                    // バックオフ 1→2→4→8→15秒上限＋ジッタ（初回は設定値）
                    val jitter = Random.nextLong(0, 400)
                    Log.w(TAG, "切断、${backoffMs + jitter}ms後リトライ: ${e.message}")
                    setDebug("切断: ${e.message}")
                    delay(backoffMs + jitter)
                    backoffMs = (backoffMs * 2).coerceAtMost(15000L)
                } finally {
                    try { socket?.close() } catch (_: Exception) {}
                    socket = null
                    PaaConnection.clearWriter()
                    if (connectedFlag) {
                        // 確立していた接続が切れた時だけ、切断時処理（スリープ予約・ドット更新）を走らせる
                        handler.post { onDisconnected() }
                    }
                }
            }
        }
    }

    /** media マージ: artwork/lyrics が省略されたら前回値を保持する。 */
    private fun mergeMedia(incoming: JSONObject): JSONObject {
        val prev = latestMedia
        val merged = JSONObject()
        if (prev != null) {
            val keys = prev.keys()
            while (keys.hasNext()) { val k = keys.next(); merged.put(k, prev.opt(k)) }
        }
        val keys = incoming.keys()
        while (keys.hasNext()) { val k = keys.next(); merged.put(k, incoming.opt(k)) }
        // 曲が変わったら前曲のアート/歌詞は引き継がない（古い表示防止）。
        // 停止（trackKey空 / title空 / available=false）を挟んだ場合も必ず破棄する。
        // ※ 以前は新旧trackKeyが両方非空で異なる時だけ破棄していたため、
        //   「曲A→停止→曲B」で曲Aのアート/歌詞が曲Bに残留していた。
        val prevKey = prev?.optString("trackKey", "") ?: ""
        val newKey = incoming.optString("trackKey", "")
        val stopped = newKey.isEmpty() || incoming.optString("title", "").isEmpty() ||
            (incoming.has("available") && !incoming.optBoolean("available", false))
        val trackChanged = newKey != prevKey
        if (stopped) {
            merged.remove("artwork")
            merged.remove("artworkUrl")
            merged.remove("lyrics")
            merged.remove("artworkStatus")
            merged.remove("lyricsStatus")
        } else if (trackChanged) {
            if (!incoming.has("artwork")) merged.remove("artwork")
            if (!incoming.has("artworkUrl")) merged.remove("artworkUrl")
            if (!incoming.has("lyrics")) merged.remove("lyrics")
            if (!incoming.has("artworkStatus")) merged.remove("artworkStatus")
            if (!incoming.has("lyricsStatus")) merged.remove("lyricsStatus")
        }
        // 取得結果が notfound/error/off なら、その曲用に新規提供されていない
        // 旧アート/旧歌詞は残さない（前曲の表示が居座るのを防ぐ）。
        // 同一曲で省略された場合（statusが ok/loading 等）は保持を壊さない。
        val artStatus = incoming.optString("artworkStatus", "")
        if (!stopped && artStatus in setOf("notfound", "error", "off") &&
            !incoming.has("artwork")) {
            merged.remove("artwork")
            merged.remove("artworkUrl")
        }
        val lyrStatus = incoming.optString("lyricsStatus", "")
        if (!stopped && lyrStatus in setOf("notfound", "error", "off") &&
            !incoming.has("lyrics")) {
            merged.remove("lyrics")
        }
        // 歌詞は最大200行・plain最大4000字に切り詰めて保持（メモリ据え置き）
        merged.optJSONObject("lyrics")?.let { lyr ->
            val synced = lyr.optJSONArray("synced")
            if (synced != null && synced.length() > 200) {
                val trimmed = JSONArray()
                for (i in 0 until 200) trimmed.put(synced.opt(i))
                lyr.put("synced", trimmed)
            }
            val plain = lyr.optString("plain", "")
            if (plain.length > 4000) lyr.put("plain", plain.take(4000))
        }
        latestMedia = merged
        latestMediaAt = SystemClock.elapsedRealtime()
        return merged
    }

    /**
     * 受信メッセージ処理（IOスレッド）。
     * ★ 高速化: JSONパースはここ（IO）で行い、UI適用は handler.post で投げて
     *   受信ループを止めない。layout/info の適用待ちで後続 ack の受信が遅れない。
     */
    private fun handleMessage(jsonLine: String) {
        try {
            val msg = JSONObject(jsonLine)
            when (msg.optString("type")) {
                "welcome" -> {
                    Log.i(TAG, "welcome v=${msg.optString("version")} rev=${msg.optInt("layoutRev")}")
                }
                "layout" -> {
                    val pages = msg.optJSONArray("pages") ?: JSONArray()
                    // appearance のパースも IO 側で済ませる
                    val appearanceObj = msg.optJSONObject("appearance")
                    val parsedAppearance = appearanceObj?.let { Appearance.parse(it) }
                    val appearanceKey = appearanceObj?.toString() ?: ""
                    val settingsObj = msg.optJSONObject("settings")
                    val toggleObj = msg.optJSONObject("toggleStates")
                    val hash = msg.optString("hash", "")
                    val forceLayout = msg.optBoolean("force", false)
                    handler.post {
                        var appearanceChanged = false
                        if (parsedAppearance != null) {
                            PaaState.appearance = parsedAppearance
                            PaaState.hasAppearance = true
                            if (appearanceKey != lastAppearanceKey) {
                                lastAppearanceKey = appearanceKey
                                appearanceChanged = true
                            }
                        }
                        // settings は毎回置き換える。旧PC（settings/opacityV2 無し）に
                        // 繋ぎ替えた時に前回の opacityV2=true が残ると、旧解釈の
                        // opacity 0 が完全透明になって全タイルが消えてしまう。
                        val prevOpacityV2 = PaaState.layoutBool("opacityV2", false)
                        PaaState.layoutSettings = settingsObj
                        if (settingsObj != null) scheduleAutoHome()
                        val opacityV2Changed =
                            prevOpacityV2 != PaaState.layoutBool("opacityV2", false)
                        if (toggleObj != null) {
                            val keys = toggleObj.keys()
                            while (keys.hasNext()) {
                                val k = keys.next()
                                PaaState.toggleStates[k] = toggleObj.optBoolean(k, false)
                            }
                            pagerAdapter?.refreshBadges()
                        }
                        applyLayout(pages, hash, forceLayout)
                        if (opacityV2Changed && pageCount > 0) {
                            // opacity の解釈が切り替わった。同一hashで applyLayout が
                            // 再構築を省いた場合でも alpha を付け直す。
                            pagerAdapter?.updatePages(lastPages)
                        }
                        if (appearanceChanged) {
                            // 角丸・枠・グラデーション等の全体設定をタイルへ即反映する
                            applyAppearance()
                            if (pageCount > 0) pagerAdapter?.updatePages(lastPages)
                        }
                        resetInactivityTimer()
                    }
                    // 画像は表示を待たせず裏で事前デコード
                    preloadLayoutImages(pages)
                }
                "ping" -> {
                    val seq = msg.optInt("seq", -1)
                    val t = msg.optLong("t", 0L)
                    if (t > 0) {
                        val diff = System.currentTimeMillis() - t
                        if (diff in 0..10_000) PaaState.latencyMs = diff
                    }
                    val pong = JSONObject().apply {
                        put("type", "pong")
                        if (seq >= 0) put("seq", seq)
                    }
                    PaaConnection.send(pong.toString(), PaaConnection.PRIORITY_URGENT)
                    handler.post { updateStatusDot(true) }
                }
                "ack" -> {
                    val ackId = msg.optString("id", "")
                    val ackOk = msg.optBoolean("ok", false)
                    val ackError = msg.optString("error", "")
                    if (msg.has("state")) {
                        var key = msg.optString("stateKey", "")
                        if (key.isEmpty()) {
                            outer@ for (i in 0 until lastPages.length()) {
                                val btns = lastPages.optJSONObject(i)?.optJSONArray("buttons") ?: continue
                                for (j in 0 until btns.length()) {
                                    val b = btns.optJSONObject(j) ?: continue
                                    if (b.optString("id", "") == ackId) {
                                        key = b.optJSONObject("action")?.optString("stateKey", "") ?: ""
                                        break@outer
                                    }
                                }
                            }
                        }
                        if (key.isEmpty()) key = ackId
                        PaaState.toggleStates[key] = msg.optBoolean("state", false)
                    }
                    // ack はまとめず即時反映（楽観表示の確定/差し替え）
                    handler.post {
                        if (ackId.isNotEmpty()) pagerAdapter?.flashAck(ackId, ackOk)
                        if (!ackOk && ackError.isNotEmpty()) {
                            Toast.makeText(this@MainActivity, ackError.take(80),
                                Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                "gotoPage" -> {
                    val page = msg.optInt("page", 0)
                    handler.post {
                        viewPager.setCurrentItem(page, true)
                        resetInactivityTimer()
                    }
                }
                "info" -> {
                    val key = msg.optString("key", "")
                    val data = msg.optJSONObject("data")
                    if (key.isNotEmpty() && data != null) {
                        if (key == "volume") captureVolume(data)
                        val deliver = if (key == "media") mergeMedia(data) else data
                        if (key == "media") preloadArtwork(deliver)
                        queueInfo(key, deliver)
                        if ((key == "media" || key == "volume") &&
                            mediaDialog?.isShowing == true) {
                            handler.post { updateMediaPopup() }
                        }
                    }
                }
                "touchpadStatus" -> {
                    val state = msg.optString("state", "")
                    val error = msg.optString("error", "")
                    handler.post { onTouchpadStatus(state, error) }
                }
                "ytList" -> {
                    val data = msg.optJSONObject("data")
                    if (data != null) handler.post { onYtListResult(data) }
                }
                "info_snapshot" -> {
                    val data = msg.optJSONObject("data")
                    if (data != null) {
                        captureVolume(data.optJSONObject("volume"))
                        data.optJSONObject("media")?.let {
                            val merged = mergeMedia(it)
                            data.put("media", merged)
                            preloadArtwork(merged)
                        }
                        queueSnapshot(data)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "メッセージエラー: ${e.message}")
        }
    }

    /** info "volume" {level, muted} の直近値を保持する（ポップアップ初期値用）。 */
    private fun captureVolume(data: JSONObject?) {
        if (data == null) return
        val level = data.optInt("level", -1)
        if (level in 0..100) {
            latestVolumeLevel = level
            latestVolumeMuted = data.optBoolean("muted", false)
        }
    }

    /** アートは受信直後（IO）に裏デコード開始し、タイル描画時にはキャッシュヒットさせる。 */
    private fun preloadArtwork(media: JSONObject) {
        val artwork = media.optString("artwork", "")
        if (artwork.isNotEmpty()) PaaImageCache.preload(artwork, 512)
    }

    private fun preloadLayoutImages(pages: JSONArray) {
        try {
            for (i in 0 until pages.length()) {
                val page = pages.optJSONObject(i) ?: continue
                val bg = page.optString("background", "")
                if (bg.isNotEmpty()) PaaImageCache.preload(bg)
                val buttons = page.optJSONArray("buttons") ?: continue
                for (j in 0 until buttons.length()) {
                    val btn = buttons.optJSONObject(j) ?: continue
                    val icon = btn.optString("icon", "")
                    if (icon.isNotEmpty()) PaaImageCache.preload(icon)
                    val infoImg = btn.optString("infoImage", "")
                    if (infoImg.isNotEmpty()) PaaImageCache.preload(infoImg)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "preload エラー: ${e.message}")
        }
    }

    /** レイアウト適用（メインスレッド）。画像デコード完了を待たず即座に反映する。 */
    private fun applyLayout(pages: JSONArray, serverHash: String = "", force: Boolean = false) {
        val hash = if (serverHash.isNotEmpty()) serverHash
            else pages.length().toString() + ":" + pages.toString().hashCode()
        if (!force && hash == lastLayoutHash) {
            // 同一レイアウト: 再構築しない（appearance/settings/toggle は適用済み）
            return
        }
        lastLayoutHash = hash
        pageCount = pages.length()
        lastPages = pages
        pageNames = (0 until pages.length()).map { i ->
            val pg = pages.optJSONObject(i)
            pg?.optString("name", "")?.ifEmpty { pg.optString("title", "") } ?: ""
        }
        pagerAdapter?.updatePages(pages)
        setupPageIndicator(pages.length())
        updatePageName(viewPager.currentItem)
        pagerAdapter?.refreshPage(viewPager.currentItem)
    }

    // ============================================================
    // ★ メディア操作ポップアップ（メディアタイルのタップで開く）
    // ============================================================
    private fun showMediaPopup() {
        if (mediaDialog?.isShowing == true) return
        playerLyricIndex = Int.MIN_VALUE
        playerLyricTrackKey = ""
        playerLyricAnimUntil = 0L
        ytListShowing = false
        ytListMode = "queue"
        ytListQueueSig = ""
        ytQueueCenteredIndex = -1
        val dialog = Dialog(this)
        dialog.setContentView(R.layout.media_popup)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        val dm = resources.displayMetrics
        // ダイアログではなく全画面プレイヤーとして開く
        dialog.window?.setLayout(
            android.view.WindowManager.LayoutParams.MATCH_PARENT,
            android.view.WindowManager.LayoutParams.MATCH_PARENT)
        dialog.window?.setDimAmount(0f)
        // 背景アートがダイアログの角丸を貫通しないようルートでクリップする
        dialog.findViewById<View>(R.id.mediaPopupContainer)?.let { root ->
            val r = 0f
            root.outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: android.view.View, o: android.graphics.Outline) {
                    o.setRoundRect(0, 0, v.width, v.height, r)
                }
            }
            root.clipToOutline = true
        }
        // ダイアログ側の輝度も通常に戻す（Activity側の減光に引っ張られない）
        dialog.window?.let { w ->
            val lp = w.attributes
            lp.screenBrightness = normalBrightness
            w.attributes = lp
        }
        layoutMediaPopup(dialog)

        dialog.findViewById<ImageButton>(R.id.btnMediaPrev).setOnClickListener { sendMediaAction("prev") }
        dialog.findViewById<ImageButton>(R.id.btnMediaNext).setOnClickListener { sendMediaAction("next") }
        dialog.findViewById<ImageButton>(R.id.btnMediaPlayPause).setOnClickListener { sendMediaAction("playpause") }
        dialog.findViewById<ImageButton>(R.id.btnMediaBack10).setOnClickListener { sendMediaAction("seekBy", -10) }
        dialog.findViewById<ImageButton>(R.id.btnMediaFwd10).setOnClickListener { sendMediaAction("seekBy", 10) }
        dialog.findViewById<ImageButton>(R.id.btnMediaClose).setOnClickListener { dialog.dismiss() }
        dialog.findViewById<ImageButton>(R.id.btnMediaShuffle).setOnClickListener { sendMediaAction("shuffle") }
        dialog.findViewById<ImageButton>(R.id.btnMediaRepeat).setOnClickListener { sendMediaAction("repeat") }
        dialog.findViewById<ImageButton>(R.id.btnMediaQueue).setOnClickListener { toggleYtListPanel() }
        setupYtListPanel(dialog)
        val volume = dialog.findViewById<SeekBar>(R.id.mediaVolume)
        volume.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    dialog.findViewById<TextView>(R.id.mediaVolumeLabel).text = "音量 $progress%"
                    // ★ ドラッグ中も80ms間隔で即送信（離すまで待たない）。古い値はキューで置換。
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastVolumeSendAt >= 80) {
                        lastVolumeSendAt = now
                        sendMediaAction("volumeSet", progress)
                    }
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) { mediaVolumeDragging = true }
            override fun onStopTrackingTouch(sb: SeekBar?) {
                mediaVolumeDragging = false
                sendMediaAction("volumeSet", sb?.progress ?: 0)
            }
        })

        val seek = dialog.findViewById<SeekBar>(R.id.mediaSeek)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    dialog.findViewById<TextView>(R.id.mediaPos).text = fmtTime(progress)
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) { mediaSeekDragging = true }
            override fun onStopTrackingTouch(sb: SeekBar?) {
                mediaSeekDragging = false
                sendMediaAction("seekTo", sb?.progress ?: 0)
            }
        })

        dialog.window?.decorView?.setOnTouchListener { _, ev ->
            if (ev.action == MotionEvent.ACTION_DOWN) {
                onUserActivity()
                setScreenBrightness(normalBrightness)
                dialog.window?.let { w ->
                    val lp = w.attributes
                    lp.screenBrightness = normalBrightness
                    w.attributes = lp
                }
            }
            false
        }
        dialog.setOnDismissListener {
            handler.removeCallbacks(mediaRefreshRunnable)
            mediaDialog = null
            resetInactivityTimer()
        }
        mediaDialog = dialog
        onUserActivity()
        styleMediaButtonsMaterial(dialog)
        updateMediaPopup()
        dialog.show()
        dialog.window?.decorView?.let { root ->
            root.alpha = 0f
            root.animate().alpha(1f).setDuration(300).start()
        }
        handler.removeCallbacks(mediaRefreshRunnable)
        handler.postDelayed(mediaRefreshRunnable, 100)
    }

    /**
     * ポップアップのカードサイズと積み方向を画面サイズに連動させる。
     * 横画面: 左カード＋右カラム。カード辺 = min(300dp, 画面高さ60%, 画面幅40%)。
     * 縦画面（幅<高さ）: 縦積み。カード辺 = min(300dp, 画面幅62%, 画面高さ38%)。
     */
    private fun layoutMediaPopup(dialog: Dialog) {
        val dm = resources.displayMetrics
        val density = dm.density
        val portrait = dm.widthPixels < dm.heightPixels
        val cardPx = if (portrait) {
            minOf(300f * density, dm.widthPixels * 0.62f, dm.heightPixels * 0.38f)
        } else {
            minOf(300f * density, dm.heightPixels * 0.78f, dm.widthPixels * 0.40f)
        }.toInt().coerceAtLeast((80f * density).toInt())

        val root = dialog.findViewById<LinearLayout>(R.id.mediaPopupRoot)
        val frame = dialog.findViewById<View>(R.id.mediaArtworkFrame)
        val right = dialog.findViewById<LinearLayout>(R.id.mediaPopupRight)
        root.orientation =
            if (portrait) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        root.gravity =
            if (portrait) Gravity.CENTER_HORIZONTAL else Gravity.CENTER_VERTICAL

        (frame.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.width = cardPx
            lp.height = cardPx
            if (portrait) {
                lp.marginEnd = 0
                lp.bottomMargin = (16f * density).toInt()
                lp.gravity = Gravity.CENTER_HORIZONTAL
            } else {
                lp.marginEnd = (24f * density).toInt()
                lp.bottomMargin = 0
                lp.gravity = Gravity.CENTER_VERTICAL
            }
            frame.layoutParams = lp
        }
        (right.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            if (portrait) {
                lp.width = LinearLayout.LayoutParams.MATCH_PARENT
                lp.weight = 0f
            } else {
                lp.width = 0
                lp.weight = 1f
            }
            lp.height = LinearLayout.LayoutParams.WRAP_CONTENT
            right.layoutParams = lp
        }
    }

    /** 前曲アートの残留消去: 背景・カードを消し、空表示（♪）を出す。 */
    private fun clearPopupArtwork(dialog: Dialog) {
        val artworkView = dialog.findViewById<ImageView>(R.id.mediaArtwork)
        artworkView.animate().cancel()
        artworkView.setImageBitmap(null)
        artworkView.tag = null
        artworkView.visibility = View.GONE
        dialog.findViewById<View>(R.id.mediaArtworkDim).visibility = View.GONE
        val card = dialog.findViewById<ImageView>(R.id.mediaArtworkCard)
        card.animate().cancel()
        card.setImageBitmap(null)
        card.alpha = 1f
        card.scaleX = 1f
        card.scaleY = 1f
        dialog.findViewById<ImageView>(R.id.mediaArtworkEmpty).visibility = View.VISIBLE
    }

    /** Material Design 3: ピル形・tonal surface・state layer(ripple) */
    private fun styleMediaButtonsMaterial(dialog: Dialog) {
        val ids = listOf(R.id.btnMediaShuffle, R.id.btnMediaPrev, R.id.btnMediaBack10,
            R.id.btnMediaFwd10, R.id.btnMediaNext, R.id.btnMediaRepeat, R.id.btnMediaClose,
            R.id.btnMediaQueue, R.id.btnListBack, R.id.btnMediaSearch,
            R.id.btnMiniPrev, R.id.btnMiniNext)
        for (id in ids) {
            val b = dialog.findViewById<ImageButton>(id) ?: continue
            val bg = android.graphics.drawable.GradientDrawable()
            bg.shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            bg.cornerRadius = 999f
            bg.setColor(android.graphics.Color.argb(46, 255, 255, 255))
            bg.setStroke((1 * resources.displayMetrics.density).toInt(), android.graphics.Color.argb(70, 255, 255, 255))
            b.background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(
                    android.graphics.Color.argb(70, 255, 255, 255)), bg, null)
            b.stateListAnimator = null
            b.elevation = 0f
        }
        val play = dialog.findViewById<ImageButton>(R.id.btnMediaPlayPause)
        val pbg = android.graphics.drawable.GradientDrawable()
        pbg.shape = android.graphics.drawable.GradientDrawable.RECTANGLE
        pbg.cornerRadius = 999f
        pbg.setColor(android.graphics.Color.WHITE)
        play.background = android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(
                android.graphics.Color.argb(60, 0, 0, 0)), pbg, null)
        play.stateListAnimator = null
        play.imageTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.rgb(17, 17, 17))
    }

    /** アートワークの平均色（Apple Music風にUIへ色合いを付ける） */
    private fun dominantColor(bmp: android.graphics.Bitmap): Int {
        return try {
            val small = android.graphics.Bitmap.createScaledBitmap(bmp, 16, 16, true)
            var r = 0L; var g = 0L; var b = 0L; var n = 0
            for (x in 0 until 16) for (y in 0 until 16) {
                val c = small.getPixel(x, y)
                r += android.graphics.Color.red(c); g += android.graphics.Color.green(c)
                b += android.graphics.Color.blue(c); n++
            }
            android.graphics.Color.rgb((r / n).toInt(), (g / n).toInt(), (b / n).toInt())
        } catch (_: Exception) { android.graphics.Color.DKGRAY }
    }


    // ============================================================
    // ★ YouTube Musicリストパネル
    // プレイヤーパネル（歌詞・タイトル・ボタン）と切り替わる。
    // キュー / アーティスト / アルバム / 検索 / 再生リスト。
    // ============================================================
    private val ytListModes = listOf(
        "queue" to "キュー",
        "artist" to "アーティスト",
        "album" to "アルバム",
        "search" to "検索",
        "playlists" to "再生リスト",
    )

    private fun pillBg(active: Boolean): android.graphics.drawable.Drawable {
        val bg = GradientDrawable()
        bg.shape = GradientDrawable.RECTANGLE
        bg.cornerRadius = 999f
        bg.setColor(if (active) Color.WHITE else Color.argb(46, 255, 255, 255))
        if (!active) bg.setStroke(
            (1 * resources.displayMetrics.density).toInt(), Color.argb(70, 255, 255, 255))
        return android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(
                Color.argb(if (active) 60 else 70, if (active) 0 else 255,
                    if (active) 0 else 255, if (active) 0 else 255)), bg, null)
    }

    private fun setupYtListPanel(dialog: Dialog) {
        val chips = dialog.findViewById<LinearLayout>(R.id.mediaListChips)
        chips.removeAllViews()
        val d = resources.displayMetrics.density
        for ((mode, label) in ytListModes) {
            val chip = TextView(this)
            chip.text = label
            chip.tag = mode
            chip.textSize = 14f
            chip.setPadding((16 * d).toInt(), (8 * d).toInt(), (16 * d).toInt(), (8 * d).toInt())
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.marginEnd = (8 * d).toInt()
            chip.layoutParams = lp
            chip.setOnClickListener { selectYtListMode(mode) }
            chips.addView(chip)
        }
        val recycler = dialog.findViewById<RecyclerView>(R.id.mediaListRecycler)
        recycler.layoutManager = LinearLayoutManager(this)
        ytListAdapter = YtListAdapter()
        recycler.adapter = ytListAdapter
        dialog.findViewById<TextView>(R.id.mediaListStatus).setOnClickListener {
            ytListLastRequest?.let { requestYtList(JSONObject(it.toString())) }
        }
        dialog.findViewById<ImageButton>(R.id.btnListBack).setOnClickListener {
            toggleYtListPanel(show = false)
        }
        dialog.findViewById<ImageButton>(R.id.btnMediaSearch).setOnClickListener {
            submitYtSearch()
        }
        val input = dialog.findViewById<EditText>(R.id.mediaSearchInput)
        input.background = pillBg(false)
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) { submitYtSearch(); true } else false
        }
        dialog.findViewById<ImageButton>(R.id.btnMiniPrev).setOnClickListener { sendMediaAction("prev") }
        dialog.findViewById<ImageButton>(R.id.btnMiniNext).setOnClickListener { sendMediaAction("next") }
        val miniPlay = dialog.findViewById<ImageButton>(R.id.btnMiniPlayPause)
        miniPlay.setOnClickListener { sendMediaAction("playpause") }
        val pbg = GradientDrawable()
        pbg.shape = GradientDrawable.RECTANGLE
        pbg.cornerRadius = 999f
        pbg.setColor(Color.WHITE)
        miniPlay.background = android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(Color.argb(60, 0, 0, 0)), pbg, null)
        miniPlay.imageTintList =
            android.content.res.ColorStateList.valueOf(Color.rgb(17, 17, 17))
        // ミニバーのアートは角丸に
        val miniArt = dialog.findViewById<ImageView>(R.id.mediaMiniArtwork)
        val r = 10f * d
        miniArt.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(v: View, o: android.graphics.Outline) {
                o.setRoundRect(0, 0, v.width, v.height, r)
            }
        }
        miniArt.clipToOutline = true
        updateYtChips(dialog)
    }

    private fun updateYtChips(dialog: Dialog) {
        val chips = dialog.findViewById<LinearLayout>(R.id.mediaListChips) ?: return
        for (i in 0 until chips.childCount) {
            val chip = chips.getChildAt(i) as? TextView ?: continue
            val active = chip.tag == ytListMode ||
                (ytListMode in setOf("playlist", "browse") && chip.tag == "playlists")
            chip.background = pillBg(active)
            chip.setTextColor(if (active) Color.rgb(17, 17, 17) else Color.WHITE)
            chip.typeface = if (active) android.graphics.Typeface.DEFAULT_BOLD
                else android.graphics.Typeface.DEFAULT
        }
        dialog.findViewById<View>(R.id.mediaSearchRow).visibility =
            if (ytListMode == "search") View.VISIBLE else View.GONE
    }

    /** プレイヤーパネル ⇄ リストパネル。右パネルの高さは固定して跳ねさせない。 */
    private fun toggleYtListPanel(show: Boolean = !ytListShowing) {
        val dialog = mediaDialog ?: return
        val player = dialog.findViewById<View>(R.id.mediaPlayerPanel)
        val list = dialog.findViewById<View>(R.id.mediaListPanel)
        val right = dialog.findViewById<LinearLayout>(R.id.mediaPopupRight)
        if (show == ytListShowing && list.visibility == (if (show) View.VISIBLE else View.GONE)) {
            if (show) selectYtListMode(ytListMode)
            return
        }
        ytListShowing = show
        val d = resources.displayMetrics.density
        if (show) {
            // プレイヤーの高さを測ってリスト側に固定（中身で伸び縮みしない）
            val h = player.height.takeIf { it > 0 }
                ?: (resources.displayMetrics.heightPixels * 0.62f).toInt()
            list.layoutParams = list.layoutParams.apply { height = h }
            player.visibility = View.GONE
            list.visibility = View.VISIBLE
            list.alpha = 0f
            list.translationX = 28f * d
            list.animate().alpha(1f).translationX(0f).setDuration(300)
                .setInterpolator(android.view.animation.DecelerateInterpolator(1.8f)).start()
            selectYtListMode(ytListMode)
        } else {
            list.visibility = View.GONE
            player.visibility = View.VISIBLE
            player.alpha = 0f
            player.translationX = -28f * d
            player.animate().alpha(1f).translationX(0f).setDuration(300)
                .setInterpolator(android.view.animation.DecelerateInterpolator(1.8f)).start()
        }
    }

    private fun selectYtListMode(mode: String) {
        val dialog = mediaDialog ?: return
        ytListMode = mode
        updateYtChips(dialog)
        if (mode != "queue") {
            dialog.findViewById<RecyclerView>(R.id.mediaListRecycler)?.let {
                setYtQueueCenterPadding(it, enabled = false)
            }
        }
        val media = latestMedia
        when (mode) {
            "queue" -> {
                setYtListTitle("再生キュー")
                ytListQueueSig = ""
                if (media != null) refreshYtQueueList(media, force = true)
                else setYtListItems(JSONArray(), "再生中の曲がありません")
            }
            "artist" -> {
                val artist = media?.optString("artist", "") ?: ""
                setYtListTitle(if (artist.isNotEmpty()) artist else "アーティスト")
                requestYtList(JSONObject().apply {
                    put("kind", "artist"); put("artist", artist)
                    put("artistBrowseId", media?.optString("artistBrowseId", "") ?: "")
                })
            }
            "album" -> {
                val album = media?.optString("album", "") ?: ""
                setYtListTitle(if (album.isNotEmpty()) album else "アルバム")
                requestYtList(JSONObject().apply {
                    put("kind", "album"); put("album", album)
                    put("artist", media?.optString("artist", "") ?: "")
                    put("albumBrowseId", media?.optString("albumBrowseId", "") ?: "")
                })
            }
            "search" -> {
                setYtListTitle("検索")
                if (ytListItems.length() == 0) {
                    setYtListStatus("曲名・アーティスト・アルバムで検索できます")
                }
                dialog.findViewById<EditText>(R.id.mediaSearchInput).requestFocus()
            }
            "playlists" -> {
                setYtListTitle("再生リスト")
                requestYtList(JSONObject().apply { put("kind", "playlists") })
            }
        }
    }

    private fun submitYtSearch() {
        val dialog = mediaDialog ?: return
        val q = dialog.findViewById<EditText>(R.id.mediaSearchInput).text.toString().trim()
        if (q.isEmpty()) return
        setYtListTitle("「$q」")
        requestYtList(JSONObject().apply { put("kind", "search"); put("query", q) })
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE)
            as? android.view.inputmethod.InputMethodManager
        imm?.hideSoftInputFromWindow(
            dialog.findViewById<View>(R.id.mediaSearchInput).windowToken, 0)
    }

    private fun setYtListTitle(title: String) {
        mediaDialog?.findViewById<TextView>(R.id.mediaListTitle)?.text = title
    }

    private fun setYtListStatus(text: String?) {
        val v = mediaDialog?.findViewById<TextView>(R.id.mediaListStatus) ?: return
        if (text.isNullOrEmpty()) { v.visibility = View.GONE; return }
        v.text = text
        v.visibility = View.VISIBLE
    }

    private fun setYtListItems(items: JSONArray, emptyText: String? = null) {
        mediaDialog?.findViewById<RecyclerView>(R.id.mediaListRecycler)?.let {
            setYtQueueCenterPadding(it, enabled = false)
        }
        ytListItems = items
        ytListAdapter?.notifyDataSetChanged()
        mediaDialog?.findViewById<TextView>(R.id.mediaListCount)?.text =
            if (items.length() > 0) "${items.length()}曲" else ""
        setYtListStatus(if (items.length() == 0) emptyText else null)
        mediaDialog?.findViewById<RecyclerView>(R.id.mediaListRecycler)
            ?.scrollToPosition(0)
    }

    private fun requestYtList(value: JSONObject) {
        mediaDialog?.findViewById<RecyclerView>(R.id.mediaListRecycler)?.let {
            setYtQueueCenterPadding(it, enabled = false)
        }
        val seq = ++ytListRequestSeq
        value.put("requestId", seq)
        ytListLastRequest = JSONObject(value.toString())
        setYtListStatus("読み込み中…")
        ytListItems = JSONArray()
        ytListAdapter?.notifyDataSetChanged()
        mediaDialog?.findViewById<TextView>(R.id.mediaListCount)?.text = ""
        sendMediaActionJson("listRequest", value)
        // 永遠に読み込み中にしない。12秒で失敗表示＋タップ再試行。
        handler.postDelayed({
            if (seq == ytListRequestSeq && ytListShowing && ytListItems.length() == 0) {
                setYtListStatus("取得できませんでした。タップで再試行\n" +
                    "（PC・拡張の更新と、YouTube Musicタブの再読み込みを確認）")
            }
        }, 12000)
    }

    private fun onYtListResult(data: JSONObject) {
        if (mediaDialog?.isShowing != true) return
        val kind = data.optString("kind", "")
        // 古いリクエストの結果で上書きしない（requestIdがあれば照合）
        val rid = data.optInt("requestId", -1)
        if (rid >= 0 && rid != ytListRequestSeq) return
        val title = data.optString("title", "")
        if (title.isNotEmpty()) setYtListTitle(title)
        val items = data.optJSONArray("items") ?: JSONArray()
        val error = data.optString("error", "")
        setYtListItems(items, when {
            error.isNotEmpty() -> error
            kind == "playlists" -> "再生リストが見つかりませんでした"
            else -> "見つかりませんでした"
        })
    }

    /** キューは状態に含まれるのでリクエストなしで即表示。変化した時だけ再描画。 */
    private fun refreshYtQueueList(media: JSONObject, force: Boolean = false) {
        val queue = media.optJSONArray("queue") ?: JSONArray()
        val sig = buildString {
            append(queue.length()).append(':')
            append(media.optInt("queueIndex", -1)).append(':')
            for (i in 0 until queue.length()) {
                val q = queue.optJSONObject(i) ?: continue
                append(q.optString("videoId", "")).append(q.optString("title", ""))
                append(if (q.optBoolean("current", false)) "*" else "").append('|')
            }
        }
        if (!force && sig == ytListQueueSig) return
        ytListQueueSig = sig
        val keepScroll = !force
        ytListItems = queue
        ytListAdapter?.notifyDataSetChanged()
        mediaDialog?.findViewById<TextView>(R.id.mediaListCount)?.text =
            if (queue.length() > 0) "${queue.length()}曲" else ""
        setYtListStatus(if (queue.length() == 0) "キューが空です" else null)
        val idx = media.optInt("queueIndex", -1)
        if (!keepScroll) {
            centerYtQueueItem(idx, smooth = false)
        } else if (idx >= 0 && idx != ytQueueCenteredIndex) {
            // 曲が進んだら現在曲を中央へ（ユーザーのスクロール中は邪魔しないよう
            // 現在曲が変わった時だけ）
            centerYtQueueItem(idx, smooth = true)
        }
    }

    /**
     * キュー表示中だけ上下に半画面分の余白を作る。
     * これがないと先頭・末尾付近の曲はスクロール限界で中央まで来られない。
     * アーティスト/アルバム/検索/再生リストでは通常の余白に戻す。
     */
    private fun setYtQueueCenterPadding(recycler: RecyclerView, enabled: Boolean) {
        val d = resources.displayMetrics.density
        if (!enabled) {
            if (recycler.paddingTop != 0 || recycler.paddingBottom != (6 * d).toInt()) {
                recycler.setPadding(0, 0, 0, (6 * d).toInt())
            }
            return
        }
        val itemH = recycler.getChildAt(0)?.height?.takeIf { it > 0 }
            ?: (66 * d).toInt()
        val pad = maxOf(0, recycler.height / 2 - itemH / 2)
        if (recycler.paddingTop != pad || recycler.paddingBottom != pad) {
            recycler.setPadding(0, pad, 0, pad)
        }
    }

    /** キューの指定曲がリスト中央に来るようスクロールする */
    private fun centerYtQueueItem(index: Int, smooth: Boolean) {
        if (index < 0 || index >= ytListItems.length()) return
        ytQueueCenteredIndex = index
        val recycler = mediaDialog?.findViewById<RecyclerView>(R.id.mediaListRecycler)
            ?: return
        recycler.post {
            if (recycler.height == 0) {
                // パネル切替直後で未レイアウトなら、測れるようになってからやり直す
                recycler.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
                    override fun onLayoutChange(
                        v: View, left: Int, top: Int, right: Int, bottom: Int,
                        oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int,
                    ) {
                        if (v.height > 0) {
                            v.removeOnLayoutChangeListener(this)
                            centerYtQueueItem(index, smooth)
                        }
                    }
                })
                return@post
            }
            val lm = recycler.layoutManager as? LinearLayoutManager ?: return@post
            setYtQueueCenterPadding(recycler, enabled = true)
            val itemH = lm.findViewByPosition(index)?.height?.takeIf { it > 0 }
                ?: recycler.getChildAt(0)?.height?.takeIf { it > 0 }
                ?: (66 * resources.displayMetrics.density).toInt()
            val offset = maxOf(0, recycler.height / 2 - itemH / 2)
            if (smooth) {
                val scroller = object : androidx.recyclerview.widget.LinearSmoothScroller(this) {
                    override fun calculateDtToFit(
                        viewStart: Int, viewEnd: Int, boxStart: Int, boxEnd: Int,
                        snapPreference: Int,
                    ): Int = (boxStart + (boxEnd - boxStart) / 2) - (viewStart + (viewEnd - viewStart) / 2)
                }
                scroller.targetPosition = index
                lm.startSmoothScroll(scroller)
            } else {
                lm.scrollToPositionWithOffset(index, offset)
            }
        }
    }

    private fun onYtListItemClick(item: JSONObject, position: Int) {
        val kind = item.optString("itemKind", "song")
        when {
            ytListMode == "queue" -> {
                sendMediaAction("queueSelect", item.optInt("index", position))
                centerYtQueueItem(position, smooth = true)
            }
            kind == "album" || kind == "artist" -> {
                ytListMode = "browse"
                mediaDialog?.let { updateYtChips(it) }
                setYtListTitle(item.optString("title", ""))
                requestYtList(JSONObject().apply {
                    put("kind", "browse")
                    put("browseId", item.optString("browseId", ""))
                    put("itemKind", kind)
                })
            }
            kind == "playlist" -> {
                ytListMode = "playlist"
                mediaDialog?.let { updateYtChips(it) }
                setYtListTitle(item.optString("title", "再生リスト"))
                requestYtList(JSONObject().apply {
                    put("kind", "playlist")
                    put("browseId", item.optString("browseId", ""))
                    put("playlistId", item.optString("playlistId", ""))
                })
            }
            else -> {
                // 曲: アルバム/再生リスト内ならその順で続くよう playlistId+index 付き
                sendMediaActionJson("playItem", JSONObject().apply {
                    put("videoId", item.optString("videoId", ""))
                    put("playlistId", item.optString("playlistId", ""))
                    put("index", item.optInt("index", position))
                    put("params", item.optString("params", ""))
                    put("browseId", item.optString("browseId", ""))
                    put("itemKind", kind)
                })
                // 再生したらキュー表示へ（次に何が来るか見える）
                handler.postDelayed({
                    if (ytListShowing) selectYtListMode("queue")
                }, 1200)
            }
        }
        val ms = PaaUi.hapticMs(this, 15)
        if (ms > 0) try { vibrator.vibrate(ms) } catch (_: Exception) {}
    }

    private fun updateYtMiniBar(dialog: Dialog, media: JSONObject) {
        dialog.findViewById<TextView>(R.id.mediaMiniTitle)?.text =
            media.optString("title", "")
        dialog.findViewById<TextView>(R.id.mediaMiniArtist)?.text =
            media.optString("artist", "")
        dialog.findViewById<ImageButton>(R.id.btnMiniPlayPause)?.setImageResource(
            if (media.optBoolean("playing", false)) R.drawable.ic_pause else R.drawable.ic_play)
        val art = dialog.findViewById<ImageView>(R.id.mediaMiniArtwork) ?: return
        val artwork = media.optString("artwork", "")
        val url = media.optString("artworkUrl", "")
        val src = artwork.ifEmpty { url }
        if (src.isNotEmpty() && art.tag != src) {
            art.tag = src
            PaaImageCache.getAsync(src, 160) { bmp ->
                if (bmp != null && art.tag == src) art.setImageBitmap(bmp)
            }
        }
    }

    /** オブジェクトvalue付きmediaAction（listRequest / playItem用） */
    private fun sendMediaActionJson(action: String, value: JSONObject) {
        if (!PaaConnection.isConnected()) return
        val json = JSONObject().apply {
            put("type", "mediaAction"); put("action", action); put("value", value)
        }.toString()
        PaaConnection.send(json, PaaConnection.PRIORITY_URGENT, null)
    }

    private inner class YtListAdapter : RecyclerView.Adapter<YtListAdapter.Holder>() {
        inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val root: View = view.findViewById(R.id.listItemRoot)
            val artwork: ImageView = view.findViewById(R.id.listItemArtwork)
            val artworkEmpty: ImageView = view.findViewById(R.id.listItemArtworkEmpty)
            val title: TextView = view.findViewById(R.id.listItemTitle)
            val sub: TextView = view.findViewById(R.id.listItemSub)
            val badge: TextView = view.findViewById(R.id.listItemBadge)
            val playing: TextView = view.findViewById(R.id.listItemPlaying)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.media_list_item, parent, false)
            return Holder(view)
        }

        override fun getItemCount(): Int = ytListItems.length()

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = ytListItems.optJSONObject(position) ?: return
            val d = resources.displayMetrics.density
            val current = item.optBoolean("current", false) ||
                (ytListMode == "queue" &&
                    position == (latestMedia?.optInt("queueIndex", -1) ?: -1))
            holder.title.text = item.optString("title", "")
            holder.title.setTextColor(
                if (current) Color.WHITE else Color.argb(235, 255, 255, 255))
            val subParts = listOf(
                item.optString("artist", ""),
                item.optString("album", ""),
                item.optString("duration", ""),
            ).filter { it.isNotEmpty() }.distinct()
            holder.sub.text = subParts.joinToString("  •  ")
            val kind = item.optString("itemKind", "song")
            holder.badge.text = when (kind) {
                "album" -> "アルバム"
                "artist" -> "アーティスト"
                "playlist" -> "再生リスト"
                else -> ""
            }
            holder.badge.visibility = if (holder.badge.text.isEmpty()) View.GONE else View.VISIBLE
            holder.playing.visibility = if (current) View.VISIBLE else View.GONE
            // 行背景: 再生中は白の薄い面、それ以外はrippleのみ。角丸。
            val bg = GradientDrawable()
            bg.shape = GradientDrawable.RECTANGLE
            bg.cornerRadius = 16f * d
            bg.setColor(if (current) Color.argb(56, 255, 255, 255) else Color.TRANSPARENT)
            holder.root.background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(Color.argb(70, 255, 255, 255)),
                bg, null)
            // アートワーク（角丸クリップ＋URL取得）
            val r = 10f * d
            holder.artwork.outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: View, o: android.graphics.Outline) {
                    o.setRoundRect(0, 0, v.width, v.height, r)
                }
            }
            holder.artwork.clipToOutline = true
            val url = item.optString("artworkUrl", "")
            holder.artwork.tag = url
            holder.artwork.setImageBitmap(null)
            holder.artworkEmpty.visibility = View.VISIBLE
            holder.artworkEmpty.setImageResource(when (kind) {
                "album" -> R.drawable.ic_album
                "artist" -> R.drawable.ic_person
                "playlist" -> R.drawable.ic_playlist
                else -> R.drawable.ic_music
            })
            if (url.isNotEmpty()) {
                PaaImageCache.getAsync(url, 160) { bmp ->
                    if (bmp != null && holder.artwork.tag == url) {
                        holder.artwork.setImageBitmap(bmp)
                        holder.artworkEmpty.visibility = View.GONE
                    }
                }
            }
            holder.root.setOnClickListener { onYtListItemClick(item, position) }
        }
    }

    private fun updateMediaPopup() {
        val dialog = mediaDialog ?: return
        val titleView = dialog.findViewById<TextView>(R.id.mediaTitle)
        val artistView = dialog.findViewById<TextView>(R.id.mediaArtist)
        val posView = dialog.findViewById<TextView>(R.id.mediaPos)
        val durView = dialog.findViewById<TextView>(R.id.mediaDur)
        val seek = dialog.findViewById<SeekBar>(R.id.mediaSeek)
        val playBtn = dialog.findViewById<ImageButton>(R.id.btnMediaPlayPause)
        val artworkView = dialog.findViewById<ImageView>(R.id.mediaArtwork)
        val artworkDim = dialog.findViewById<View>(R.id.mediaArtworkDim)
        val lyricPrev = dialog.findViewById<TextView>(R.id.mediaLyricPrev)
        val lyricCurrent = dialog.findViewById<TextView>(R.id.mediaLyricCurrent)
        val lyricNext = dialog.findViewById<TextView>(R.id.mediaLyricNext)

        val media = latestMedia
        // 音量スライダーは実音量に追従させる（media.volume ではなく
        // 別送される info volume {level, muted} の直近値を使う。
        // メディア停止中でも初期値が合うよう、早期returnより前に反映する）
        if (!mediaVolumeDragging) {
            val vol = if (latestVolumeLevel in 0..100) latestVolumeLevel
                else media?.optInt("volume", -1) ?: -1
            if (vol in 0..100) {
                dialog.findViewById<SeekBar>(R.id.mediaVolume).progress = vol
                dialog.findViewById<TextView>(R.id.mediaVolumeLabel).text =
                    if (latestVolumeMuted) "音量 $vol%（ミュート）" else "音量 $vol%"
            }
        }
        if (media == null || !media.optBoolean("available", false)) {
            // 曲遷移の一瞬の停止を出さない: 直近の表示を少し保持する
            if (titleView.text.isNotEmpty() && titleView.text.toString() != "再生中のメディアなし" &&
                SystemClock.elapsedRealtime() - lastMediaAvailableAt < 4000) {
                return
            }
            titleView.text = "再生中のメディアなし"
            artistView.text = ""
            posView.text = "0:00"
            durView.text = "0:00"
            if (!mediaSeekDragging) { seek.max = 100; seek.progress = 0 }
            seek.isEnabled = false
            playBtn.setImageResource(R.drawable.ic_play)
            clearPopupArtwork(dialog)
            lyricPrev.visibility = View.INVISIBLE
            lyricCurrent.visibility = View.INVISIBLE
            lyricNext.visibility = View.INVISIBLE
            return
        }
        // アルバムアート背景
        val artwork = media.optString("artwork", "")
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (artwork.isNotEmpty() && PaaState.layoutBool("artworkEnabled", true)) {
            val bmp = PaaImageCache.getArtwork(artwork)
            if (bmp == null) {
                PaaImageCache.getAsync(artwork, 512) { decoded ->
                    if (decoded != null && mediaDialog?.isShowing == true) updateMediaPopup()
                }
            }
            // デコード中は前のアートを保持し、読み込めたらフェードで差し替える
            if (bmp != null) {
                dialog.findViewById<ImageView>(R.id.mediaArtworkEmpty).visibility = View.GONE
                val artKey = media.optString("trackKey", artwork.length.toString())
                if (artworkView.tag != artKey) {
                    artworkView.tag = artKey
                    artworkView.setImageBitmap(bmp)
                    val card = dialog.findViewById<ImageView>(R.id.mediaArtworkCard)
                    card.setImageBitmap(bmp)
                    val r = 18f * resources.displayMetrics.density
                    card.outlineProvider = object : android.view.ViewOutlineProvider() {
                        override fun getOutline(v: android.view.View, o: android.graphics.Outline) {
                            o.setRoundRect(0, 0, v.width, v.height, r)
                        }
                    }
                    card.clipToOutline = true
                    card.alpha = 0f; card.scaleX = 0.96f; card.scaleY = 0.96f
                    card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(420)
                        .setInterpolator(android.view.animation.DecelerateInterpolator(1.8f)).start()
                    // アートの色を背景の色合いにする
                    val tint = dominantColor(bmp)
                    artworkDim.setBackgroundColor(tint)
                    val grad = android.graphics.drawable.GradientDrawable(
                        android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                        intArrayOf(tint, android.graphics.Color.BLACK))
                    dialog.findViewById<View>(R.id.mediaPopupContainer)?.background = grad
                    dialog.findViewById<ImageView>(R.id.mediaArtworkEmpty).visibility =
                        android.view.View.GONE
                }
                if (artworkView.visibility != View.VISIBLE) {
                    artworkView.alpha = 0f
                    artworkView.visibility = View.VISIBLE
                    artworkView.animate().alpha(1f).setDuration(600).start()
                }
                artworkDim.visibility = View.VISIBLE
                val dim = if (prefs.getBoolean("artwork_override", false))
                    prefs.getInt("artwork_dim", 55) else PaaState.layoutInt("artworkDim", 55)
                artworkDim.alpha = (dim.coerceIn(0, 90) / 100f).coerceAtLeast(0.68f)
                val blur = if (prefs.getBoolean("artwork_override", false))
                    prefs.getInt("artwork_blur", 8) else PaaState.layoutInt("artworkBlur", 8)
                if (Build.VERSION.SDK_INT >= 31) {
                    try {
                        val blurPx = maxOf(blur, 18).toFloat()
                        artworkView.setRenderEffect(RenderEffect.createBlurEffect(
                            blurPx, blurPx, Shader.TileMode.CLAMP))
                    } catch (_: Exception) {}
                }
            }
        } else {
            // アート無し / OFF: カード消去＋空表示ON＋tag=null
            clearPopupArtwork(dialog)
        }
        seek.isEnabled = true
        lastMediaAvailableAt = SystemClock.elapsedRealtime()
        val title = media.optString("title", "")
        val newTitle = if (title.isEmpty()) "(タイトルなし)" else title
        if (titleView.text.toString() != newTitle) {
            // 即座に差し替えてフェードインだけ（100ms更新でフェードが再起動しないように）
            titleView.text = newTitle
            artistView.text = media.optString("artist", "")
            titleView.alpha = 0f
            titleView.animate().alpha(1f).setDuration(350).start()
            artistView.alpha = 0f
            artistView.animate().alpha(1f).setDuration(350).start()
        }
        // YouTube Music連携時だけ右上にキューボタン
        val queueBtn = dialog.findViewById<ImageButton>(R.id.btnMediaQueue)
        queueBtn.visibility = if (media.optBoolean("isYouTubeMusic", false))
            View.VISIBLE else View.GONE
        updateYtMiniBar(dialog, media)
        if (ytListShowing && ytListMode == "queue") refreshYtQueueList(media)
        dialog.findViewById<ImageButton>(R.id.btnMediaShuffle).alpha =
            if (media.optBoolean("shuffle", false)) 1f else 0.45f
        dialog.findViewById<ImageButton>(R.id.btnMediaRepeat).alpha =
            if (media.optString("repeat", "None") != "None") 1f else 0.45f
        val playing = media.optBoolean("playing", false)
        playBtn.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        // Apple Music風: 再生中はアートが大きく、停止中は少し縮む
        val card2 = dialog.findViewById<ImageView>(R.id.mediaArtworkCard)
        val target = if (playing) 1f else 0.92f
        if (kotlin.math.abs(card2.scaleX - target) > 0.01f && card2.drawable != null) {
            card2.animate().scaleX(target).scaleY(target).setDuration(450)
                .setInterpolator(android.view.animation.DecelerateInterpolator(1.6f)).start()
        }

        val durSec = media.optDouble("durationSec", -1.0)
        val posSec = PaaMedia.positionSec(media, latestMediaAt)
        // 歌詞（現在行ハイライト＋前後行）
        val lyricsOn = prefs.getBoolean("lyrics_enabled_local", true) &&
            PaaState.layoutBool("lyricsEnabled", true) && PaaMedia.hasLyrics(media)
        if (lyricsOn && posSec >= 0) {
            val idx = PaaMedia.lyricIndex(media, PaaMedia.lyricPositionSec(media, latestMediaAt))
            val cur = PaaMedia.lyricLine(media, idx)
            val prevLine = PaaMedia.lyricLine(media, idx - 1)
            val nextLine = PaaMedia.lyricLine(media, idx + 1)
            val trackKey = media.optString("trackKey", "")
            val size = prefs.getInt("lyrics_size", 15).coerceIn(10, 26)
            // ポップアップではローカル設定が小さくても最低17spを保証する
            // （毎ティック代入すると再レイアウトが走るので、変わった時だけ）
            val wantSize = maxOf(17f, size.toFloat())
            if (kotlin.math.abs(lyricCurrent.textSize /
                    resources.displayMetrics.scaledDensity - wantSize) > 0.1f) {
                lyricCurrent.textSize = wantSize
            }
            if (idx != playerLyricIndex || trackKey != playerLyricTrackKey) {
                // 1行だけ進んだ時は、各行を「1つ下の行の位置」から本来の位置へ
                // 滑らせる。新しい前行は旧現在行の場所から、新しい現在行は
                // 旧次行の場所から上がってくるので、歌詞が上に流れて見える。
                // 曲替わり・シーク等の大きな跳びでは滑らせない。
                val flow = trackKey == playerLyricTrackKey && idx == playerLyricIndex + 1
                playerLyricIndex = idx
                playerLyricTrackKey = trackKey
                lyricPrev.text = prevLine
                lyricCurrent.text = cur
                lyricNext.text = nextLine
                if (flow) {
                    val d = resources.displayMetrics.density
                    (lyricCurrent.parent as? android.view.ViewGroup)?.clipChildren = false
                    // 位置の差はレイアウト済みの top 同士で取る（高さ・余白込みで正確）
                    val prevShift = (lyricCurrent.top - lyricPrev.top).toFloat()
                        .takeIf { it > 0f } ?: 24f * d
                    val curShift = (lyricNext.top - lyricCurrent.top).toFloat()
                        .takeIf { it > 0f } ?: 49f * d
                    val interp = android.view.animation.DecelerateInterpolator(1.6f)
                    playerLyricAnimUntil = SystemClock.elapsedRealtime() + 500
                    lyricPrev.animate().cancel()
                    lyricPrev.translationY = prevShift
                    lyricPrev.alpha = 1f
                    lyricPrev.scaleX = 1f; lyricPrev.scaleY = 1f
                    lyricPrev.animate().translationY(0f).alpha(0.45f)
                        .scaleX(0.96f).scaleY(0.96f)
                        .setDuration(500).setInterpolator(interp).start()
                    lyricCurrent.animate().cancel()
                    lyricCurrent.translationY = curShift
                    lyricCurrent.alpha = 0.45f
                    lyricCurrent.scaleX = 0.96f; lyricCurrent.scaleY = 0.96f
                    lyricCurrent.animate().translationY(0f).alpha(1f)
                        .scaleX(1f).scaleY(1f)
                        .setDuration(500).setInterpolator(interp).start()
                    lyricNext.animate().cancel()
                    lyricNext.translationY = prevShift
                    lyricNext.alpha = 0f
                    lyricNext.scaleX = 0.96f; lyricNext.scaleY = 0.96f
                    lyricNext.animate().translationY(0f).alpha(0.45f)
                        .setDuration(500).setInterpolator(interp).start()
                } else {
                    listOf(lyricPrev, lyricCurrent, lyricNext).forEach { v ->
                        v.animate().cancel()
                        v.translationY = 0f
                    }
                    lyricPrev.alpha = 0.45f; lyricNext.alpha = 0.45f
                    lyricCurrent.alpha = 1f
                    lyricPrev.scaleX = 0.96f; lyricPrev.scaleY = 0.96f
                    lyricNext.scaleX = 0.96f; lyricNext.scaleY = 0.96f
                    lyricCurrent.scaleX = 1f; lyricCurrent.scaleY = 1f
                }
            } else {
                if (lyricPrev.text.toString() != prevLine) lyricPrev.text = prevLine
                if (lyricNext.text.toString() != nextLine) lyricNext.text = nextLine
                // アニメーション中は alpha / scale を上書きしない（100msティック対策）
                if (SystemClock.elapsedRealtime() >= playerLyricAnimUntil) {
                    lyricPrev.alpha = 0.45f; lyricNext.alpha = 0.45f
                    lyricPrev.scaleX = 0.96f; lyricPrev.scaleY = 0.96f
                    lyricNext.scaleX = 0.96f; lyricNext.scaleY = 0.96f
                }
            }
            lyricPrev.visibility = if (lyricPrev.text.isNotEmpty()) View.VISIBLE else View.INVISIBLE
            lyricCurrent.visibility = if (cur.isNotEmpty()) View.VISIBLE else View.INVISIBLE
            lyricNext.visibility = if (lyricNext.text.isNotEmpty()) View.VISIBLE else View.INVISIBLE
        } else {
            // 歌詞が来た直後に古い行番号から滑らないようリセットする
            playerLyricIndex = Int.MIN_VALUE
            listOf(lyricPrev, lyricCurrent, lyricNext).forEach { v ->
                v.animate().cancel()
                v.translationY = 0f
                v.alpha = 1f
                v.scaleX = 1f; v.scaleY = 1f
            }
            lyricPrev.visibility = View.INVISIBLE
            lyricNext.visibility = View.INVISIBLE
            // なぜ出ないか分かるよう取得状態を表示する
            val st = media.optString("lyricsStatus", "")
            val msg = when {
                !prefs.getBoolean("lyrics_enabled_local", true) ||
                    !PaaState.layoutBool("lyricsEnabled", true) -> "歌詞: 設定でOFF"
                st == "loading" -> "歌詞を取得中…"
                st == "notfound" -> "歌詞が見つかりませんでした"
                st == "error" -> "歌詞取得に失敗（再試行します）"
                else -> ""
            }
            lyricCurrent.text = msg
            lyricCurrent.textSize = 12f
            lyricCurrent.visibility = if (msg.isNotEmpty()) View.VISIBLE else View.INVISIBLE
        }
        if (durSec > 0 && posSec >= 0) {
            var dispPos = posSec
            if (dispPos > durSec) dispPos = durSec
            if (dispPos < 0) dispPos = 0.0
            durView.text = fmtTime(durSec.toInt())
            if (!mediaSeekDragging) {
                seek.max = durSec.toInt().coerceAtLeast(1)
                seek.progress = dispPos.toInt()
                posView.text = fmtTime(dispPos.toInt())
            }
        } else {
            // 位置が取れないプレイヤー（Spotifyタイトル代替など）ではシーク不可
            durView.text = "--:--"
            posView.text = "--:--"
            if (!mediaSeekDragging) { seek.max = 100; seek.progress = 0 }
            seek.isEnabled = false
        }
    }

    private fun sendMediaAction(action: String, value: Int? = null) {
        if (!PaaConnection.isConnected()) return
        if (action == "volumeSet" && value != null) {
            latestVolumeLevel = value.coerceIn(0, 100)
        }
        // ★ 楽観的表示更新: PC からの info を待たずにポップアップ/タイルへ即反映
        latestMedia?.let { media ->
            // playing 反転前に現在補間位置を書き戻し、基準時刻を now にする（位置跳び防止）
            fun freezePosition() {
                val cur = PaaMedia.positionSec(media, latestMediaAt)
                if (cur >= 0) media.put("positionSec", cur)
                latestMediaAt = SystemClock.elapsedRealtime()
            }
            when (action) {
                "playpause" -> {
                    freezePosition()
                    media.put("playing", !media.optBoolean("playing", false))
                    media.put("positionAt", System.currentTimeMillis())
                }
                "next", "prev" -> {
                    freezePosition()
                    media.put("playing", true)
                    media.put("positionAt", System.currentTimeMillis())
                }
                "stop" -> {
                    freezePosition()
                    media.put("playing", false)
                    media.put("positionAt", System.currentTimeMillis())
                }
                "seekTo" -> if (value != null) {
                    media.put("positionSec", value.toDouble())
                    media.put("positionAt", System.currentTimeMillis())
                    latestMediaAt = SystemClock.elapsedRealtime()
                }
                "seekBy" -> if (value != null) {
                    val cur = PaaMedia.positionSec(media, latestMediaAt)
                    if (cur >= 0) {
                        val dur = media.optDouble("durationSec", -1.0)
                        var target = cur + value
                        if (target < 0) target = 0.0
                        if (dur > 0 && target > dur) target = dur
                        media.put("positionSec", target)
                        media.put("positionAt", System.currentTimeMillis())
                        latestMediaAt = SystemClock.elapsedRealtime()
                    }
                }
                "volumeSet" -> if (value != null) {
                    media.put("volume", value.coerceIn(0, 100))
                    latestVolumeLevel = value.coerceIn(0, 100)
                }
            }
            if (mediaDialog?.isShowing == true) updateMediaPopup()
            // 同一オブジェクト書き換えのため差分判定を通さず強制再描画
            pagerAdapter?.refreshInfoSource("media")
        }
        val json = if (value != null) {
            """{"type":"mediaAction","action":"$action","value":$value}"""
        } else {
            """{"type":"mediaAction","action":"$action"}"""
        }
        // ★ mediaAction は優先キュー。音量/シークの連続送信は古い値を置き換える。
        val coalesceKey = when (action) {
            "volumeSet" -> "volumeSet"
            "seekTo" -> "seekTo"
            else -> null
        }
        PaaConnection.send(json, PaaConnection.PRIORITY_URGENT, coalesceKey)
        val ms = PaaUi.hapticMs(this, 15)
        if (ms > 0) try { vibrator.vibrate(ms) } catch (_: Exception) {}
    }

    private fun vibrateEnabledPref(): Boolean {
        return try {
            getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("vibrate_enabled", true)
        } catch (_: Exception) { true }
    }

    private fun fmtTime(sec: Int): String {
        val s = if (sec < 0) 0 else sec
        return "%d:%02d".format(s / 60, s % 60)
    }

    private fun setupPageIndicator(count: Int) {
        pageChangeCallback?.let { cb ->
            try { viewPager.unregisterOnPageChangeCallback(cb) } catch (_: Exception) {}
        }
        pageChangeCallback = null
        pageIndicator.removeAllViews()
        val style = PaaState.appearance.indicator
        if (count <= 1 || style == "none") {
            pageIndicator.visibility = View.GONE
            // インジケーター無しでもページ名/自動復帰は追う
            if (count > 1) registerPageCallback(count, emptyArray(), null, style)
            return
        }
        pageIndicator.visibility = View.VISIBLE
        val density = resources.displayMetrics.density
        val accent = PaaUi.color(PaaState.appearance.accent, Color.rgb(124, 156, 255))
        var numberView: TextView? = null
        val dots = arrayOfNulls<View>(count)
        when (style) {
            "number" -> {
                numberView = TextView(this).apply {
                    text = "${viewPager.currentItem + 1} / $count"
                    setTextColor(accent)
                    textSize = 12f
                    setPadding((10 * density).toInt(), (2 * density).toInt(),
                        (10 * density).toInt(), (2 * density).toInt())
                    setBackgroundColor(0x55000000)
                }
                pageIndicator.addView(numberView)
            }
            "bar" -> {
                for (i in 0 until count) {
                    val bar = View(this)
                    val lp = LinearLayout.LayoutParams((28 * density).toInt(), (4 * density).toInt())
                    lp.marginEnd = (4 * density).toInt()
                    bar.layoutParams = lp
                    bar.setBackgroundColor(if (i == viewPager.currentItem) accent else 0x55FFFFFF)
                    pageIndicator.addView(bar)
                    dots[i] = bar
                }
            }
            else -> { // dots
                for (i in 0 until count) {
                    val dot = View(this)
                    val size = (8 * density).toInt()
                    val lp = LinearLayout.LayoutParams(size, size)
                    lp.marginEnd = (4 * density).toInt()
                    dot.layoutParams = lp
                    dot.setBackgroundResource(
                        if (i == viewPager.currentItem) R.drawable.dot_active else R.drawable.dot_inactive)
                    pageIndicator.addView(dot)
                    dots[i] = dot
                }
            }
        }
        registerPageCallback(count, dots, numberView, style)
    }

    private fun registerPageCallback(count: Int, dots: Array<View?>,
                                     numberView: TextView?, style: String) {
        val accent = PaaUi.color(PaaState.appearance.accent, Color.rgb(124, 156, 255))
        val cb = object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                when (style) {
                    "number" -> numberView?.text = "${position + 1} / $count"
                    "bar" -> for (i in 0 until count) {
                        dots.getOrNull(i)?.setBackgroundColor(
                            if (i == position) accent else 0x55FFFFFF)
                    }
                    "dots" -> for (i in 0 until count) {
                        dots.getOrNull(i)?.setBackgroundResource(
                            if (i == position) R.drawable.dot_active else R.drawable.dot_inactive)
                    }
                }
                updatePageName(position)
                pagerAdapter?.refreshPage(position)
                scheduleAutoHome()
                onUserActivity()
            }
        }
        pageChangeCallback = cb
        viewPager.registerOnPageChangeCallback(cb)
    }
}
