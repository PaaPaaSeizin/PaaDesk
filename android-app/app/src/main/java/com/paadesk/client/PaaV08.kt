package com.paadesk.client

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.SystemClock
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

/** v0.8 共通状態。PC から受けた appearance/settings/toggle とメディア付随情報を保持する。 */
object PaaState {
    @Volatile var appearance: Appearance = Appearance()
    @Volatile var hasAppearance: Boolean = false
    @Volatile var layoutSettings: JSONObject? = null
    val toggleStates = mutableMapOf<String, Boolean>()
    @Volatile var confirmHandler: ((String, () -> Unit) -> Unit)? = null
    @Volatile var latencyMs: Long = -1L
    @Volatile var connected: Boolean = false

    fun layoutBool(key: String, def: Boolean): Boolean =
        layoutSettings?.optBoolean(key, def) ?: def
    fun layoutInt(key: String, def: Int): Int =
        layoutSettings?.optInt(key, def) ?: def

    /**
     * タイル全体の不透明度（文字・アイコン含む）。個別指定があれば全体
     * （appearance.tileOpacity 0〜100、0=全タイル完全透明）を置き換える。
     * - 新PC（layout settings.opacityV2=true）: -1/欠落=全体、0=完全透明、1〜100=個別
     * - 旧PC（opacityV2 無し）: 旧解釈のまま 0/負数/欠落=全体、1〜100=個別。
     *   アプリだけ先に更新して旧PCに繋いでも全タイルが消えないための互換。
     */
    fun tileAlpha(btnData: JSONObject): Float {
        val whole = appearance.tileOpacity.coerceIn(0, 100)
        if (!btnData.has("opacity") || btnData.isNull("opacity")) return whole / 100f
        val o = btnData.optInt("opacity", -1)
        val pct = if (layoutBool("opacityV2", false)) {
            if (o < 0) whole else o
        } else {
            if (o > 0) o else whole
        }
        return pct.coerceIn(0, 100) / 100f
    }
}

object PaaPressSeq {
    private val seq = AtomicInteger(0)
    fun next(): Int = seq.incrementAndGet()
}

data class Appearance(
    val theme: String = "midnight",
    val accent: String = "#5b8cff",
    val bgColor: String = "#0b0e14",
    val bgColor2: String = "#141a26",
    val bgGradientAngle: Int = 135,
    val bgBlur: Int = 0,
    val bgDim: Int = 0,
    val bgVignette: Int = 0,
    val tileGap: Int = 6,
    val pagePadding: Int = 4,
    val tileRadius: Int = 14,
    val tileBorderWidth: Int = 1,
    val tileBorderColor: String = "#ffffff22",
    val tileShadow: Int = 0,
    val tileOpacity: Int = 100,
    val labelSize: Int = 11,
    val labelWeight: Int = 600,
    val labelAlign: String = "center",
    val labelPosition: String = "bottom",
    val iconScale: Int = 100,
    val pressStyle: String = "scale",
    val pressScale: Int = 95,
    val pageTransition: String = "slide",
    val indicator: String = "dots",
    val fontFamily: String = "system",
    val showPageName: Boolean = false,
    val statusStyle: String = "dot",
    val progressHeight: Int = 4,
    val progressWidth: Int = 100
) {
    companion object {
        private fun preset(theme: String): Appearance = when (theme) {
            "paper" -> Appearance(theme, "#b45309", "#f5efe4", "#e9dfc9", 135, 0, 0, 10, 8, 12, 16, 1, "#00000022", 2, 100, 11, 600, "center", "bottom", 100, "sink", 97, "fade", "dots", "serif", false, "pill")
            "industrial" -> Appearance(theme, "#ff5a00", "#e8e8e6", "#d4d4d0", 90, 0, 0, 0, 4, 8, 2, 2, "#11111155", 0, 100, 11, 800, "left", "bottom", 100, "sink", 98, "slide", "bar", "mono", true, "pill")
            "neon" -> Appearance(theme, "#00e5ff", "#050510", "#1a0533", 135, 0, 0, 30, 8, 10, 18, 1, "#00e5ff66", 8, 95, 11, 800, "center", "bottom", 110, "glow", 94, "scale", "dots", "system", false, "dot")
            "glass" -> Appearance(theme, "#7dd3fc", "#1c2733", "#2c3e50", 135, 12, 10, 20, 10, 16, 24, 1, "#ffffff44", 6, 80, 11, 600, "center", "bottom", 100, "scale", 95, "fade", "dots", "rounded", false, "pill")
            "sakura" -> Appearance(theme, "#ec4899", "#2a1622", "#3d1f31", 135, 0, 0, 20, 8, 12, 20, 1, "#f9a8d455", 4, 100, 11, 600, "center", "bottom", 100, "scale", 95, "fade", "dots", "rounded", false, "dot")
            // Material Design 3: tonal surface / primary container / pill / 大きめ角丸
            "material" -> Appearance(theme, "#d0bcff", "#141218", "#211f26", 135, 0, 0, 0, 8, 16, 16, 1, "#49454f", 1, 100, 12, 600, "center", "bottom", 100, "scale", 96, "fade", "dots", "system", false, "pill")
            "mono" -> Appearance(theme, "#ffffff", "#0a0a0a", "#1c1c1c", 90, 0, 0, 0, 6, 8, 8, 1, "#ffffff33", 0, 100, 11, 600, "center", "bottom", 100, "none", 100, "none", "number", "mono", true, "dot")
            else -> Appearance()
        }

        fun parse(o: JSONObject?): Appearance {
            if (o == null) return Appearance()
            val base = preset(o.optString("theme", "midnight"))
            fun s(k: String, d: String) = if (o.has(k) && !o.isNull(k)) o.optString(k, d) else d
            fun i(k: String, d: Int) = if (o.has(k) && !o.isNull(k)) o.optInt(k, d) else d
            fun b(k: String, d: Boolean) = if (o.has(k) && !o.isNull(k)) o.optBoolean(k, d) else d
            return Appearance(
                theme = s("theme", base.theme),
                accent = s("accent", base.accent),
                bgColor = s("bgColor", base.bgColor),
                bgColor2 = s("bgColor2", base.bgColor2),
                bgGradientAngle = i("bgGradientAngle", base.bgGradientAngle),
                bgBlur = i("bgBlur", base.bgBlur).coerceIn(0, 24),
                bgDim = i("bgDim", base.bgDim).coerceIn(0, 80),
                bgVignette = i("bgVignette", base.bgVignette).coerceIn(0, 80),
                tileGap = i("tileGap", base.tileGap).coerceIn(4, 28),
                pagePadding = i("pagePadding", base.pagePadding).coerceIn(0, 40),
                tileRadius = i("tileRadius", base.tileRadius).coerceIn(0, 36),
                tileBorderWidth = i("tileBorderWidth", base.tileBorderWidth).coerceIn(0, 4),
                tileBorderColor = s("tileBorderColor", base.tileBorderColor),
                tileShadow = i("tileShadow", base.tileShadow).coerceIn(0, 24),
                tileOpacity = i("tileOpacity", base.tileOpacity).coerceIn(0, 100),
                labelSize = i("labelSize", base.labelSize).coerceIn(9, 22),
                labelWeight = i("labelWeight", base.labelWeight),
                labelAlign = s("labelAlign", base.labelAlign),
                labelPosition = s("labelPosition", base.labelPosition),
                iconScale = i("iconScale", base.iconScale).coerceIn(50, 140),
                pressStyle = s("pressStyle", base.pressStyle),
                pressScale = i("pressScale", base.pressScale).coerceIn(88, 100),
                pageTransition = s("pageTransition", base.pageTransition),
                indicator = s("indicator", base.indicator),
                fontFamily = s("fontFamily", base.fontFamily),
                showPageName = b("showPageName", base.showPageName),
                statusStyle = s("statusStyle", base.statusStyle),
                progressHeight = i("progressHeight", base.progressHeight).coerceIn(2, 20),
                progressWidth = i("progressWidth", base.progressWidth).coerceIn(30, 100)
            )
        }
    }
}

object PaaUi {
    // ★ config の色は CSS 形式（#RRGGBB / #RRGGBBAA）。Android の Color.parseColor は
    //   8桁を #AARRGGBB と解釈するため、そのまま渡すと #ffffff22（薄い白のはず）が
    //   不透明な黄色（R=FF,G=FF,B=22）になる。8桁は末尾の透明度を先頭へ移してから渡す。
    fun color(hex: String, fallback: Int): Int = try {
        val h = hex.trim()
        when {
            h.isEmpty() -> fallback
            h.length == 9 && h[0] == '#' -> Color.parseColor("#" + h.substring(7, 9) + h.substring(1, 7))
            h.length == 5 && h[0] == '#' -> Color.parseColor(
                "#" + h[4] + h[4] + h[1] + h[1] + h[2] + h[2] + h[3] + h[3])
            else -> Color.parseColor(h)
        }
    } catch (_: Exception) { fallback }

    fun withAlpha(color: Int, alphaPercent: Int): Int =
        Color.argb((255 * alphaPercent.coerceIn(0, 100) / 100f).toInt(),
            Color.red(color), Color.green(color), Color.blue(color))

    // CSS linear-gradient の角度定義に合わせる（PCプレビューと色の並びを一致させる）。
    // CSS: 0deg=上向き（色1が下・色2が上）、90deg=右向き、135deg=右下向き、
    //      180deg=下向き、時計回り。GradientDrawable.Orientation は
    //      「色1の開始位置 → 色2の終了位置」なので、CSS の向きの始点側を取る。
    //      例: 既定135deg は CSS では左上(色1)→右下(色2) = TL_BR。
    // ※ GradientDrawable は8方向しか持たないため、角度は45°単位に量子化される。
    fun orientation(angle: Int): GradientDrawable.Orientation {
        val a = ((angle % 360) + 360) % 360
        return when {
            a < 23 || a >= 338 -> GradientDrawable.Orientation.BOTTOM_TOP // 0deg: 下→上
            a < 68 -> GradientDrawable.Orientation.BL_TR                  // 45deg: 左下→右上
            a < 113 -> GradientDrawable.Orientation.LEFT_RIGHT            // 90deg: 左→右
            a < 158 -> GradientDrawable.Orientation.TL_BR                 // 135deg: 左上→右下
            a < 203 -> GradientDrawable.Orientation.TOP_BOTTOM            // 180deg: 上→下
            a < 248 -> GradientDrawable.Orientation.TR_BL                 // 225deg: 右上→左下
            a < 293 -> GradientDrawable.Orientation.RIGHT_LEFT            // 270deg: 右→左
            else -> GradientDrawable.Orientation.BR_TL                    // 315deg: 右下→左上
        }
    }

    fun typeface(family: String, weight: Int): Typeface {
        val base = when (family) {
            "mono" -> Typeface.MONOSPACE
            "serif" -> Typeface.SERIF
            "rounded" -> Typeface.create("sans-serif-rounded", Typeface.NORMAL)
            else -> Typeface.SANS_SERIF
        }
        val style = if (weight >= 600) Typeface.BOLD else Typeface.NORMAL
        return try {
            if (Build.VERSION.SDK_INT >= 28) Typeface.create(base, weight.coerceIn(100, 900), false)
            else Typeface.create(base, style)
        } catch (_: Exception) { Typeface.create(base, style) }
    }

    fun prefs(ctx: Context) = ctx.getSharedPreferences("paadesk_prefs", Context.MODE_PRIVATE)

    /** 触覚: 設定ON かつ layout settings.haptics が false でない時。強さはローカル設定 0-100。 */
    fun hapticMs(ctx: Context, baseMs: Long): Long {
        val p = prefs(ctx)
        if (!p.getBoolean("vibrate_enabled", true)) return 0L
        if (!PaaState.layoutBool("haptics", true)) return 0L
        val strength = p.getInt("haptic_strength", 50).coerceIn(0, 100)
        if (strength <= 0) return 0L
        return (baseMs * (0.3f + strength / 100f * 1.4f)).toLong().coerceIn(1L, 200L)
    }

    fun isDangerous(action: JSONObject?): Boolean {
        if (action == null) return false
        val type = action.optString("type", "")
        val op = action.optString("op", "")
        return (type == "system" && op in setOf("shutdown", "restart", "sleep", "recycleEmpty")) ||
            (type == "window" && op == "close")
    }

    fun dangerousLabel(action: JSONObject?): String {
        val op = action?.optString("op", "") ?: ""
        return when (op) {
            "shutdown" -> "PCをシャットダウンしますか？"
            "restart" -> "PCを再起動しますか？"
            "sleep" -> "PCをスリープさせますか？"
            "recycleEmpty" -> "ごみ箱を空にしますか？"
            "close" -> "前面のウィンドウを閉じますか？"
            else -> "実行しますか？"
        }
    }

    fun confirmDangerousEnabled(ctx: Context): Boolean {
        val local = prefs(ctx).getBoolean("confirm_dangerous_local", true)
        return local && PaaState.layoutBool("confirmDangerous", true)
    }
}

/** メディア位置の補間と歌詞現在行。 */
object PaaMedia {
    fun positionSec(media: JSONObject, receivedAtElapsed: Long): Double {
        val pos = media.optDouble("positionSec", -1.0)
        if (pos < 0) return -1.0
        if (!media.optBoolean("playing", false)) return pos
        // ★ PCの時計（positionAt）とスマホの時計はズレるため使わない。
        //   受信した瞬間からの経過時間だけで補間する（歌詞ズレの主因だった）。
        val delta = (SystemClock.elapsedRealtime() - receivedAtElapsed) / 1000.0
        var p = pos + delta.coerceIn(0.0, 3600.0)
        val dur = media.optDouble("durationSec", -1.0)
        if (dur > 0 && p > dur) p = dur
        return p
    }

    /** 歌詞判定用位置。PC設定 lyricsOffsetMs（-2000〜2000）で微調整できる。 */
    fun lyricPositionSec(media: JSONObject, receivedAtElapsed: Long): Double {
        val p = positionSec(media, receivedAtElapsed)
        if (p < 0) return p
        return p + PaaState.layoutInt("lyricsOffsetMs", 0).coerceIn(-2000, 2000) / 1000.0
    }

    /** 歌詞の行リスト。synced があればそれ、無ければ plain を行分割（推定表示用）。 */
    fun lyricLines(media: JSONObject): List<String> {
        val lyrics = media.optJSONObject("lyrics") ?: return emptyList()
        val synced = lyrics.optJSONArray("synced")
        if (synced != null && synced.length() > 0) {
            val out = ArrayList<String>(minOf(synced.length(), 200))
            for (i in 0 until minOf(synced.length(), 200)) {
                out.add(synced.optJSONArray(i)?.optString(1, "") ?: "")
            }
            return out
        }
        val plain = lyrics.optString("plain", "")
        if (plain.isEmpty()) return emptyList()
        return plain.split("\n").map { it.trim() }.filter { it.isNotEmpty() }.take(200)
    }

    fun isSynced(media: JSONObject): Boolean {
        val synced = media.optJSONObject("lyrics")?.optJSONArray("synced")
        return synced != null && synced.length() > 0
    }

    /** 現在行 index。synced は時刻で、plain は再生位置/長さの割合で推定。無ければ -1。 */
    fun lyricIndex(media: JSONObject, posSec: Double): Int {
        val lyrics = media.optJSONObject("lyrics") ?: return -1
        val synced = lyrics.optJSONArray("synced")
        if (synced != null && synced.length() > 0) {
            val n = minOf(synced.length(), 200)
            var idx = -1
            for (i in 0 until n) {
                val row = synced.optJSONArray(i) ?: continue
                if (row.optDouble(0, Double.MAX_VALUE) <= posSec) idx = i else break
            }
            return idx
        }
        val lines = lyricLines(media)
        if (lines.isEmpty()) return -1
        val dur = media.optDouble("durationSec", -1.0)
        if (dur <= 0 || posSec < 0) return 0
        val ratio = (posSec / dur).coerceIn(0.0, 0.999)
        return (ratio * lines.size).toInt().coerceIn(0, lines.size - 1)
    }

    fun lyricLine(media: JSONObject, index: Int): String {
        if (index < 0) return ""
        val lines = lyricLines(media)
        return if (index < lines.size) lines[index] else ""
    }

    fun currentLyric(media: JSONObject, posSec: Double): String =
        lyricLine(media, lyricIndex(media, posSec))

    fun hasLyrics(media: JSONObject): Boolean {
        val lyrics = media.optJSONObject("lyrics") ?: return false
        val synced = lyrics.optJSONArray("synced")
        return (synced != null && synced.length() > 0) || lyrics.optString("plain", "").isNotEmpty()
    }
}

/** ローカルタイマー / カウンター（ページをまたいで共有）。 */
object PaaLocalTiles {
    class TimerState {
        var endAtElapsed: Long = 0L
        var remainingMs: Long = 0L
        var running: Boolean = false
        var finished: Boolean = false
        var label: String = ""
    }
    val timers = mutableMapOf<String, TimerState>()

    fun timerRemainingMs(st: TimerState): Long =
        if (st.running) (st.endAtElapsed - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        else st.remainingMs

    fun counterValue(ctx: Context, key: String): Int =
        PaaUi.prefs(ctx).getInt("counter_$key", 0)

    fun counterSet(ctx: Context, key: String, value: Int) {
        PaaUi.prefs(ctx).edit().putInt("counter_$key", value).apply()
    }
}
