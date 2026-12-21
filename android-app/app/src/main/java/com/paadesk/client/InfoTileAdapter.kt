package com.paadesk.client

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONArray
import org.json.JSONObject

/**
 * 情報タイル専用アダプタ。
 * ボタンと同じグリッド内で、情報ディスプレイとして振る舞う。
 * タップしてもアクションは実行しない。
 */
class InfoTileAdapter(
    private val context: Context,
    private val buttons: JSONArray,
    private val totalCells: Int,
    private val pageIndex: Int,
    private val onDebug: (String) -> Unit
) : RecyclerView.Adapter<InfoTileAdapter.InfoViewHolder>() {

    companion object {
        private const val TAG = "PaaDeskInfoTile"
        private const val CORNER_RADIUS_DP = 14f
    }

    /**
     * 情報タイルの最新値キャッシュ。
     * MainActivity から updateInfo() で更新される。
     */
    private val infoCache = mutableMapOf<String, JSONObject>()

    class InfoViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val container: LinearLayout = view.findViewById(R.id.infoTileContainer)
        val value: TextView = view.findViewById(R.id.infoValue)
        val unit: TextView = view.findViewById(R.id.infoUnit)
        val label: TextView = view.findViewById(R.id.infoLabel)
        val sub: TextView = view.findViewById(R.id.infoSub)
        val progress: ProgressBar = view.findViewById(R.id.infoProgress)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): InfoViewHolder {
        val v = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_info_tile, parent, false)
        return InfoViewHolder(v)
    }

    override fun getItemCount(): Int = totalCells

    /**
     * 情報データを更新する（UIスレッドから呼ぶ）
     */
    fun updateInfo(key: String, data: JSONObject) {
        // ★ 高速化: 全体再描画ではなく、該当ソースのタイルだけ更新する
        val prev = infoCache[key]
        if (prev != null && prev.toString() == data.toString()) return
        infoCache[key] = data
        for (pos in 0 until minOf(totalCells, buttons.length())) {
            if (buttons.isNull(pos)) continue
            val b = buttons.optJSONObject(pos) ?: continue
            if (b.optString("tileType", "button") != "info") continue
            val src = b.optString("infoSource", "cpu")
            val match = src == key || (key == "media" && src == "lyrics")
            if (match) {
                try { notifyItemChanged(pos) } catch (_: Exception) {}
            }
        }
    }

    /**
     * スナップショット全量更新
     */
    fun updateSnapshot(snapshot: JSONObject) {
        val keys = snapshot.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = snapshot.optJSONObject(k) ?: continue
            updateInfo(k, v)
        }
    }

    override fun onBindViewHolder(holder: InfoViewHolder, position: Int) {
        val container = holder.container
        val valueView = holder.value
        val unitView = holder.unit
        val labelView = holder.label
        val subView = holder.sub
        val progressBar = holder.progress

        // リセット
        valueView.text = "--"
        unitView.text = ""
        labelView.text = ""
        subView.text = ""
        progressBar.visibility = View.GONE
        progressBar.progress = 0
        container.setBackgroundColor(Color.TRANSPARENT)
        container.setOnClickListener(null)
        container.isClickable = false

        if (position >= buttons.length() || buttons.isNull(position)) {
            container.visibility = View.INVISIBLE
            return
        }
        val btnData = buttons.optJSONObject(position) ?: run {
            container.visibility = View.INVISIBLE
            return
        }
        if (btnData.optString("tileType", "button") != "info") {
            container.visibility = View.INVISIBLE
            return
        }

        container.visibility = View.VISIBLE

        // 背景（bgAlpha=0% で背景だけ消え、文字と枠は残る）
        val bgColor = btnData.optString("bgColor", "#000000")
        val bgAlpha = btnData.optInt("bgAlpha", 60).coerceIn(0, 100)
        val ap = PaaState.appearance
        val borderW = btnData.optInt("borderWidth", -1)
        container.background = buildInfoBackground(bgColor, bgAlpha,
            if (borderW >= 0) borderW else ap.tileBorderWidth,
            btnData.optString("borderColor", "").ifEmpty { ap.tileBorderColor })
        // タイル全体の不透明度（opacity: -1=全体 / 0=完全透明。旧PCは旧解釈）
        container.alpha = PaaState.tileAlpha(btnData)

        val source = btnData.optString("infoSource", "cpu")
        val label = btnData.optString("infoLabel", source.uppercase())
        val format = btnData.optString("infoFormat", "percent")

        labelView.text = label

        val data = infoCache[source]
        if (data == null) {
            valueView.text = "--"
            subView.text = "待機中"
            return
        }

        // ソース別に表示を組み立て
        when (source) {
            "cpu" -> renderCpu(valueView, unitView, subView, progressBar, data, format)
            "cpu_temp" -> renderCpuTemp(valueView, unitView, subView, progressBar, data, format)
            "mem" -> renderMem(valueView, unitView, subView, progressBar, data, format)
            "disk" -> renderDisk(valueView, unitView, subView, progressBar, data, format)
            "net" -> renderNet(valueView, unitView, subView, data, format)
            "obs" -> renderObs(valueView, unitView, subView, data, format)
            "web" -> renderWeb(valueView, unitView, subView, data, format)
            "clock" -> renderClock(valueView, unitView, subView, data, format)
            "weather" -> {
                valueView.text = if (data.optBoolean("available", false))
                    fmtNum(data.optDouble("tempC", 0.0)) else "--"
                unitView.text = "°C"
                subView.text = data.optString("label", data.optString("place", ""))
            }
            "api" -> {
                valueView.text = data.optString("text", data.opt("value")?.toString() ?: "--")
                unitView.text = ""
                subView.text = data.optString("error", "API")
            }
            "uptime" -> {
                valueView.text = data.optString("text", "--")
                unitView.text = ""
                subView.text = "稼働時間"
            }
            "process" -> {
                valueView.text = if (data.optBoolean("running", false)) "●" else "○"
                unitView.text = ""
                subView.text = data.optString("name", "")
            }
            "media", "lyrics" -> {
                valueView.text = data.optString("title", "--")
                unitView.text = ""
                subView.text = data.optString("artist", "")
            }
            else -> {
                valueView.text = "--"
                subView.text = source
            }
        }
    }

    // ============================================================
    // ソース別レンダリング
    // ============================================================
    private fun renderCpu(value: TextView, unit: TextView, sub: TextView,
                          progress: ProgressBar, data: JSONObject, format: String) {
        val pct = data.optDouble("usage", 0.0)
        value.text = fmtNum(pct)
        unit.text = "%"
        sub.text = "CPU"
        if (format == "progress") {
            progress.visibility = View.VISIBLE
            progress.progress = pct.toInt().coerceIn(0, 100)
        }
    }

    private fun renderCpuTemp(value: TextView, unit: TextView, sub: TextView,
                              progress: ProgressBar, data: JSONObject, format: String) {
        val t = data.optDouble("main", -1.0)
        if (t < 0) {
            value.text = "N/A"
            unit.text = ""
            sub.text = "温度取得不可"
        } else {
            value.text = fmtNum(t)
            unit.text = "°C"
            sub.text = "CPU温度"
            if (format == "progress") {
                progress.visibility = View.VISIBLE
                progress.max = 100
                progress.progress = t.toInt().coerceIn(0, 100)
            }
        }
    }

    private fun renderMem(value: TextView, unit: TextView, sub: TextView,
                          progress: ProgressBar, data: JSONObject, format: String) {
        val pct = data.optDouble("usagePercent", 0.0)
        val used = data.optLong("used", 0)
        val total = data.optLong("total", 1)
        value.text = fmtNum(pct)
        unit.text = "%"
        sub.text = "${formatBytes(used)} / ${formatBytes(total)}"
        if (format == "progress") {
            progress.visibility = View.VISIBLE
            progress.progress = pct.toInt().coerceIn(0, 100)
        }
    }

    private fun renderDisk(value: TextView, unit: TextView, sub: TextView,
                           progress: ProgressBar, data: JSONObject, format: String) {
        val disks = data.optJSONArray("disks")
        if (disks == null || disks.length() == 0) {
            value.text = "--"
            return
        }
        // 最初のディスクを表示
        val d = disks.optJSONObject(0) ?: return
        val pct = d.optDouble("usagePercent", 0.0)
        value.text = fmtNum(pct)
        unit.text = "%"
        sub.text = "${formatBytes(d.optLong("used"))} / ${formatBytes(d.optLong("total"))}"
        if (format == "progress") {
            progress.visibility = View.VISIBLE
            progress.progress = pct.toInt().coerceIn(0, 100)
        }
    }

    private fun renderNet(value: TextView, unit: TextView, sub: TextView,
                          data: JSONObject, format: String) {
        val rx = data.optString("totalRxSecFormatted", "0 B/s")
        val tx = data.optString("totalTxSecFormatted", "0 B/s")
        if (format == "bytes") {
            value.text = rx
            unit.text = ""
            sub.text = "↑ $tx"
        } else {
            value.text = rx
            unit.text = ""
            sub.text = "↓${rx}  ↑${tx}"
        }
    }

    private fun renderObs(value: TextView, unit: TextView, sub: TextView,
                          data: JSONObject, format: String) {
        if (!data.optBoolean("connected", false)) {
            value.text = "OFF"
            unit.text = ""
            sub.text = "OBS未接続"
            return
        }
        val cpu = data.optDouble("cpuUsage", 0.0)
        val fps = data.optDouble("activeFps", 0.0)
        val mem = data.optDouble("memoryUsage", 0.0)
        when (format) {
            "percent" -> { value.text = fmtNum(cpu); unit.text = "%"; sub.text = "OBS CPU" }
            "number" -> { value.text = fmtNum(fps); unit.text = "fps"; sub.text = "OBS FPS" }
            "bytes" -> { value.text = fmtNum(mem); unit.text = "MB"; sub.text = "OBS MEM" }
            else -> {
                value.text = fmtNum(cpu); unit.text = "%"
                sub.text = "${fmtNum(fps)}fps ${fmtNum(mem)}MB"
            }
        }
    }

    private fun renderWeb(value: TextView, unit: TextView, sub: TextView,
                          data: JSONObject, format: String) {
        val targets = data.optJSONArray("targets")
        if (targets == null || targets.length() == 0) {
            value.text = "--"
            sub.text = "Web監視なし"
            return
        }
        val t = targets.optJSONObject(0) ?: return
        val ok = t.optBoolean("ok", false)
        val latency = t.optInt("latency", 0)
        if (format == "text") {
            value.text = if (ok) "OK" else "NG"
            sub.text = t.optString("label", t.optString("url"))
        } else {
            value.text = if (ok) "${latency}" else "NG"
            unit.text = if (ok) "ms" else ""
            sub.text = t.optString("label", t.optString("url"))
        }
    }

    private fun renderClock(value: TextView, unit: TextView, sub: TextView,
                            data: JSONObject, format: String) {
        value.text = data.optString("time", "--:--:--")
        unit.text = ""
        sub.text = data.optString("date", "")
    }

    // ============================================================
    // ユーティリティ
    // ============================================================
    private fun fmtNum(v: Double): String {
        return if (v == v.toLong().toDouble()) v.toLong().toString()
        else String.format("%.1f", v)
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0)
        if (bytes < 1024L * 1024 * 1024) return String.format("%.1f MB", bytes / 1024.0 / 1024)
        return String.format("%.2f GB", bytes / 1024.0 / 1024 / 1024)
    }

    private fun buildInfoBackground(colorHex: String, alphaPercent: Int,
                                    borderWidthDp: Int = 1,
                                    borderColorHex: String = ""): android.graphics.drawable.Drawable {
        val density = context.resources.displayMetrics.density
        val radiusPx = CORNER_RADIUS_DP * density
        val strokeW = (borderWidthDp * density).toInt()
        val baseColor = PaaUi.color(colorHex, Color.BLACK)
        val r = Color.red(baseColor); val g = Color.green(baseColor); val b = Color.blue(baseColor)
        val a = (255 * alphaPercent / 100f).toInt()
        // 枠は背景の濃さ（bgAlpha）に連動させない。bgAlpha=0% でも、枠色が
        // 個別未指定なら全体設定の枠色で残る（枠も消す場合は枠の太さ0）。
        val effectiveBorderHex = borderColorHex.ifEmpty { PaaState.appearance.tileBorderColor }
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(Color.argb(a, r, g, b))
            if (strokeW > 0) setStroke(strokeW,
                if (effectiveBorderHex.isNotEmpty()) PaaUi.color(effectiveBorderHex, Color.WHITE)
                else Color.argb(0x22, 255, 255, 255))
        }
    }
}