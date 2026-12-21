package com.paadesk.client

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

class SettingsActivity : AppCompatActivity() {

    companion object {
        const val PREFS = "paadesk_prefs"
        const val ACTION_SETTINGS_CHANGED = "com.paadesk.SETTINGS_CHANGED"
        private const val TAG = "PaaDeskSettings"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        val switchSleep = findViewById<Switch>(R.id.switchSleepPrevent)
        val switchFade = findViewById<Switch>(R.id.switchFadeEnabled)
        val seekFade = findViewById<SeekBar>(R.id.seekFadeTimeout)
        val textFadeValue = findViewById<TextView>(R.id.textFadeTimeoutValue)
        val switchBrightness = findViewById<Switch>(R.id.switchBlackoutBrightness)
        val switchVibrate = findViewById<Switch>(R.id.switchVibrate)
        val seekBrightness = findViewById<SeekBar>(R.id.seekBrightness)
        val textBrightnessValue = findViewById<TextView>(R.id.textBrightnessValue)
        val switchDisconnectSleep = findViewById<Switch>(R.id.switchDisconnectSleep)
        val seekDisconnectSleep = findViewById<SeekBar>(R.id.seekDisconnectSleep)
        val textDisconnectSleepValue = findViewById<TextView>(R.id.textDisconnectSleepValue)
        val switchWakeOnConnect = findViewById<Switch>(R.id.switchWakeOnConnect)
        val switchAckFlash = findViewById<Switch>(R.id.switchAckFlash)
        val spinnerAckColor = findViewById<Spinner>(R.id.spinnerAckColor)
        val switchStatusDot = findViewById<Switch>(R.id.switchStatusDot)
        val btnApply = findViewById<Button>(R.id.btnApply)

        switchSleep.isChecked = prefs.getBoolean("sleep_prevent", true)
        switchFade.isChecked = prefs.getBoolean("fade_enabled", true)
        switchBrightness.isChecked = prefs.getBoolean("blackout_brightness", true)

        val savedMs = prefs.getLong("fade_timeout_ms", 60_000L)
        val savedSec = (savedMs / 1000).toInt().coerceIn(30, 600)
        seekFade.progress = savedSec - 30
        updateFadeText(textFadeValue, savedSec)

        switchVibrate.isChecked = prefs.getBoolean("vibrate_enabled", true)

        // ★ v0.7: 切断後スリープ（5〜60秒）
        switchDisconnectSleep.isChecked = prefs.getBoolean("disconnect_sleep_enabled", false)
        val savedDiscSec = prefs.getInt("disconnect_sleep_sec", 15).coerceIn(5, 60)
        seekDisconnectSleep.progress = savedDiscSec - 5
        textDisconnectSleepValue.text = "$savedDiscSec 秒"
        seekDisconnectSleep.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                textDisconnectSleepValue.text = "${progress + 5} 秒"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        // ★ v0.7: 接続時自動点灯
        switchWakeOnConnect.isChecked = prefs.getBoolean("wake_on_connect", false)

        // ★ v0.7: タップ時フラッシュ（オンオフ＋成功色）
        switchAckFlash.isChecked = prefs.getBoolean("ack_flash_enabled", true)
        val ackColorNames = arrayOf("緑", "青", "水色", "紫", "ピンク", "オレンジ", "黄", "白", "グレー")
        val ackColorHexes = arrayOf("#1F9D55", "#2563EB", "#0891B2", "#7C3AED", "#DB2777", "#EA580C", "#CA8A04", "#E5E7EB", "#4B5563")
        val ackAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, ackColorNames)
        ackAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinnerAckColor.adapter = ackAdapter
        val savedAckHex = prefs.getString("ack_color", "#1F9D55") ?: "#1F9D55"
        val savedAckIdx = ackColorHexes.indexOfFirst { it.equals(savedAckHex, ignoreCase = true) }
        spinnerAckColor.setSelection(if (savedAckIdx >= 0) savedAckIdx else 0)

        // ★ v0.7: 接続状態ドット
        switchStatusDot.isChecked = prefs.getBoolean("show_status_dot", true)

        // ★ v0.7.1: 端末スリープ（デバイス管理）の許可状態と有効化ボタン
        val textAdminStatus = findViewById<TextView>(R.id.textAdminStatus)
        val btnEnableAdmin = findViewById<Button>(R.id.btnEnableAdmin)
        updateAdminStatus(textAdminStatus)
        btnEnableAdmin.setOnClickListener {
            val component = ComponentName(this, PaaDeviceAdminReceiver::class.java)
            val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, component)
                .putExtra(
                    DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                    "PCとの接続が切れた時に、端末をスリープ（画面オフ）するために使います"
                )
            startActivity(intent)
        }

        val savedBrightness = prefs.getInt("normal_brightness_percent", 70).coerceIn(10, 100)
        seekBrightness.progress = savedBrightness - 10
        textBrightnessValue.text = "$savedBrightness %"
        seekBrightness.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                textBrightnessValue.text = "${progress + 10} %"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        seekFade.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                updateFadeText(textFadeValue, progress + 30)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        // ===== v0.8 追加設定 =====
        val seekHaptic = findViewById<SeekBar>(R.id.seekHapticStrength)
        val textHaptic = findViewById<TextView>(R.id.textHapticStrengthValue)
        seekHaptic.progress = prefs.getInt("haptic_strength", 50).coerceIn(0, 100)
        textHaptic.text = "${seekHaptic.progress} %"
        val seekPressAnim = findViewById<SeekBar>(R.id.seekPressAnim)
        val textPressAnim = findViewById<TextView>(R.id.textPressAnimValue)
        seekPressAnim.progress = prefs.getInt("press_anim_strength", 50).coerceIn(0, 100)
        textPressAnim.text = "${seekPressAnim.progress} %"
        val seekSwipe = findViewById<SeekBar>(R.id.seekSwipeSensitivity)
        val textSwipe = findViewById<TextView>(R.id.textSwipeSensitivityValue)
        seekSwipe.progress = prefs.getInt("swipe_sensitivity", 50).coerceIn(0, 100)
        textSwipe.text = "${seekSwipe.progress} %"
        val spinnerOrientation = findViewById<Spinner>(R.id.spinnerOrientation)
        val orientNames = arrayOf("自動", "縦固定", "横固定", "逆横固定")
        val orientAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, orientNames)
        orientAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinnerOrientation.adapter = orientAdapter
        spinnerOrientation.setSelection(prefs.getInt("orientation_lock", 0).coerceIn(0, 3))
        val switchAutoDim = findViewById<Switch>(R.id.switchAutoDim)
        switchAutoDim.isChecked = prefs.getBoolean("auto_dim_enabled", false)
        val seekAutoDim = findViewById<SeekBar>(R.id.seekAutoDimSec)
        val textAutoDim = findViewById<TextView>(R.id.textAutoDimSecValue)
        seekAutoDim.progress = (prefs.getInt("auto_dim_sec", 30).coerceIn(10, 580) - 10)
        textAutoDim.text = "${seekAutoDim.progress + 10} 秒"
        val switchClock = findViewById<Switch>(R.id.switchClockOverlay)
        switchClock.isChecked = prefs.getBoolean("clock_overlay", false)
        val switchBurnIn = findViewById<Switch>(R.id.switchBurnIn)
        switchBurnIn.isChecked = prefs.getBoolean("burn_in_shift", false)
        val switchArtOverride = findViewById<Switch>(R.id.switchArtworkOverride)
        switchArtOverride.isChecked = prefs.getBoolean("artwork_override", false)
        val seekArtBlur = findViewById<SeekBar>(R.id.seekArtworkBlur)
        val textArtBlur = findViewById<TextView>(R.id.textArtworkBlurValue)
        seekArtBlur.progress = prefs.getInt("artwork_blur", 8).coerceIn(0, 24)
        textArtBlur.text = "${seekArtBlur.progress}"
        val seekArtDim = findViewById<SeekBar>(R.id.seekArtworkDim)
        val textArtDim = findViewById<TextView>(R.id.textArtworkDimValue)
        seekArtDim.progress = prefs.getInt("artwork_dim", 45).coerceIn(0, 80)
        textArtDim.text = "${seekArtDim.progress} %"
        val switchLyrics = findViewById<Switch>(R.id.switchLyrics)
        switchLyrics.isChecked = prefs.getBoolean("lyrics_enabled_local", true)
        val seekLyricsSize = findViewById<SeekBar>(R.id.seekLyricsSize)
        val textLyricsSize = findViewById<TextView>(R.id.textLyricsSizeValue)
        seekLyricsSize.progress = (prefs.getInt("lyrics_size", 15).coerceIn(10, 26) - 10)
        textLyricsSize.text = "${seekLyricsSize.progress + 10} sp"
        val seekRetry = findViewById<SeekBar>(R.id.seekRetryInterval)
        val textRetry = findViewById<TextView>(R.id.textRetryIntervalValue)
        seekRetry.progress = (prefs.getInt("retry_interval_sec", 1).coerceIn(1, 15) - 1)
        textRetry.text = "${seekRetry.progress + 1} 秒から（倍々に最大15秒）"
        val switchLatency = findViewById<Switch>(R.id.switchLatency)
        switchLatency.isChecked = prefs.getBoolean("show_latency", false)
        val seekAutoHome = findViewById<SeekBar>(R.id.seekAutoHome)
        val textAutoHome = findViewById<TextView>(R.id.textAutoHomeValue)
        val autoHomeOptions = intArrayOf(0, 30, 60, 300, 600)
        val savedAutoHome = prefs.getInt("auto_home_sec_local", -1)
        seekAutoHome.progress = autoHomeOptions.indexOf(savedAutoHome).let { if (it >= 0) it else 0 }
        fun autoHomeText(idx: Int): String = when (autoHomeOptions[idx.coerceIn(0, 4)]) {
            0 -> "PC側設定に従う / 無効"
            else -> "${autoHomeOptions[idx.coerceIn(0, 4)]} 秒"
        }
        textAutoHome.text = autoHomeText(seekAutoHome.progress)
        val switchConfirm = findViewById<Switch>(R.id.switchConfirmDangerous)
        switchConfirm.isChecked = prefs.getBoolean("confirm_dangerous_local", true)

        fun saveAll(notify: Boolean) {
            val sec = seekFade.progress + 30
            val ackIdx = spinnerAckColor.selectedItemPosition.coerceIn(0, ackColorHexes.size - 1)
            val ok = prefs.edit()
                .putBoolean("sleep_prevent", switchSleep.isChecked)
                .putBoolean("fade_enabled", switchFade.isChecked)
                .putBoolean("blackout_brightness", switchBrightness.isChecked)
                .putBoolean("vibrate_enabled", switchVibrate.isChecked)
                .putInt("normal_brightness_percent", seekBrightness.progress + 10)
                .putLong("fade_timeout_ms", sec * 1000L)
                .putBoolean("disconnect_sleep_enabled", switchDisconnectSleep.isChecked)
                .putInt("disconnect_sleep_sec", seekDisconnectSleep.progress + 5)
                .putBoolean("wake_on_connect", switchWakeOnConnect.isChecked)
                .putBoolean("ack_flash_enabled", switchAckFlash.isChecked)
                .putString("ack_color", ackColorHexes[ackIdx])
                .putBoolean("show_status_dot", switchStatusDot.isChecked)
                .putInt("haptic_strength", seekHaptic.progress)
                .putInt("press_anim_strength", seekPressAnim.progress)
                .putInt("swipe_sensitivity", seekSwipe.progress)
                .putInt("orientation_lock", spinnerOrientation.selectedItemPosition.coerceIn(0, 3))
                .putBoolean("auto_dim_enabled", switchAutoDim.isChecked)
                .putInt("auto_dim_sec", seekAutoDim.progress + 10)
                .putBoolean("clock_overlay", switchClock.isChecked)
                .putBoolean("burn_in_shift", switchBurnIn.isChecked)
                .putBoolean("artwork_override", switchArtOverride.isChecked)
                .putInt("artwork_blur", seekArtBlur.progress)
                .putInt("artwork_dim", seekArtDim.progress)
                .putBoolean("lyrics_enabled_local", switchLyrics.isChecked)
                .putInt("lyrics_size", seekLyricsSize.progress + 10)
                .putInt("retry_interval_sec", seekRetry.progress + 1)
                .putBoolean("show_latency", switchLatency.isChecked)
                .putInt("auto_home_sec_local", autoHomeOptions[seekAutoHome.progress.coerceIn(0, 4)])
                .putBoolean("confirm_dangerous_local", switchConfirm.isChecked)
                .commit()
            Log.i(TAG, "設定保存: $ok")
            if (notify) sendBroadcast(Intent(ACTION_SETTINGS_CHANGED).setPackage(packageName))
        }

        // ★ 即反映: 変更のたびに保存＋メインへ通知（適用ボタンは閉じるだけでもよい）
        val instantSwitches = listOf(switchSleep, switchFade, switchBrightness, switchVibrate,
            switchDisconnectSleep, switchWakeOnConnect, switchAckFlash, switchStatusDot,
            switchAutoDim, switchClock, switchBurnIn, switchArtOverride, switchLyrics,
            switchLatency, switchConfirm)
        for (sw in instantSwitches) {
            sw.setOnCheckedChangeListener { _, _ -> saveAll(true) }
        }
        fun bindSeek(seek: SeekBar, onText: (Int) -> Unit) {
            seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    onText(progress)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) { saveAll(true) }
            })
        }
        bindSeek(seekHaptic) { textHaptic.text = "$it %" }
        bindSeek(seekPressAnim) { textPressAnim.text = "$it %" }
        bindSeek(seekSwipe) { textSwipe.text = "$it %" }
        bindSeek(seekAutoDim) { textAutoDim.text = "${it + 10} 秒" }
        bindSeek(seekArtBlur) { textArtBlur.text = "$it" }
        bindSeek(seekArtDim) { textArtDim.text = "$it %" }
        bindSeek(seekLyricsSize) { textLyricsSize.text = "${it + 10} sp" }
        bindSeek(seekRetry) { textRetry.text = "${it + 1} 秒から（倍々に最大15秒）" }
        bindSeek(seekAutoHome) { textAutoHome.text = autoHomeText(it) }
        // 既存シークバーも離した時に即保存
        seekFade.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                updateFadeText(textFadeValue, progress + 30)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) { saveAll(true) }
        })
        seekBrightness.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                textBrightnessValue.text = "${progress + 10} %"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) { saveAll(true) }
        })
        seekDisconnectSleep.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                textDisconnectSleepValue.text = "${progress + 5} 秒"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) { saveAll(true) }
        })

        val spinnerListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                saveAll(true)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        spinnerOrientation.onItemSelectedListener = spinnerListener
        spinnerAckColor.onItemSelectedListener = spinnerListener

        btnApply.setOnClickListener {
            saveAll(true)
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        // デバイス管理の許可画面から戻ってきたら状態表示を更新する
        try {
            updateAdminStatus(findViewById(R.id.textAdminStatus))
        } catch (_: Exception) {}
    }

    private fun updateAdminStatus(tv: TextView) {
        val active = try {
            val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            dpm.isAdminActive(ComponentName(this, PaaDeviceAdminReceiver::class.java))
        } catch (_: Exception) { false }
        tv.text = if (active) "状態：有効（本物のスリープが使えます）" else "状態：未設定（真っ黒表示で代用中）"
    }

    private fun updateFadeText(tv: TextView, sec: Int) {
        tv.text = "$sec 秒"
    }
}