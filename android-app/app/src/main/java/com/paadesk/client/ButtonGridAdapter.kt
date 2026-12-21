package com.paadesk.client

import android.content.Context
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.os.Looper
import android.os.Vibrator
import android.util.Log
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.graphics.Outline
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import org.json.JSONArray
import org.json.JSONObject

class ButtonGridAdapter(
    private val context: Context,
    private var buttons: JSONArray,
    private val totalCells: Int,
    private val cols: Int = 5,
    private val rows: Int = 6,
    val pageIndex: Int,
    private val vibrator: Vibrator,
    private val onDebug: (String) -> Unit,
    private val onMediaClick: () -> Unit = {}
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    companion object {
        private const val VIEW_TYPE_BUTTON = 0
        private const val VIEW_TYPE_INFO = 1
        private const val TAG = "PaaDeskGrid"
        private const val CORNER_RADIUS_DP = 14f
        // ★ 高速化: payload 付き再描画（フルバインド＝アイコン/背景の作り直しを避ける）
        const val PAYLOAD_INFO = "info"
        const val PAYLOAD_ACK = "ack"
        const val PAYLOAD_BADGE = "badge"
    }

    private val infoCache = mutableMapOf<String, JSONObject>()
    var pageBtnSize: Int = 90
    @Volatile private var mediaReceivedAt: Long = 0L

    /**
     * span 配置エントリ。adapter position = entries の順序、
     * cellIndex = buttons 配列上のセル番号。span があると両者は一致しないため、
     * データ参照は cellIndex、notify / ack / boundPosition は adapter position で統一する。
     */
    var entries: List<WidgetEntry> = emptyList()
        private set

    fun cellIndexForPosition(position: Int): Int =
        entries.getOrNull(position)?.cellIndex ?: position

    fun entryForPosition(position: Int): WidgetEntry? = entries.getOrNull(position)

    // ★ 高速化: 位置インデックスを事前構築し、更新時は該当タイルだけを触る
    //   （いずれも adapter position のリスト）
    private var positionsById: Map<String, List<Int>> = emptyMap()
    private var infoPositionsBySource: Map<String, List<Int>> = emptyMap()
    private var badgePositions: List<Int> = emptyList()
    private var recyclerView: RecyclerView? = null
    private val visibleRect = android.graphics.Rect()
    private val ackHandler = Handler(Looper.getMainLooper())
    private val ackClearRunnables = mutableMapOf<Int, Runnable>()
    // 楽観的更新の巻き戻し用（ack 失敗時）
    private val pendingTogglePrev = mutableMapOf<String, Boolean?>()
    private val pendingMediaFlip = mutableSetOf<String>()
    private val pendingVolumePrev = mutableMapOf<String, Pair<Int, Boolean>>()

    init { rebuildIndex() }

    /**
     * 配置アルゴリズム（PCプレビューと共通仕様）:
     * セルを row-major に走査し、被覆済みセルはアイテム化しない。
     * 未被覆セルは spanX=clamp(1..cols-col)、spanY=clamp(1..rows-row) で
     * 矩形を占有する。空セル（ボタン無し / id空の通常ボタン）も位置維持のため
     * 1×1 エントリとして残す。情報タイルは id が空でも実タイルとして扱う。
     */
    private fun computeEntries(): List<WidgetEntry> {
        val c = cols.coerceAtLeast(1)
        val r = rows.coerceAtLeast(1)
        val occupied = BooleanArray(c * r)
        val out = mutableListOf<WidgetEntry>()
        for (row in 0 until r) {
            for (col in 0 until c) {
                val cell = row * c + col
                if (occupied[cell]) continue
                val btn = if (cell < buttons.length() && !buttons.isNull(cell))
                    buttons.optJSONObject(cell) else null
                val isEmpty = btn == null ||
                    (btn.optString("tileType", "button") != "info" &&
                        btn.optString("id", "").isEmpty())
                val spanX = if (isEmpty) 1
                    else btn!!.optInt("spanX", 1).coerceIn(1, c - col)
                val spanY = if (isEmpty) 1
                    else btn!!.optInt("spanY", 1).coerceIn(1, r - row)
                for (dy in 0 until spanY) {
                    for (dx in 0 until spanX) {
                        occupied[(row + dy) * c + (col + dx)] = true
                    }
                }
                out.add(WidgetEntry(cell, col, row, spanX, spanY))
            }
        }
        return out
    }

    private fun rebuildIndex() {
        entries = computeEntries()
        val byId = mutableMapOf<String, MutableList<Int>>()
        val bySource = mutableMapOf<String, MutableList<Int>>()
        val badges = mutableListOf<Int>()
        for ((pos, entry) in entries.withIndex()) {
            val cell = entry.cellIndex
            if (cell >= buttons.length() || buttons.isNull(cell)) continue
            val b = buttons.optJSONObject(cell) ?: continue
            val id = b.optString("id", "")
            if (id.isNotEmpty()) byId.getOrPut(id) { mutableListOf() }.add(pos)
            if (b.optString("tileType", "button") == "info") {
                val src = b.optString("infoSource", "cpu")
                bySource.getOrPut(src) { mutableListOf() }.add(pos)
                if (src == "media") bySource.getOrPut("lyrics") { mutableListOf() }.add(pos)
            } else {
                val type = b.optJSONObject("action")?.optString("type", "") ?: ""
                if (b.optString("badge", "").isNotEmpty() || type == "toggle" ||
                    type == "timer" || type == "counter") badges.add(pos)
            }
        }
        positionsById = byId
        infoPositionsBySource = bySource
        badgePositions = badges
    }

    /** レイアウト差し替え時にアダプタを作り直さず再利用する。 */
    fun updateButtons(newButtons: JSONArray) {
        buttons = newButtons
        rebuildIndex()
        // adapter position の意味が変わり得るので、旧位置の ack フラッシュは捨てる
        ackStates.clear()
        for ((_, r) in ackClearRunnables) ackHandler.removeCallbacks(r)
        ackClearRunnables.clear()
        notifyDataSetChanged()
    }

    /** ローカル設定変更後の全タイル再描画（歌詞/アートOFF等の旧表示を残さない）。 */
    fun refreshAllTiles() {
        try { notifyDataSetChanged() } catch (_: Exception) {}
    }

    /**
     * タイルの子View全部をタッチ非消費にする。
     * container（match_parent）が clickable だと DOWN をそこで消費してしまい、
     * 親 itemView の OnTouchListener（タップ/長押し判定）に届かなくなる。
     * 子は見た目だけにし、タッチは必ず itemView で受ける。
     * ※ setOnClickListener(null) だけでは clickable は戻らないので、
     *   リスナーを外した後にフラグも明示的に落とす。
     */
    private fun disableDescendantTouch(root: View) {
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) disableDescendantTouch(root.getChildAt(i))
        }
        root.setOnClickListener(null)
        root.setOnLongClickListener(null)
        root.isClickable = false
        root.isLongClickable = false
        root.isFocusable = false
        root.isFocusableInTouchMode = false
    }

    /** タイル全体の不透明度。解釈は PaaState.tileAlpha（PCプレビューと同じ意味）。 */
    private fun tileAlpha(btnData: JSONObject): Float = PaaState.tileAlpha(btnData)

    /**
     * ラベルサイズ。PCプレビュー(applyLabelStyle)と同じ優先順位:
     * labelSize(>0) ＞ labelFontSize(既定10以外＝個別指定) ＞ 全体 labelSize。
     * 旧PC（appearance無し）では従来どおり labelFontSize（既定10）を使う。
     */
    private fun labelSizeSp(btnData: JSONObject): Float {
        val btnLabelSize = btnData.optInt("labelSize", 0)
        val fontSize = btnData.optDouble("labelFontSize", 10.0)
        return when {
            btnLabelSize > 0 -> btnLabelSize.toFloat()
            btnData.has("labelFontSize") && fontSize != 10.0 -> fontSize.toFloat()
            PaaState.hasAppearance -> PaaState.appearance.labelSize.toFloat()
            else -> fontSize.toFloat()
        }.coerceIn(8f, 24f)
    }

    override fun onAttachedToRecyclerView(rv: RecyclerView) {
        super.onAttachedToRecyclerView(rv)
        recyclerView = rv
    }

    override fun onDetachedFromRecyclerView(rv: RecyclerView) {
        if (recyclerView === rv) recyclerView = null
        super.onDetachedFromRecyclerView(rv)
    }

    /** 表示中（画面内）のタイルだけ再描画する。画面外はページ表示時に refreshVisibleInfo で追いつく。 */
    private fun notifyVisible(pos: Int, payload: String) {
        val rv = recyclerView
        if (rv != null && rv.isLaidOut) {
            val holder = rv.findViewHolderForAdapterPosition(pos) ?: return
            if (!holder.itemView.getGlobalVisibleRect(visibleRect)) return
        }
        try { notifyItemChanged(pos, payload) } catch (_: Exception) {}
    }

    /** ページが表示された時に情報タイルを最新化する。 */
    fun refreshVisibleInfo() {
        for ((_, positions) in infoPositionsBySource) {
            for (pos in positions) {
                try { notifyItemChanged(pos, PAYLOAD_INFO) } catch (_: Exception) {}
            }
        }
        for (pos in badgePositions) {
            try { notifyItemChanged(pos, PAYLOAD_BADGE) } catch (_: Exception) {}
        }
    }

    fun updateInfo(key: String, data: JSONObject) {
        // ★ ちらつき対策: 値が前回と同じなら何もしない（artwork等の巨大文字列は比較しない）
        val prev = infoCache[key]
        if (prev != null && key != "media" && prev.toString() == data.toString()) return
        infoCache[key] = data
        if (key == "media") {
            mediaReceivedAt = SystemClock.elapsedRealtime()
            // ★ 高速化: 位置だけの同期では再描画しない（表示は補間で滑らかに進む）。
            //   曲/再生状態/アート/歌詞が変わった時だけタイルを更新する。
            if (prev != null && sameMediaDisplay(prev, data)) return
        }
        notifyInfoTilesChanged(key)
    }

    private fun sameMediaDisplay(a: JSONObject, b: JSONObject): Boolean =
        a.optString("trackKey", "") == b.optString("trackKey", "") &&
        a.optString("title", "") == b.optString("title", "") &&
        a.optString("artist", "") == b.optString("artist", "") &&
        a.optBoolean("playing", false) == b.optBoolean("playing", false) &&
        a.optBoolean("available", false) == b.optBoolean("available", false) &&
        a.optString("artwork", "").length == b.optString("artwork", "").length &&
        (a.optJSONObject("lyrics")?.optString("plain", "")?.length ?: -1) ==
            (b.optJSONObject("lyrics")?.optString("plain", "")?.length ?: -1) &&
        a.optString("artworkStatus", "") == b.optString("artworkStatus", "") &&
        a.optString("lyricsStatus", "") == b.optString("lyricsStatus", "")

    /**
     * ★ 高速化ティック（100ms間隔で呼ばれる想定）:
     * media/lyrics/timer の表示中タイルだけを、notify を介さず直接更新する。
     * 進捗バーは補間位置で滑らかに、歌詞は行が変わった時だけテキストを差し替える。
     */
    fun tick() {
        val media = infoCache["media"]
        if (media != null && media.optBoolean("available", false)) {
            val pos = PaaMedia.positionSec(media, mediaReceivedAt)
            val dur = media.optDouble("durationSec", -1.0)
            // 歌詞判定はオフセット込み位置（進捗バーは従来どおりオフセット無し）
            val lyricPos = PaaMedia.lyricPositionSec(media, mediaReceivedAt)
            val lyricIdx = if (lyricPos >= 0) PaaMedia.lyricIndex(media, lyricPos) else -1
            for (src in listOf("media", "lyrics")) {
                // 歌詞OFF時は歌詞タイルを tick で上書きしない（旧歌詞の復活防止）
                if (src == "lyrics" && !lyricsEnabled()) continue
                for (posIdx in infoPositionsBySource[src].orEmpty()) {
                    val holder = visibleInfoHolder(posIdx) ?: continue
                    if (dur > 0 && pos >= 0) {
                        if (holder.progress.visibility != View.VISIBLE) holder.progress.visibility = View.VISIBLE
                        if (holder.progress.max != 1000) holder.progress.max = 1000
                        val prog = (pos / dur * 1000).toInt().coerceIn(0, 1000)
                        if (holder.progress.progress != prog) holder.progress.progress = prog
                    }
                    // 歌詞行の追従（行が変わった時だけ）
                    if (holder.lastLyricIndex != lyricIdx) {
                        holder.lastLyricIndex = lyricIdx
                        val btn = buttons.optJSONObject(cellIndexForPosition(posIdx))
                        if (src == "lyrics") {
                            val line = PaaMedia.lyricLine(media, lyricIdx)
                            val shown = if (line.isNotEmpty()) line else media.optString("title", "♪")
                            setLyricText(holder.value, shown)
                            val next = PaaMedia.lyricLine(media, lyricIdx + 1)
                            val subText = if (next.isNotEmpty()) next else media.optString("artist", "")
                            if (holder.sub.text.toString() != subText) holder.sub.text = subText
                            holder.sub.visibility =
                                if (subText.isNotEmpty()) View.VISIBLE else View.GONE
                        } else if (btn != null && btn.optBoolean("mediaLyrics", true) && lyricsEnabled()) {
                            val line = PaaMedia.lyricLine(media, lyricIdx)
                            if (line.isNotEmpty()) {
                                setLyricText(holder.sub, line)
                                holder.sub.visibility = View.VISIBLE
                            }
                        }
                    }
                }
            }
        }
        // タイマー（情報タイル型）: 秒が変わった時だけ
        for (posIdx in infoPositionsBySource["timer"].orEmpty()) {
            val holder = visibleInfoHolder(posIdx) ?: continue
            val cell = cellIndexForPosition(posIdx)
            val btn = buttons.optJSONObject(cell) ?: continue
            val key = btn.optString("id", "timer$cell")
            val st = PaaLocalTiles.timers[key] ?: continue
            val remainSec = (PaaLocalTiles.timerRemainingMs(st) + 999) / 1000
            if (holder.lastTimerSec != remainSec) {
                holder.lastTimerSec = remainSec
                try { notifyItemChanged(posIdx, PAYLOAD_INFO) } catch (_: Exception) {}
            }
        }
        checkTimersFinished()
        if (PaaLocalTiles.timers.values.any { it.running }) {
            // ボタン型タイマーのバッジは秒単位でだけ更新
            val nowSec = SystemClock.elapsedRealtime() / 1000
            if (nowSec != lastBadgeTickSec) {
                lastBadgeTickSec = nowSec
                for (pos in badgePositions) notifyVisible(pos, PAYLOAD_BADGE)
            }
        }
    }

    private var lastBadgeTickSec: Long = -1L

    /** 歌詞行が変わった時だけ軽くフェードインする（単一TextViewのため真のクロスフェードではない）。 */
    private fun setLyricText(view: TextView, text: String) {
        if (view.text.toString() == text) return
        view.text = text
        view.animate().cancel()
        view.alpha = 0.35f
        view.animate().alpha(1f).setDuration(160).start()
    }

    private fun visibleInfoHolder(pos: Int): InfoViewHolder? {
        val rv = recyclerView ?: return null
        val holder = rv.findViewHolderForAdapterPosition(pos) as? InfoViewHolder ?: return null
        if (rv.isLaidOut && !holder.itemView.getGlobalVisibleRect(visibleRect)) return null
        return holder
    }

    fun refreshBadges() {
        for (pos in badgePositions) notifyVisible(pos, PAYLOAD_BADGE)
    }

    /** 楽観更新など、同一オブジェクトを書き換えた後の強制再描画。 */
    fun refreshInfoSource(key: String) = notifyInfoTilesChanged(key)

    private fun notifyInfoTilesChanged(onlySource: String? = null) {
        val positions: List<Int> = when {
            onlySource == null -> infoPositionsBySource.values.flatten().distinct()
            onlySource == "media" ->
                (infoPositionsBySource["media"].orEmpty() + infoPositionsBySource["lyrics"].orEmpty()).distinct()
            onlySource.startsWith("api:") || onlySource.startsWith("process:") -> {
                val src = onlySource.substringBefore(":")
                val id = onlySource.substringAfter(":")
                infoPositionsBySource[src].orEmpty().filter {
                    buttons.optJSONObject(cellIndexForPosition(it))?.optString("id", "") == id
                }
            }
            else -> infoPositionsBySource[onlySource].orEmpty()
        }
        for (pos in positions) notifyVisible(pos, PAYLOAD_INFO)
    }

    fun updateInfoSnapshot(snapshot: JSONObject) {
        // ★ 変化したソースのタイルだけ更新する
        val changedSources = mutableListOf<String>()
        val keys = snapshot.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = snapshot.optJSONObject(k) ?: continue
            val prevSnap = infoCache[k]
            if (k == "media") {
                // 位置同期は常に取り込む（再描画するかどうかだけを下で判定）
                infoCache[k] = v
                mediaReceivedAt = SystemClock.elapsedRealtime()
            }
            if (prevSnap == null || (k == "media" && !sameMediaDisplay(prevSnap, v)) ||
                (k != "media" && prevSnap.toString() != v.toString())) {
                infoCache[k] = v
                if (k == "media") mediaReceivedAt = SystemClock.elapsedRealtime()
                changedSources.add(k)
            }
        }
        for (src in changedSources) notifyInfoTilesChanged(src)
    }

    private fun isInfoTile(position: Int): Boolean {
        val cell = cellIndexForPosition(position)
        if (cell >= buttons.length() || buttons.isNull(cell)) return false
        val b = buttons.optJSONObject(cell) ?: return false
        return b.optString("tileType", "button") == "info"
    }

    override fun getItemViewType(position: Int): Int {
        return if (isInfoTile(position)) VIEW_TYPE_INFO else VIEW_TYPE_BUTTON
    }

    class CellViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val container: LinearLayout = view.findViewById(R.id.buttonContainer)
        val icon: ImageView = view.findViewById(R.id.buttonIcon)
        val label: TextView = view.findViewById(R.id.buttonLabel)
        val badge: TextView = view.findViewById(R.id.buttonBadge)
        var lastBitmapW: Int = 0
        var lastBitmapH: Int = 0
        var lastScale: Float = 1f
        var lastX: Float = 0f
        var lastY: Float = 0f
        var layoutListener: View.OnLayoutChangeListener? = null
        var pressHandler: Handler? = null
        var longFired: Boolean = false
        // ★ スワイプ判定用（触れた位置から動いたらボタンとして扱わない）
        var downX: Float = 0f
        var downY: Float = 0f
        var touchMoved: Boolean = false
        // ★ 高速化: payload 更新・アイコン再利用用
        var boundBtnId: String = ""
        var boundBtnData: JSONObject? = null
        var boundPosition: Int = -1
        var normalBackground: android.graphics.drawable.Drawable? = null
        var boundCornerRadius: Float = CORNER_RADIUS_DP
        var boundIconRef: String? = null
        var dispatched: Boolean = false
    }

    // ★ ack フラッシュ状態（adapter position -> ok）
    private val ackStates = mutableMapOf<Int, Boolean>()

    /**
     * ack 受信時の反映。楽観フラッシュ表示中なら成功時はそのまま（再描画なし）、
     * 失敗時だけ即座に赤へ差し替えて楽観的更新を巻き戻す。
     */
    fun flashAck(btnId: String, ok: Boolean) {
        val positions = positionsById[btnId].orEmpty()
        if (!ok) rollbackOptimistic(btnId)
        else {
            pendingTogglePrev.remove(btnId)
            pendingMediaFlip.remove(btnId)
            pendingVolumePrev.remove(btnId)
        }
        for (pos in positions) {
            // トグル等のバッジは ack の確定状態で即更新（フラッシュ設定に関わらず）
            notifyVisible(pos, PAYLOAD_BADGE)
            if (!ackFlashEnabled()) continue
            if (ackStates[pos] == ok) {
                // 楽観表示と同じ → 見た目はそのまま、消去タイマーだけ延長
                scheduleAckClear(pos)
                continue
            }
            ackStates[pos] = ok
            notifyVisible(pos, PAYLOAD_ACK)
            scheduleAckClear(pos)
        }
    }

    /** 送信直後の楽観フラッシュ（成功前提で先に光らせる。失敗 ack で赤に差し替え）。 */
    fun optimisticFlash(pos: Int) {
        if (!ackFlashEnabled()) return
        if (ackStates[pos] == true) { scheduleAckClear(pos); return }
        ackStates[pos] = true
        notifyVisible(pos, PAYLOAD_ACK)
        scheduleAckClear(pos)
    }

    private fun scheduleAckClear(pos: Int) {
        ackClearRunnables.remove(pos)?.let { ackHandler.removeCallbacks(it) }
        val r = Runnable {
            ackClearRunnables.remove(pos)
            ackStates.remove(pos)
            notifyVisible(pos, PAYLOAD_ACK)
        }
        ackClearRunnables[pos] = r
        ackHandler.postDelayed(r, 700)
    }

    private fun rollbackOptimistic(btnId: String) {
        if (pendingTogglePrev.containsKey(btnId)) {
            val prev = pendingTogglePrev.remove(btnId)
            val btn = positionsById[btnId]?.firstOrNull()
                ?.let { buttons.optJSONObject(cellIndexForPosition(it)) }
            val key = btn?.optJSONObject("action")?.optString("stateKey", btnId) ?: btnId
            if (prev == null) PaaState.toggleStates.remove(key)
            else PaaState.toggleStates[key] = prev
        }
        if (pendingMediaFlip.remove(btnId)) {
            infoCache["media"]?.let { media ->
                freezeMediaPosition(media)
                media.put("playing", !media.optBoolean("playing", false))
                media.put("positionAt", System.currentTimeMillis())
                notifyInfoTilesChanged("media")
            }
        }
        pendingVolumePrev.remove(btnId)?.let { (level, muted) ->
            infoCache["volume"]?.let { vol ->
                vol.put("level", level)
                vol.put("muted", muted)
                notifyInfoTilesChanged("volume")
            }
        }
    }

    private fun ackDrawable(ok: Boolean, radiusDp: Float): GradientDrawable {
        val density = context.resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * density
            if (ok) {
                // ★ 成功色はアプリ設定で変更可能（既定は緑 #1F9D55、不透明度は従来どおり約80%）
                val custom = try {
                    val hex = context.getSharedPreferences("paadesk_prefs", Context.MODE_PRIVATE)
                        .getString("ack_color", "#1F9D55") ?: "#1F9D55"
                    PaaUi.color(hex, 0x1F9D55)
                } catch (_: Exception) { 0x1F9D55 }
                setColor(Color.argb(0xCC, Color.red(custom), Color.green(custom), Color.blue(custom)))
            } else {
                setColor(0xCCB3261E.toInt())
            }
        }
    }

    private fun ackFlashEnabled(): Boolean {
        return try {
            context.getSharedPreferences("paadesk_prefs", Context.MODE_PRIVATE)
                .getBoolean("ack_flash_enabled", true)
        } catch (_: Exception) { true }
    }

    private fun vibrateEnabled(): Boolean = PaaUi.hapticMs(context, 15) > 0

    private fun vibrate(baseMs: Long) {
        val ms = PaaUi.hapticMs(context, baseMs)
        if (ms > 0) try { vibrator.vibrate(ms) } catch (_: Exception) {}
    }

    class InfoViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val container: LinearLayout = view.findViewById(R.id.infoTileContainer)
        val image: ImageView = view.findViewById(R.id.infoImage)
        val value: TextView = view.findViewById(R.id.infoValue)
        val unit: TextView = view.findViewById(R.id.infoUnit)
        val label: TextView = view.findViewById(R.id.infoLabel)
        val sub: TextView = view.findViewById(R.id.infoSub)
        val progress: ProgressBar = view.findViewById(R.id.infoProgress)
        val artwork: ImageView = view.findViewById(R.id.infoArtwork)
        val artworkDim: View = view.findViewById(R.id.infoArtworkDim)
        val badge: TextView = view.findViewById(R.id.infoBadge)
        // ★ ちらつき対策: 外観を適用済みか判定する署名と、表示中の画像
        var boundAppearance: String? = null
        var boundOrderKey: String? = null
        val spacers: MutableList<View> = mutableListOf()
        var boundImageStr: String? = null
        var boundArtworkKey: String? = null
        var artworkFadeStartAt: Long = 0L
        var lastLyricIndex: Int = Int.MIN_VALUE
        var lastTimerSec: Long = -1L
        /** adapter position（cellIndex ではない）。画像デコード完了時の照合もこれで統一。 */
        var boundPosition: Int = -1
        var progressLayoutListener: View.OnLayoutChangeListener? = null
        var downX: Float = 0f
        var downY: Float = 0f
        var touchMoved: Boolean = false
        var longFired: Boolean = false
        var pressHandler: Handler? = null
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        return if (viewType == VIEW_TYPE_INFO) {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_info_tile, parent, false)
            InfoViewHolder(v)
        } else {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_button, parent, false)
            CellViewHolder(v)
        }
    }

    override fun getItemCount(): Int = entries.size

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int,
                                   payloads: MutableList<Any>) {
        if (payloads.isNotEmpty()) {
            // ★ 高速化: payload 更新は必要な部分だけ差し替える（アイコン/背景を作り直さない）
            var handled = true
            for (payload in payloads) {
                when (payload) {
                    PAYLOAD_INFO -> if (holder is InfoViewHolder) bindInfoTile(holder, position)
                        else handled = false
                    PAYLOAD_ACK -> if (holder is CellViewHolder) applyAckBackground(holder, position)
                        else handled = false
                    PAYLOAD_BADGE -> if (holder is CellViewHolder) applyBadge(holder)
                        else handled = false
                    else -> handled = false
                }
            }
            if (handled) return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    private fun applyAckBackground(holder: CellViewHolder, position: Int) {
        val ackOk = ackStates[position]
        holder.container.background = if (ackOk != null) ackDrawable(ackOk, holder.boundCornerRadius)
            else holder.normalBackground
    }

    private fun applyBadge(holder: CellViewHolder) {
        val btnData = holder.boundBtnData ?: return
        val badgeAll = computeBadgeText(btnData, holder.boundBtnId)
        if (badgeAll.isNotEmpty()) {
            if (holder.badge.text.toString() != badgeAll) holder.badge.text = badgeAll
            holder.badge.visibility = View.VISIBLE
            holder.badge.setTextColor(PaaUi.color(PaaState.appearance.accent, Color.WHITE))
        } else {
            holder.badge.visibility = View.GONE
            holder.badge.text = ""
        }
    }

    private fun computeBadgeText(btnData: JSONObject, btnId: String): String {
        val actionObj = btnData.optJSONObject("action")
        val actionType = actionObj?.optString("type", "") ?: ""
        val badgeText = btnData.optString("badge", "")
        var toggleText = ""
        if (actionType == "toggle") {
            val key = actionObj?.optString("stateKey", btnId) ?: btnId
            toggleText = if (PaaState.toggleStates[key] == true) "ON" else "OFF"
        }
        var localText = ""
        if (actionType == "timer") {
            PaaLocalTiles.timers[btnId]?.let { st ->
                localText = if (st.finished) "終了" else fmtDuration(PaaLocalTiles.timerRemainingMs(st))
            }
        } else if (actionType == "counter") {
            localText = PaaLocalTiles.counterValue(context, btnId).toString()
        }
        return listOf(badgeText, toggleText, localText)
            .filter { it.isNotEmpty() }.joinToString(" ")
    }

    // 入場アニメ済みは cellIndex で覚える（span 変更で adapter position がずれても再演しない）
    private val animatedCells = mutableSetOf<Int>()
    private fun entranceAnim(holder: RecyclerView.ViewHolder, position: Int) {
        val v = holder.itemView
        // 前回バインドのアニメ残留を必ず消してから判定する
        v.animate().cancel()
        v.alpha = 1f
        v.translationY = 0f
        v.scaleX = 1f; v.scaleY = 1f
        if (!animatedCells.add(cellIndexForPosition(position))) return
        v.alpha = 0f
        v.translationY = 18f * context.resources.displayMetrics.density
        v.scaleX = 0.94f; v.scaleY = 0.94f
        v.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
            .setStartDelay((position % 12) * 28L)
            .setDuration(320)
            .setInterpolator(android.view.animation.DecelerateInterpolator(1.6f))
            .withEndAction {
                v.alpha = 1f; v.translationY = 0f; v.scaleX = 1f; v.scaleY = 1f
            }
            .start()
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        entranceAnim(holder, position)
        if (holder is InfoViewHolder) {
            bindInfoTile(holder, position)
            return
        }
        val cellHolder = holder as CellViewHolder
        val container = cellHolder.container
        val iconView = cellHolder.icon
        val labelView = cellHolder.label

        cellHolder.pressHandler?.removeCallbacksAndMessages(null)
        cellHolder.longFired = false
        cellHolder.touchMoved = false
        cellHolder.dispatched = false
        // boundPosition は adapter position（データ参照は cellIndex）
        cellHolder.boundPosition = position
        val cellIndex = cellIndexForPosition(position)
        val entry = entryForPosition(position)

        // リセット（アイコンは同一ボタン再バインド時に消さない＝再デコード/ちらつき防止）
        val keepIcon = cellHolder.boundBtnData != null &&
            cellIndex < buttons.length() && !buttons.isNull(cellIndex) &&
            buttons.optJSONObject(cellIndex)?.optString("icon", "")?.let { it.hashCode().toString() + ":" + it.length } == cellHolder.boundIconRef &&
            cellHolder.boundIconRef != null
        if (!keepIcon) {
            cellHolder.layoutListener?.let { iconView.removeOnLayoutChangeListener(it) }
            cellHolder.layoutListener = null
            iconView.setImageDrawable(null)
            cellHolder.boundIconRef = null
        }
        iconView.scaleType = ImageView.ScaleType.MATRIX
        iconView.imageMatrix = Matrix()
        iconView.visibility = View.GONE
        iconView.alpha = 1f
        labelView.text = ""
        cellHolder.badge.visibility = View.GONE
        cellHolder.badge.text = ""
        container.setOnTouchListener(null)
        cellHolder.itemView.setOnTouchListener(null)
        // 子View（container/icon/label/badge）がタッチを消費しないようにする。
        // 再バインドで前回の状態が残っていても itemView に届くように毎回落とす。
        disableDescendantTouch(cellHolder.itemView)
        container.background = null
        container.alpha = 1f
        container.tag = 1f
        container.elevation = 0f
        container.translationY = 0f
        container.scaleX = 1f
        container.scaleY = 1f
        iconView.clearColorFilter()
        // タイル間隔（appearance.tileGap の半分を各セルの余白に）
        val btnInsetDp = ((90 - pageBtnSize) / 3f).coerceIn(-6f, 16f)
        val gapPx = ((PaaState.appearance.tileGap / 2f + btnInsetDp) *
            context.resources.displayMetrics.density).toInt().coerceAtLeast(0)
        (cellHolder.itemView.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            if (lp.leftMargin != gapPx || lp.topMargin != gapPx ||
                lp.rightMargin != gapPx || lp.bottomMargin != gapPx) {
                lp.setMargins(gapPx, gapPx, gapPx, gapPx)
                cellHolder.itemView.layoutParams = lp
            }
        }

        if (cellIndex >= buttons.length() || buttons.isNull(cellIndex)) {
            resetEmptyCell(cellHolder)
            makeEmpty(container)
            return
        }
        val btnData: JSONObject? = buttons.optJSONObject(cellIndex)
        if (btnData == null || btnData.optString("id", "").isEmpty()) {
            resetEmptyCell(cellHolder)
            makeEmpty(container)
            return
        }

        // span は配置エントリのクランプ済み値で統一する（列末・行末で切る）
        (cellHolder.itemView as? SquareFrameLayout)?.let {
            it.spanX = entry?.spanX ?: 1
            it.spanY = entry?.spanY ?: 1
        }
        val btnId = btnData.optString("id")
        cellHolder.boundBtnId = btnId
        cellHolder.boundBtnData = btnData
        val label = btnData.optString("label", "")
        val iconStr = btnData.optString("icon", "")
        val actionObj = btnData.optJSONObject("action")
        val actionType = actionObj?.optString("type", "") ?: ""
        val iconScale = btnData.optDouble("iconScale", 1.0).toFloat() * (PaaState.appearance.iconScale / 100f)
        val iconX = btnData.optDouble("iconX", 0.0).toFloat()
        val iconY = btnData.optDouble("iconY", 0.0).toFloat()

        val ap = PaaState.appearance
        val bgColor = btnData.optString("bgColor", "#000000")
        val bgAlpha = btnData.optInt("bgAlpha", 20).coerceIn(0, 100)
        val bgColor2 = btnData.optString("bgColor2", "")
        val rawRadius = btnData.optDouble("cornerRadius", 14.0).toFloat()
        val cornerRadius = if (btnData.has("cornerRadius") && rawRadius != 14f) rawRadius
            else ap.tileRadius.toFloat()
        val borderW = btnData.optInt("borderWidth", -1)
        val borderColor = btnData.optString("borderColor", "")
        val gradAngle = btnData.optInt("gradAngle", 135)
        val normalBg = buildButtonBackground(bgColor, bgAlpha, cornerRadius, bgColor2,
            if (borderW >= 0) borderW else ap.tileBorderWidth,
            if (borderColor.isNotEmpty()) borderColor else ap.tileBorderColor, gradAngle)
        cellHolder.normalBackground = normalBg
        cellHolder.boundCornerRadius = cornerRadius
        container.background = normalBg
        val shadowDp = btnData.optInt("shadow", -1)
        container.elevation = (if (shadowDp >= 0) shadowDp else ap.tileShadow) *
            context.resources.displayMetrics.density
        // 個別opacityは全体と乗算せず置き換える（PCプレビューと同じ意味）
        container.alpha = tileAlpha(btnData)
        container.tag = container.alpha
        labelView.alpha = container.alpha
        cellHolder.badge.alpha = container.alpha
        // バッジ＋トグル状態
        applyBadge(cellHolder)
        val iconTint = btnData.optString("iconTint", "")
        if (iconTint.isNotEmpty()) {
            try { iconView.setColorFilter(PaaUi.color(iconTint, Color.WHITE)) } catch (_: Exception) {}
        }
        ackStates[position]?.let { ackOk ->
            container.background = ackDrawable(ackOk, cornerRadius)
        }

        labelView.text = label
        val labelColor = btnData.optString("labelColor", "")
        labelView.setTextColor(PaaUi.color(
            if (labelColor.isNotEmpty()) labelColor else btnData.optString("textColor", "#ffffff"),
            Color.WHITE))
        labelView.setTextSize(TypedValue.COMPLEX_UNIT_SP, labelSizeSp(btnData))
        labelView.typeface = PaaUi.typeface(ap.fontFamily, ap.labelWeight)
        val align = btnData.optString("labelAlign", "").ifEmpty { ap.labelAlign }
        labelView.gravity = if (align == "left") Gravity.START or Gravity.CENTER_VERTICAL else Gravity.CENTER
        (labelView.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.gravity = when (ap.labelPosition) {
                "top" -> Gravity.TOP or Gravity.CENTER_HORIZONTAL
                "center" -> Gravity.CENTER
                else -> Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            }
            labelView.layoutParams = lp
        }
        labelView.visibility = if (btnData.optBoolean("labelVisible", true)) View.VISIBLE else View.GONE

        cellHolder.lastBitmapW = 0
        cellHolder.lastBitmapH = 0
        cellHolder.lastScale = iconScale
        cellHolder.lastX = iconX
        cellHolder.lastY = iconY

        if (iconStr.isNotEmpty()) {
            if (keepIcon && iconView.drawable != null) {
                // 同一アイコン表示中: そのまま（再デコード・matrix 再計算なし）
                iconView.visibility = View.VISIBLE
                cellHolder.lastBitmapW = iconView.drawable.intrinsicWidth
                cellHolder.lastBitmapH = iconView.drawable.intrinsicHeight
            } else {
                val bmp = PaaImageCache.get(iconStr)
                if (bmp != null) {
                    showIconBitmap(cellHolder, bmp, iconScale, iconX, iconY)
                    cellHolder.boundIconRef = iconStr.hashCode().toString() + ":" + iconStr.length
                } else if (iconStr.startsWith("http")) {
                    iconView.visibility = View.VISIBLE
                    loadIconFallback(iconStr, cellHolder, iconScale, iconX, iconY)
                    cellHolder.boundIconRef = iconStr.hashCode().toString() + ":" + iconStr.length
                } else {
                    // ★ 高速化: ミス時は裏でデコードし、完了したらそのタイルだけ差し替える
                    iconView.visibility = View.VISIBLE
                    cellHolder.boundIconRef = iconStr.hashCode().toString() + ":" + iconStr.length
                    PaaImageCache.getAsync(iconStr) { decoded ->
                        if (decoded != null && cellHolder.boundIconRef == iconStr.hashCode().toString() + ":" + iconStr.length) {
                            showIconBitmap(cellHolder, decoded, iconScale, iconX, iconY)
                        }
                    }
                }
            }
        } else {
            iconView.visibility = View.GONE
            cellHolder.boundIconRef = null
        }

        val longActionObj = btnData.optJSONObject("longAction")
        val hasLongAction = longActionObj != null && longActionObj.optString("type", "").isNotEmpty()
        // ★ 送信は「離した瞬間」。DOWN では見た目と触覚のフィードバックだけ即時に出す。
        //   スワイプ対策: ページ送りは親（ViewPager2）が横取りして ACTION_CANCEL が来る＋
        //   自前でも移動量を見てキャンセルするので、スワイプ中に触れたボタンは送信されない。
        //   クリック判定にダブルタップ待ち等の余計な遅延は入れない。
        val touchSlopPx = android.view.ViewConfiguration.get(context).scaledTouchSlop * 2
        cellHolder.itemView.setOnTouchListener { _, event ->
            val v = container
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    cellHolder.downX = event.x
                    cellHolder.downY = event.y
                    cellHolder.touchMoved = false
                    cellHolder.longFired = false
                    cellHolder.dispatched = false
                    applyPressVisual(v, true)
                    vibrate(12)
                    if (hasLongAction) {
                        // 長押しが設定されているボタンは、長押し判定（500ms）まで短押しを保留する
                        if (cellHolder.pressHandler == null) cellHolder.pressHandler = Handler(Looper.getMainLooper())
                        val handlerRef = cellHolder.pressHandler
                        handlerRef?.removeCallbacksAndMessages(null)
                        handlerRef?.postDelayed({
                            if (!cellHolder.touchMoved) {
                                cellHolder.longFired = true
                                cellHolder.dispatched = true
                                vibrate(45)
                                dispatchPress(btnData, btnId, true, position)
                            }
                        }, 500)
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!cellHolder.touchMoved) {
                        val dx = event.x - cellHolder.downX
                        val dy = event.y - cellHolder.downY
                        if (dx * dx + dy * dy > touchSlopPx * touchSlopPx) {
                            // スワイプとみなす: 送信予約を取り消し、見た目も戻す
                            cellHolder.touchMoved = true
                            cellHolder.pressHandler?.removeCallbacksAndMessages(null)
                            applyPressVisual(v, false)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    applyPressVisual(v, false)
                    cellHolder.pressHandler?.removeCallbacksAndMessages(null)
                    if (!cellHolder.touchMoved && !cellHolder.longFired && !cellHolder.dispatched) {
                        if (actionType.isEmpty()) {
                            Log.w(TAG, "アクション未設定: $btnId")
                            onDebug("未設定: $btnId")
                        } else {
                            // 離した瞬間に遅延なく送信（触覚は DOWN で済み）
                            cellHolder.dispatched = true
                            dispatchPress(btnData, btnId, false, position)
                        }
                    }
                    cellHolder.longFired = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    // ページ送りスワイプで親に横取りされた場合: 送信しない
                    applyPressVisual(v, false)
                    cellHolder.pressHandler?.removeCallbacksAndMessages(null)
                    cellHolder.longFired = false
                    true
                }
                else -> false
            }
        }
    }

    private fun showIconBitmap(cellHolder: CellViewHolder, bmp: android.graphics.Bitmap,
                               iconScale: Float, iconX: Float, iconY: Float) {
        val iconView = cellHolder.icon
        iconView.visibility = View.VISIBLE
        iconView.setImageBitmap(bmp)
        cellHolder.lastBitmapW = bmp.width
        cellHolder.lastBitmapH = bmp.height
        applyMatrix(cellHolder, bmp.width, bmp.height, iconScale, iconX, iconY)
        if (cellHolder.layoutListener == null) {
            val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                if (cellHolder.lastBitmapW > 0 && cellHolder.lastBitmapH > 0) {
                    applyMatrix(cellHolder, cellHolder.lastBitmapW, cellHolder.lastBitmapH,
                        cellHolder.lastScale, cellHolder.lastX, cellHolder.lastY)
                }
            }
            cellHolder.layoutListener = listener
            iconView.addOnLayoutChangeListener(listener)
        }
    }

    private fun applyPressVisual(v: View, down: Boolean) {
        val ap = PaaState.appearance
        val strength = PaaUi.prefs(context).getInt("press_anim_strength", 50).coerceIn(0, 100) / 100f
        if (!down) {
            val restAlpha = (v.tag as? Float) ?: (ap.tileOpacity / 100f)
            v.animate().scaleX(1f).scaleY(1f).translationY(0f).alpha(restAlpha)
                .setDuration(90).start()
            return
        }
        // ★ DOWN はアニメーションの到達を待たず、その場で即座に沈める
        v.animate().cancel()
        when (ap.pressStyle) {
            "none" -> {}
            "glow" -> v.alpha = ((v.tag as? Float) ?: (ap.tileOpacity / 100f)) * 0.75f
            "sink" -> {
                val sc = 1f - (100 - ap.pressScale) / 100f * 0.5f * (0.4f + strength)
                v.scaleX = sc; v.scaleY = sc
                v.translationY = 3f * context.resources.displayMetrics.density * (0.4f + strength)
            }
            else -> { // scale
                val sc = (1f - (100 - ap.pressScale) / 100f * (0.4f + strength * 1.2f))
                    .coerceIn(0.8f, 1f)
                v.scaleX = sc; v.scaleY = sc
            }
        }
    }

    /** 危険確認・ローカル処理（timer/counter）・楽観的表示更新を通してから press を送る。 */
    private fun dispatchPress(btnData: JSONObject, btnId: String, long: Boolean, position: Int) {
        val action = if (long) btnData.optJSONObject("longAction") else btnData.optJSONObject("action")
        val type = action?.optString("type", "") ?: ""
        // ローカル処理は確認の有無に関わらず先に反映（timer/counter は危険でない）
        if (type == "timer") {
            startLocalTimer(btnId, action)
            notifyVisible(position, PAYLOAD_BADGE)
        }
        if (type == "counter") {
            applyCounter(btnId, action)
            notifyVisible(position, PAYLOAD_BADGE)
        }
        val send = {
            // ★ 楽観的表示: ack を待たずにフラッシュ/トグル/メディア/音量を先に反映する。
            //   ack 失敗時は flashAck が赤表示＋巻き戻しを行う。
            optimisticFlash(position)
            applyOptimisticAction(btnId, action)
            sendPress(btnId, long)
        }
        if (PaaUi.isDangerous(action) && PaaUi.confirmDangerousEnabled(context)) {
            val handler = PaaState.confirmHandler
            if (handler != null) handler(PaaUi.dangerousLabel(action), send) else send()
        } else send()
    }

    /**
     * playing を反転する前に現在補間位置を positionSec へ書き戻し、
     * 受信基準時刻を now にする（反転直後に位置が跳ぶのを防ぐ）。
     */
    private fun freezeMediaPosition(media: JSONObject) {
        val cur = PaaMedia.positionSec(media, mediaReceivedAt)
        if (cur >= 0) media.put("positionSec", cur)
        mediaReceivedAt = SystemClock.elapsedRealtime()
    }

    /** media/volume/toggle の表示を ack 前に先行更新する。 */
    private fun applyOptimisticAction(btnId: String, action: JSONObject?) {
        if (action == null) return
        when (action.optString("type", "")) {
            "toggle" -> {
                val key = action.optString("stateKey", btnId)
                if (!pendingTogglePrev.containsKey(btnId)) {
                    pendingTogglePrev[btnId] = PaaState.toggleStates[key]
                }
                PaaState.toggleStates[key] = !(PaaState.toggleStates[key] ?: false)
                for (pos in positionsById[btnId].orEmpty()) notifyVisible(pos, PAYLOAD_BADGE)
            }
            "media" -> {
                val media = infoCache["media"] ?: return
                if (!media.optBoolean("available", false)) return
                when (action.optString("mode", "playpause")) {
                    "playpause" -> {
                        freezeMediaPosition(media)
                        media.put("playing", !media.optBoolean("playing", false))
                        media.put("positionAt", System.currentTimeMillis())
                        pendingMediaFlip.add(btnId)
                        notifyInfoTilesChanged("media")
                    }
                    "stop" -> {
                        freezeMediaPosition(media)
                        media.put("playing", false)
                        media.put("positionAt", System.currentTimeMillis())
                        notifyInfoTilesChanged("media")
                    }
                    "next", "prev" -> {
                        freezeMediaPosition(media)
                        media.put("playing", true)
                        media.put("positionAt", System.currentTimeMillis())
                        notifyInfoTilesChanged("media")
                    }
                    "seekBy" -> {
                        val cur = PaaMedia.positionSec(media, mediaReceivedAt)
                        if (cur >= 0) {
                            val dur = media.optDouble("durationSec", -1.0)
                            var target = cur + action.optDouble("value", 0.0)
                            if (target < 0) target = 0.0
                            if (dur > 0 && target > dur) target = dur
                            media.put("positionSec", target)
                            media.put("positionAt", System.currentTimeMillis())
                            mediaReceivedAt = SystemClock.elapsedRealtime()
                        }
                    }
                }
            }
            "volume" -> {
                val vol = infoCache["volume"] ?: return
                val level = vol.optInt("level", -1)
                if (level < 0 && action.optString("mode", "") != "set") return
                if (!pendingVolumePrev.containsKey(btnId)) {
                    pendingVolumePrev[btnId] = level to vol.optBoolean("muted", false)
                }
                when (action.optString("mode", "")) {
                    "up" -> vol.put("level", (level + 2).coerceIn(0, 100))
                    "down" -> vol.put("level", (level - 2).coerceIn(0, 100))
                    "set" -> vol.put("level", action.optInt("value", level).coerceIn(0, 100))
                    "mute" -> vol.put("muted", true)
                    "unmute" -> vol.put("muted", false)
                    "toggleMute" -> vol.put("muted", !vol.optBoolean("muted", false))
                    else -> return
                }
                notifyInfoTilesChanged("volume")
            }
        }
    }

    private fun startLocalTimer(key: String, action: JSONObject?) {
        val minutes = action?.optDouble("minutes", 5.0) ?: 5.0
        val st = PaaLocalTiles.timers.getOrPut(key) { PaaLocalTiles.TimerState() }
        st.label = action?.optString("label", "") ?: ""
        st.remainingMs = (minutes * 60_000).toLong().coerceAtLeast(1000L)
        st.endAtElapsed = SystemClock.elapsedRealtime() + st.remainingMs
        st.running = true
        st.finished = false
        Toast.makeText(context, "タイマー開始: ${fmtDuration(st.remainingMs)}", Toast.LENGTH_SHORT).show()
    }

    private fun applyCounter(key: String, action: JSONObject?) {
        val op = action?.optString("op", "inc") ?: "inc"
        val cur = PaaLocalTiles.counterValue(context, key)
        PaaLocalTiles.counterSet(context, key, if (op == "reset") 0 else cur + 1)
    }

    private fun checkTimersFinished() {
        for ((key, st) in PaaLocalTiles.timers) {
            if (st.running && PaaLocalTiles.timerRemainingMs(st) <= 0L) {
                st.running = false
                st.remainingMs = 0L
                st.finished = true
                vibrate(400)
                Toast.makeText(context,
                    if (st.label.isNotEmpty()) "タイマー終了: ${st.label}" else "タイマー終了",
                    Toast.LENGTH_LONG).show()
                notifyInfoTilesChanged("timer")
            }
        }
    }

    private fun fmtDuration(ms: Long): String {
        val sec = ((ms + 999) / 1000).coerceAtLeast(0)
        return if (sec >= 3600) "%d:%02d:%02d".format(sec / 3600, (sec % 3600) / 60, sec % 60)
        else "%d:%02d".format(sec / 60, sec % 60)
    }

    /**
     * 進捗バーの太さ・横幅%。横幅%は itemView の実幅で計算し、
     * 実幅が未確定（0）の間は MATCH_PARENT の仮置きにして確定後に直す。
     */
    private fun applyProgressWidth(holder: InfoViewHolder) {
        val ap = PaaState.appearance
        val lp = holder.progress.layoutParams as? LinearLayout.LayoutParams ?: return
        lp.height = (ap.progressHeight * context.resources.displayMetrics.density).toInt()
            .coerceAtLeast(1)
        lp.width = when {
            ap.progressWidth >= 100 -> LinearLayout.LayoutParams.MATCH_PARENT
            holder.itemView.width > 0 ->
                (holder.itemView.width * ap.progressWidth / 100).coerceAtLeast(1)
            else -> LinearLayout.LayoutParams.MATCH_PARENT
        }
        lp.gravity = Gravity.CENTER_HORIZONTAL
        holder.progress.layoutParams = lp
    }

    /** 実幅の確定・変化（回転/span変更）でバー幅を再計算する。リスナーは1回だけ登録。 */
    private fun ensureProgressWidthListener(holder: InfoViewHolder) {
        if (holder.progressLayoutListener != null) return
        val listener = View.OnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft && right - left > 0) {
                applyProgressWidth(holder)
            }
        }
        holder.progressLayoutListener = listener
        holder.itemView.addOnLayoutChangeListener(listener)
    }

    /** 空の行（単位/ラベル/サブ）を詰めて 1×1 でも縦に溢れにくくする。 */
    private fun collapseEmptyRows(holder: InfoViewHolder, btnData: JSONObject) {
        holder.unit.visibility =
            if (holder.unit.text.isNullOrEmpty()) View.GONE else View.VISIBLE
        val labelVis = if (btnData.optBoolean("labelVisible", true) &&
            !holder.label.text.isNullOrEmpty()) View.VISIBLE else View.GONE
        holder.label.visibility = labelVis
        holder.sub.visibility =
            if (holder.sub.text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    // ============================================================
    // 情報タイルバインド
    // ============================================================
    private fun bindInfoTile(holder: InfoViewHolder, position: Int) {
        // boundPosition は adapter position（データ参照は cellIndex）
        holder.boundPosition = position
        val cellIndex = cellIndexForPosition(position)
        val entry = entryForPosition(position)
        // 歌詞フェードの残留を消す（tick 側で改めて開始する）
        holder.value.animate().cancel(); holder.value.alpha = 1f
        holder.sub.animate().cancel(); holder.sub.alpha = 1f
        // 再バインド時: 前回タイルのタッチリスナーが残らないよう先に外す
        // （空セル/不正データで早期returnしても旧タイルが反応しないため）
        holder.pressHandler?.removeCallbacksAndMessages(null)
        holder.longFired = false
        holder.touchMoved = false
        holder.itemView.setOnTouchListener(null)
        // 子View全部をタッチ非消費にし、タッチは itemView で受ける
        disableDescendantTouch(holder.itemView)
        val container = holder.container
        val imageView = holder.image
        val valueView = holder.value
        val unitView = holder.unit
        val labelView = holder.label
        val subView = holder.sub
        val progressBar = holder.progress

        if (cellIndex >= buttons.length() || buttons.isNull(cellIndex)) {
            resetEmptyInfo(holder)
            return
        }
        val btnData = buttons.optJSONObject(cellIndex) ?: run {
            resetEmptyInfo(holder)
            return
        }
        if (btnData.optString("tileType", "button") != "info") {
            resetEmptyInfo(holder)
            return
        }
        container.visibility = View.VISIBLE
        // span は配置エントリのクランプ済み値で統一する（列末・行末で切る）
        (holder.itemView as? SquareFrameLayout)?.let {
            it.spanX = entry?.spanX ?: 1
            it.spanY = entry?.spanY ?: 1
        }

        val ap = PaaState.appearance
        val source = btnData.optString("infoSource", "cpu")
        val label = btnData.optString("infoLabel", source.uppercase())
        val format = btnData.optString("infoFormat", "percent")
        val fontSize = btnData.optInt("infoFontSize", 18).coerceIn(8, 40)
        val imageStr = btnData.optString("infoImage", "")
        val bgColor = btnData.optString("bgColor", "#000000")
        val bgAlpha = btnData.optInt("bgAlpha", 60).coerceIn(0, 100)
        val rawInfoRadius = btnData.optDouble("cornerRadius", 14.0).toFloat()
        val infoRadius = if (btnData.has("cornerRadius") && rawInfoRadius != 14f) rawInfoRadius
            else ap.tileRadius.toFloat()
        val textColorStr = btnData.optString("textColor", "#7C9CFF")
        val labelColorStr = btnData.optString("labelColor", "").ifEmpty { textColorStr }
        // タイル間隔
        val btnInsetDp = ((90 - pageBtnSize) / 3f).coerceIn(-6f, 16f)
        val gapPx = ((ap.tileGap / 2f + btnInsetDp) *
            context.resources.displayMetrics.density).toInt().coerceAtLeast(0)
        (holder.itemView.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            if (lp.leftMargin != gapPx) {
                lp.setMargins(gapPx, gapPx, gapPx, gapPx)
                holder.itemView.layoutParams = lp
            }
        }
        val shadowDp = btnData.optInt("shadow", -1)
        container.elevation = (if (shadowDp >= 0) shadowDp else ap.tileShadow) *
            context.resources.displayMetrics.density
        // 個別opacityは全体と乗算せず置き換える（PCプレビューと同じ意味）。
        // tag は押下ビジュアル終了時の alpha 復帰先（情報タイルでも必須）。
        container.alpha = tileAlpha(btnData)
        container.tag = container.alpha
        holder.badge.alpha = container.alpha

        // ★ ちらつき対策: 背景・文字色・文字サイズ等の「外観」は、変わった時だけ適用する。
        //   前は更新のたびに背景を作り直し・全テキストを "--" にリセットしていたため、
        //   関係ないタイルまで含めて画面全体が点滅していた。
        val appearanceKey = "$bgColor|$bgAlpha|$labelColorStr|${btnData.optInt("labelSize",0)}|${btnData.optDouble("labelFontSize",10.0)}|${btnData.optString("labelAlign","")}|${btnData.optBoolean("labelVisible",true)}|${btnData.optString("badge","")}|${btnData.optString("iconTint","")}|${btnData.optDouble("iconScale",1.0)}|${btnData.optString("bgColor2","")}|${btnData.optInt("gradAngle",135)}|$infoRadius|$textColorStr|$fontSize|$source|$label|$format|$ap|${btnData.optString("borderColor","")}|${btnData.optInt("borderWidth",-1)}|${btnData.optInt("shadow",-1)}|${if (btnData.has("opacity") && !btnData.isNull("opacity")) btnData.optInt("opacity",-1) else -1}|${PaaState.layoutBool("opacityV2", false)}|${entry?.spanX ?: 1}x${entry?.spanY ?: 1}|${btnData.optString("infoVAlign","center")}|${btnData.optString("mediaTitlePos","top")}|${btnData.optString("mediaLyricsPos","bottom")}|${btnData.optDouble("iconX",0.0)}|${btnData.optDouble("iconY",0.0)}|$imageStr|${btnData.optBoolean("mediaArtwork",true)}|${btnData.optBoolean("mediaLyrics",true)}"
        if (holder.boundAppearance != appearanceKey) {
            holder.boundAppearance = appearanceKey
            val borderW = btnData.optInt("borderWidth", -1)
            container.background = buildInfoBackground(bgColor, bgAlpha, infoRadius,
                if (borderW >= 0) borderW else ap.tileBorderWidth,
                btnData.optString("borderColor", "").ifEmpty { ap.tileBorderColor },
                btnData.optString("bgColor2", ""), btnData.optInt("gradAngle", 135))
            valueView.typeface = PaaUi.typeface(ap.fontFamily, 800)
            labelView.typeface = PaaUi.typeface(ap.fontFamily, ap.labelWeight)
            subView.typeface = PaaUi.typeface(ap.fontFamily, ap.labelWeight)
            valueView.setTextColor(PaaUi.color(textColorStr, Color.rgb(124, 156, 255)))
            unitView.setTextColor(PaaUi.color(labelColorStr, Color.GRAY))
            labelView.setTextColor(PaaUi.color(labelColorStr, Color.GRAY))
            subView.setTextColor(PaaUi.color(labelColorStr, Color.GRAY))
            valueView.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSize.toFloat())
            unitView.setTextSize(TypedValue.COMPLEX_UNIT_SP, (fontSize * 0.55f))
            val lblSp = labelSizeSp(btnData)
            labelView.setTextSize(TypedValue.COMPLEX_UNIT_SP, lblSp)
            subView.setTextSize(TypedValue.COMPLEX_UNIT_SP, (lblSp * 0.9f))
            labelView.text = label
            labelView.visibility = if (btnData.optBoolean("labelVisible", true))
                View.VISIBLE else View.GONE
            val alignLeft = btnData.optString("labelAlign", "").ifEmpty { ap.labelAlign } == "left"
            val grav = if (alignLeft) Gravity.START else Gravity.CENTER
            valueView.gravity = grav; labelView.gravity = grav; subView.gravity = grav
            // 情報タイルの縦位置はボタン個別設定（既定=中央）。全体のラベル位置には引っ張られない。
            val vAlign = btnData.optString("infoVAlign", "center")
            container.gravity = when (vAlign) {
                "top" -> Gravity.TOP or (if (alignLeft) Gravity.START else Gravity.CENTER_HORIZONTAL)
                "bottom" -> Gravity.BOTTOM or (if (alignLeft) Gravity.START else Gravity.CENTER_HORIZONTAL)
                else -> Gravity.CENTER
            }
            // 歌詞の行数でタイトルが動かないよう、表示行数を固定して高さを予約する
            val srcNow = btnData.optString("infoSource", "")
            // タイトルは1行マーキー固定、歌詞側(sub)だけ2行分予約してタイトルを動かさない
            valueView.minLines = 1
            valueView.maxLines = if (srcNow == "lyrics") 2 else 1
            subView.minLines = if (srcNow == "media" || srcNow == "lyrics") 2 else 1
            labelView.minLines = 1
            // タイトル位置・歌詞位置（上/中央/下）: 余白スペーサーの重みで
            // 実際にその位置へ置く（並び順だけでは「中央」が無意味だった）。
            // container.tag は不透明度の復帰先なので、順序キーは holder 側に持つ。
            val titlePos = btnData.optString("mediaTitlePos", "top")
            val lyricsPos = btnData.optString("mediaLyricsPos", "bottom")
            val orderKey = "$srcNow/$titlePos/$lyricsPos"
            if (holder.boundOrderKey != orderKey) {
                holder.boundOrderKey = orderKey
                while (holder.spacers.size < 3) holder.spacers.add(View(context))
                fun spacer(i: Int, weight: Float): View {
                    val sp = holder.spacers[i]
                    sp.layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, 0, weight)
                    sp.visibility = if (weight > 0f) View.VISIBLE else View.GONE
                    return sp
                }
                fun frac(p: String): Float = when (p) {
                    "top" -> 0f
                    "bottom" -> 1f
                    else -> 0.5f
                }
                container.removeAllViews()
                container.addView(holder.image)
                if (srcNow == "media" || srcNow == "lyrics") {
                    val titleF = frac(titlePos)
                    val lyricsF = frac(lyricsPos)
                    if (titleF <= lyricsF) {
                        container.addView(spacer(0, titleF))
                        container.addView(valueView)
                        container.addView(unitView)
                        container.addView(labelView)
                        container.addView(spacer(1, lyricsF - titleF))
                        container.addView(subView)
                        container.addView(spacer(2, 1f - lyricsF))
                    } else {
                        container.addView(spacer(0, lyricsF))
                        container.addView(subView)
                        container.addView(spacer(1, titleF - lyricsF))
                        container.addView(valueView)
                        container.addView(unitView)
                        container.addView(labelView)
                        container.addView(spacer(2, 1f - titleF))
                    }
                } else {
                    // 他ソースへ再利用された時も通常順に戻す
                    container.addView(valueView)
                    container.addView(unitView)
                    container.addView(labelView)
                    container.addView(subView)
                }
                container.addView(progressBar)
            }
            val badgeText = btnData.optString("badge", "")
            holder.badge.text = badgeText
            holder.badge.setTextColor(PaaUi.color(ap.accent, Color.WHITE))
            holder.badge.visibility = if (badgeText.isNotEmpty()) View.VISIBLE else View.GONE
            progressBar.progressTintList = android.content.res.ColorStateList.valueOf(
                PaaUi.color(ap.accent, Color.rgb(124, 156, 255)))
            // バーの縦（太さ）・横（幅%）は全体設定で調整できる。
            // 横幅%は実幅が確定してから計算する（初回 width=0 で固定しない）。
            applyProgressWidth(holder)
            // 歌詞・曲名が枠からはみ出て隠れないよう、折り返し＋内側余白
            subView.maxLines = 2
            subView.ellipsize = android.text.TextUtils.TruncateAt.END
            (subView.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.width = LinearLayout.LayoutParams.MATCH_PARENT
                subView.layoutParams = lp
            }
            container.setPadding(
                (6 * context.resources.displayMetrics.density).toInt(),
                (4 * context.resources.displayMetrics.density).toInt(),
                (6 * context.resources.displayMetrics.density).toInt(),
                (4 * context.resources.displayMetrics.density).toInt())
            container.clipChildren = true
            container.clipToPadding = true
            val tint = btnData.optString("iconTint", "")
            if (tint.isNotEmpty()) {
                try { holder.image.setColorFilter(PaaUi.color(tint, Color.WHITE)) } catch (_: Exception) {}
            } else holder.image.clearColorFilter()
            val imgScale = btnData.optDouble("iconScale", 1.0).toFloat() * (ap.iconScale / 100f)
            holder.image.scaleX = imgScale; holder.image.scaleY = imgScale
            holder.image.translationX = btnData.optDouble("iconX", 0.0).toFloat() *
                context.resources.displayMetrics.density
            holder.image.translationY = btnData.optDouble("iconY", 0.0).toFloat() *
                context.resources.displayMetrics.density
            container.setOnClickListener(null)
            container.isClickable = false
            // プログレスバーは外観が変わった時だけ初期状態に戻す
            // （更新のたびに表示/非表示が切り替わると文字が上下してちらつくため）
            progressBar.visibility = View.GONE
            progressBar.progress = 0
            // ★ メディアタイル: 長い曲名は「…」で切らず、マーキー（横スクロール）で流す。
            //   一定間隔でスクロール→停止→繰り返し（Android標準マーキー）。
            //   それ以外のタイルは従来どおり末尾「…」。
            val valueLp = valueView.layoutParams as LinearLayout.LayoutParams
            if (source == "lyrics") {
                // 歌詞現在行は最大2行・折り返し・末尾省略（マーキーでははみ出す）
                valueView.ellipsize = android.text.TextUtils.TruncateAt.END
                valueView.setSingleLine(false)
                valueView.maxLines = 2
                valueView.isSelected = false
                valueLp.width = LinearLayout.LayoutParams.MATCH_PARENT
            } else if (source == "media") {
                valueView.ellipsize = android.text.TextUtils.TruncateAt.MARQUEE
                valueView.marqueeRepeatLimit = -1
                valueView.setSingleLine(true)
                valueView.maxLines = 1
                valueView.isSelected = true
                valueLp.width = LinearLayout.LayoutParams.MATCH_PARENT
            } else {
                valueView.ellipsize = android.text.TextUtils.TruncateAt.END
                valueView.setSingleLine(true)
                valueView.maxLines = 1
                valueView.isSelected = false
                valueLp.width = LinearLayout.LayoutParams.WRAP_CONTENT
            }
            valueView.layoutParams = valueLp
            valueView.gravity = android.view.Gravity.CENTER
        }

        ensureProgressWidthListener(holder)
        if (holder.itemView.width <= 0) {
            val posSnapshot = position
            holder.itemView.post {
                if (holder.boundPosition == posSnapshot) applyProgressWidth(holder)
            }
        }

        // ★ 情報タイルは長押しで操作する（短いクリックでは何もしない）。
        //   長押し: longAction 設定があればそれを実行。無ければメディア/歌詞は
        //   操作ポップアップ、タイマー/カウンターはリセット。
        //   タイマー開始/停止とカウンター+1 だけはタップでも動く（そのタイルの主操作のため）。
        val btnId = btnData.optString("id", "info$cellIndex")
        val longObj = btnData.optJSONObject("longAction")
        val hasLong = longObj != null && longObj.optString("type", "").isNotEmpty()
        // ★ container は絶対に clickable にしない。match_parent の子が DOWN を
        //   消費すると親 itemView の OnTouchListener に届かずタップ/長押しが死ぬ。
        container.setOnClickListener(null)
        container.setOnLongClickListener(null)
        container.isClickable = false
        container.isLongClickable = false
        container.isFocusable = false
        container.isFocusableInTouchMode = false
        val slopPx = android.view.ViewConfiguration.get(context).scaledTouchSlop * 2
        holder.itemView.setOnTouchListener { _, event ->
            val v = container
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    holder.downX = event.x; holder.downY = event.y
                    holder.touchMoved = false; holder.longFired = false
                    applyPressVisual(v, true)
                    vibrate(12)
                    if (holder.pressHandler == null) holder.pressHandler = Handler(Looper.getMainLooper())
                    val h = holder.pressHandler
                    h?.removeCallbacksAndMessages(null)
                    h?.postDelayed({
                        if (!holder.touchMoved) {
                            holder.longFired = true
                            vibrate(45)
                            when {
                                hasLong -> dispatchPress(btnData, btnId, true, position)
                                source == "media" || source == "lyrics" -> onMediaClick()
                                source == "timer" -> {
                                    PaaLocalTiles.timers.remove(btnData.optString("id", "timer$cellIndex"))
                                    try { notifyItemChanged(position, PAYLOAD_INFO) } catch (_: Exception) {}
                                }
                                source == "counter" -> {
                                    val key = btnData.optString("id", "counter$cellIndex")
                                    PaaLocalTiles.counterSet(context, key, 0)
                                    try { notifyItemChanged(position, PAYLOAD_INFO) } catch (_: Exception) {}
                                }
                                else -> {}
                            }
                        }
                    }, 500)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!holder.touchMoved) {
                        val dx = event.x - holder.downX
                        val dy = event.y - holder.downY
                        if (dx * dx + dy * dy > slopPx * slopPx) {
                            holder.touchMoved = true
                            holder.pressHandler?.removeCallbacksAndMessages(null)
                            applyPressVisual(v, false)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    applyPressVisual(v, false)
                    holder.pressHandler?.removeCallbacksAndMessages(null)
                    if (!holder.touchMoved && !holder.longFired) {
                        when (source) {
                            "timer" -> {
                                toggleLocalTimer(btnData, cellIndex); vibrate(15)
                                try { notifyItemChanged(position, PAYLOAD_INFO) } catch (_: Exception) {}
                            }
                            "counter" -> {
                                val key = btnData.optString("id", "counter$cellIndex")
                                PaaLocalTiles.counterSet(context, key,
                                    PaaLocalTiles.counterValue(context, key) + 1)
                                vibrate(15)
                                try { notifyItemChanged(position, PAYLOAD_INFO) } catch (_: Exception) {}
                            }
                            "media", "lyrics" -> onMediaClick() // タップで操作ポップアップ
                            else -> {} // その他の情報タイルの短いクリックでは何もしない
                        }
                    }
                    holder.longFired = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    applyPressVisual(v, false)
                    holder.pressHandler?.removeCallbacksAndMessages(null)
                    holder.longFired = false
                    true
                }
                else -> false
            }
        }

        // ★ 画像モード（画像が変わった時だけ差し替える。デコードは裏スレッド）
        val bmp = if (imageStr.isNotEmpty()) PaaImageCache.get(imageStr) else null
        if (imageStr.isNotEmpty() && bmp == null && holder.boundImageStr != imageStr) {
            val posSnapshot = position
            PaaImageCache.getAsync(imageStr) { decoded ->
                if (decoded != null && holder.boundPosition == posSnapshot) {
                    try { notifyItemChanged(posSnapshot, PAYLOAD_INFO) } catch (_: Exception) {}
                }
            }
        }
        if (bmp != null) {
            holder.artwork.visibility = View.GONE
            holder.artworkDim.visibility = View.GONE
            if (holder.boundImageStr != imageStr) {
                holder.boundImageStr = imageStr
                imageView.setImageBitmap(bmp)
            }
            if (imageView.visibility != View.VISIBLE) imageView.visibility = View.VISIBLE
            if (valueView.visibility != View.GONE) valueView.visibility = View.GONE
            if (unitView.visibility != View.GONE) unitView.visibility = View.GONE
            if (labelView.visibility != View.GONE) labelView.visibility = View.GONE
            if (subView.visibility != View.GONE) subView.visibility = View.GONE
            if (progressBar.visibility != View.GONE) progressBar.visibility = View.GONE
            return
        }
        // テキストモードへ戻す（画像表示中だった場合のみ後片付け）
        if (holder.boundImageStr != null) {
            holder.boundImageStr = null
            imageView.setImageDrawable(null)
        }
        if (imageView.visibility != View.GONE) imageView.visibility = View.GONE
        if (valueView.visibility != View.VISIBLE) valueView.visibility = View.VISIBLE
        if (unitView.visibility != View.VISIBLE) unitView.visibility = View.VISIBLE
        // ラベル表示OFFを尊重する（無条件に VISIBLE へ戻さない）
        val labelVis = if (btnData.optBoolean("labelVisible", true)) View.VISIBLE else View.GONE
        if (labelView.visibility != labelVis) labelView.visibility = labelVis
        if (subView.visibility != View.VISIBLE) subView.visibility = View.VISIBLE
        // ※ プログレスバーはレンダラが毎回「出す/出さない」を確定させる。
        //   ここで無条件に隠すと、出すタイルでは更新のたびに表示がトグルしてちらつく。

        // アルバムアート背景（media / lyrics タイル）
        updateArtworkBackground(holder, btnData, source)

        // ローカルタイルは PC データ不要（フォールバックIDは cellIndex 基準）
        if (source == "timer") {
            renderTimer(holder, btnData, cellIndex); collapseEmptyRows(holder, btnData); return
        }
        if (source == "counter") {
            renderCounter(holder, btnData, cellIndex); collapseEmptyRows(holder, btnData); return
        }

        val btnIdForInfo = btnData.optString("id", "")
        var data = infoCache["$source:$btnIdForInfo"] ?: infoCache[source]
        // api/process がボタン別オブジェクトで来た場合に備える
        if (data != null && (source == "api" || source == "process")) {
            val byBtn = data.optJSONObject("byButton") ?: data.optJSONObject("items")
            if (byBtn != null) data = byBtn.optJSONObject(btnIdForInfo) ?: data
        }
        if (source == "lyrics") data = infoCache["media"]
        if (data == null) {
            if (valueView.text.toString() != "--") valueView.text = "--"
            if (unitView.text.toString() != "") unitView.text = ""
            if (subView.text.toString() != "待機中") subView.text = "待機中"
            progressBar.visibility = View.GONE
            collapseEmptyRows(holder, btnData)
            return
        }

        if (source != "media" && source != "lyrics" && source != "timer") progressBar.max = 100
        when (source) {
            "cpu" -> renderCpu(valueView, unitView, subView, progressBar, data, format)
            "cpu_temp" -> renderCpuTemp(valueView, unitView, subView, progressBar, data, format)
            "mem" -> renderMem(valueView, unitView, subView, progressBar, data, format)
            "disk" -> renderDisk(valueView, unitView, subView, progressBar, data, format)
            "net" -> renderNet(valueView, unitView, subView, data, format)
            "obs" -> renderObs(valueView, unitView, subView, data, format)
            "web" -> renderWeb(valueView, unitView, subView, data, format, btnData)
            "clock" -> renderClock(holder, valueView, unitView, subView, data, format)
            "volume" -> renderVolume(valueView, unitView, subView, progressBar, data, format)
            "media" -> renderMedia(holder, btnData, data, format)
            "foreground" -> renderForeground(valueView, unitView, subView, data, format)
            "gpu" -> renderGpu(valueView, unitView, subView, progressBar, data, format)
            "battery" -> renderBattery(valueView, unitView, subView, progressBar, data, format)
            "weather" -> renderWeather(valueView, unitView, subView, data, format)
            "api" -> renderApi(valueView, unitView, subView, data, format)
            "uptime" -> renderUptime(valueView, unitView, subView, data, format)
            "process" -> renderProcess(valueView, unitView, subView, data, format)
            "lyrics" -> renderLyrics(holder, btnData, data)
            else -> {
                valueView.text = "--"
                subView.text = source
            }
        }
        collapseEmptyRows(holder, btnData)
    }

    // ============================================================
    // ソース別レンダリング
    // ============================================================
    private fun renderCpu(value: TextView, unit: TextView, sub: TextView,
                          progress: ProgressBar, data: JSONObject, format: String) {
        val pct = data.optDouble("usage", 0.0)
        value.text = fmtNum(pct); unit.text = "%"; sub.text = "CPU"
        if (format == "progress") {
            progress.visibility = View.VISIBLE
            progress.progress = pct.toInt().coerceIn(0, 100)
        }
    }

    private fun renderCpuTemp(value: TextView, unit: TextView, sub: TextView,
                              progress: ProgressBar, data: JSONObject, format: String) {
        val t = data.optDouble("main", -1.0)
        if (t < 0) {
            value.text = "N/A"; unit.text = ""; sub.text = "温度取得不可"
            progress.visibility = View.GONE
        } else {
            value.text = fmtNum(t); unit.text = "°C"; sub.text = "CPU温度"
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
        value.text = fmtNum(pct); unit.text = "%"
        sub.text = "${formatBytes(used)} / ${formatBytes(total)}"
        if (format == "progress") {
            progress.visibility = View.VISIBLE
            progress.progress = pct.toInt().coerceIn(0, 100)
        }
    }

    private fun renderDisk(value: TextView, unit: TextView, sub: TextView,
                           progress: ProgressBar, data: JSONObject, format: String) {
        val disks = data.optJSONArray("disks")
        if (disks == null || disks.length() == 0) { value.text = "--"; return }
        val d = disks.optJSONObject(0) ?: return
        val pct = d.optDouble("usagePercent", 0.0)
        value.text = fmtNum(pct); unit.text = "%"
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
        value.text = rx; unit.text = ""; sub.text = "↓${rx}  ↑${tx}"
    }

    private fun renderObs(value: TextView, unit: TextView, sub: TextView,
                          data: JSONObject, format: String) {
        if (!data.optBoolean("connected", false)) {
            value.text = "OFF"; unit.text = ""; sub.text = "OBS未接続"; return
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
                          data: JSONObject, format: String, btnData: JSONObject? = null) {
        val targets = data.optJSONArray("targets")
        if (targets == null || targets.length() == 0) {
            value.text = "--"; unit.text = ""; sub.text = "Web監視なし"; return
        }
        // 複数のWebタイルがあっても自分のURLの結果を表示する（id一致優先。
        // 旧 config の webTargets のように id が合わない場合は先頭にフォールバック）
        var t: JSONObject? = null
        val myId = btnData?.optString("id", "") ?: ""
        if (myId.isNotEmpty()) {
            for (i in 0 until targets.length()) {
                val cand = targets.optJSONObject(i) ?: continue
                if (cand.optString("id", "") == myId) { t = cand; break }
            }
        }
        if (t == null) t = targets.optJSONObject(0)
        if (t == null) return
        val ok = t.optBoolean("ok", false)
        val latency = t.optInt("latency", 0)
        if (format == "text") {
            value.text = if (ok) "OK" else "NG"
            sub.text = t.optString("label", t.optString("url"))
        } else {
            value.text = if (ok) "$latency" else "NG"
            unit.text = if (ok) "ms" else ""
            sub.text = t.optString("label", t.optString("url"))
        }
    }

    private fun renderClock(holder: InfoViewHolder, value: TextView, unit: TextView,
                            sub: TextView, data: JSONObject, format: String) {
        value.text = data.optString("time", "--:--:--")
        unit.text = ""
        val date = data.optString("date", "")
        sub.text = date
        sub.maxLines = 1
        sub.ellipsize = android.text.TextUtils.TruncateAt.END
        // 日付は時刻サイズの約6割・原則最低13sp。ただし狭いタイルで省略される場合は
        // 文字サイズを落としてでも全文表示を優先する（autoSizeは使わず計測で決める）。
        val dm = context.resources.displayMetrics
        val vSp = value.textSize / dm.scaledDensity
        var candidate = (vSp * 0.6f).coerceAtLeast(13f)
        val availPx = holder.itemView.width - holder.container.paddingLeft -
            holder.container.paddingRight
        if (availPx > 0 && date.isNotEmpty()) {
            val paint = android.graphics.Paint(sub.paint)
            while (candidate > 9f) {
                paint.textSize = candidate * dm.scaledDensity
                if (paint.measureText(date) <= availPx) break
                candidate -= 0.5f
            }
        }
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, candidate)
    }

    private fun renderVolume(value: TextView, unit: TextView, sub: TextView,
                             progress: ProgressBar, data: JSONObject, format: String) {
        val lv = data.optInt("level", -1)
        if (lv < 0) {
            value.text = "--"
            sub.text = "音量取得不可"
            return
        }
        value.text = lv.toString()
        unit.text = "%"
        sub.text = if (data.optBoolean("muted", false)) "ミュート中" else "音量"
        if (format == "progress") {
            progress.visibility = View.VISIBLE
            progress.progress = lv.coerceIn(0, 100)
        }
    }

    private fun artworkSettings(): Pair<Int, Int> {
        val prefs = PaaUi.prefs(context)
        return if (prefs.getBoolean("artwork_override", false)) {
            prefs.getInt("artwork_blur", 8).coerceIn(0, 24) to
                prefs.getInt("artwork_dim", 45).coerceIn(0, 80)
        } else {
            PaaState.layoutInt("artworkBlur", 8).coerceIn(0, 24) to
                PaaState.layoutInt("artworkDim", 45).coerceIn(0, 80)
        }
    }

    private fun lyricsEnabled(): Boolean =
        PaaUi.prefs(context).getBoolean("lyrics_enabled_local", true) &&
            PaaState.layoutBool("lyricsEnabled", true)

    private fun updateArtworkBackground(holder: InfoViewHolder, btnData: JSONObject, source: String) {
        val want = (source == "media" || source == "lyrics") &&
            btnData.optBoolean("mediaArtwork", true) &&
            PaaState.layoutBool("artworkEnabled", true)
        val media = infoCache["media"]
        val artwork = media?.optString("artwork", "") ?: ""
        if (!want || artwork.isEmpty() || media?.optBoolean("available", false) != true) {
            if (holder.artwork.visibility != View.GONE) holder.artwork.visibility = View.GONE
            if (holder.artworkDim.visibility != View.GONE) holder.artworkDim.visibility = View.GONE
            holder.boundArtworkKey = null
            return
        }
        val trackKey = media.optString("trackKey",
            media.optString("title", "") + "|" + media.optString("artist", ""))
        val (blur, dim) = artworkSettings()
        val key = "$trackKey|$blur|$dim|${artwork.length}"
        if (holder.boundArtworkKey != key) {
            val bmp = PaaImageCache.getArtwork(artwork)
            if (bmp == null) {
                // 裏でデコード中: 旧アートがあればそのまま、無ければ隠す。完了後に差し替え。
                val posSnapshot = holder.boundPosition
                PaaImageCache.getAsync(artwork, 512) { decoded ->
                    if (decoded != null && holder.boundPosition == posSnapshot && posSnapshot >= 0) {
                        try { notifyItemChanged(posSnapshot, PAYLOAD_INFO) } catch (_: Exception) {}
                    }
                }
                if (holder.boundArtworkKey == null) {
                    holder.artwork.visibility = View.GONE
                    holder.artworkDim.visibility = View.GONE
                }
                return
            }
            holder.boundArtworkKey = key
            // 角丸に合わせてクリップ
            val radiusPx = PaaState.appearance.tileRadius *
                context.resources.displayMetrics.density
            holder.artwork.outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
                }
            }
            holder.artwork.clipToOutline = true
            holder.artworkDim.outlineProvider = holder.artwork.outlineProvider
            holder.artworkDim.clipToOutline = true
            // フェードイン（単一ImageViewのため真のクロスフェードではない。到達alphaはタイルの不透明度）
            val tileA = (holder.container.tag as? Float) ?: 1f
            holder.artwork.alpha = 0.55f * tileA
            holder.artwork.setImageBitmap(bmp)
            holder.artwork.visibility = View.VISIBLE
            holder.artworkFadeStartAt = SystemClock.elapsedRealtime()
            holder.artwork.animate().alpha(tileA).setDuration(180).start()
            if (Build.VERSION.SDK_INT >= 31 && blur > 0) {
                try {
                    holder.artwork.setRenderEffect(
                        RenderEffect.createBlurEffect(blur.toFloat(), blur.toFloat(), Shader.TileMode.CLAMP))
                } catch (_: Exception) {}
            } else if (Build.VERSION.SDK_INT >= 31) {
                try { holder.artwork.setRenderEffect(null) } catch (_: Exception) {}
            }
        }
        holder.artwork.visibility = View.VISIBLE
        holder.artworkDim.visibility = View.VISIBLE
        val tileA = (holder.container.tag as? Float) ?: 1f
        // フェードイン開始直後でなければ通常alphaへ（opacity変更の即反映）
        if (holder.artwork.alpha != tileA &&
            SystemClock.elapsedRealtime() - holder.artworkFadeStartAt > 200) {
            holder.artwork.alpha = tileA
        }
        holder.artworkDim.alpha = dim / 100f * tileA
    }

    private fun renderMedia(holder: InfoViewHolder, btnData: JSONObject, data: JSONObject, format: String) {
        val value = holder.value; val unit = holder.unit; val sub = holder.sub
        val progress = holder.progress
        if (!data.optBoolean("available", false)) {
            if (value.text.toString() != "停止中") value.text = "停止中"
            if (unit.text.toString() != "") unit.text = ""
            if (sub.text.toString() != "再生中のメディアなし") sub.text = "再生中のメディアなし"
            progress.visibility = View.GONE
            return
        }
        val newTitle = data.optString("title", "--")
        if (value.text.toString() != newTitle) value.text = newTitle
        if (unit.text.toString() != "") unit.text = ""
        val artist = data.optString("artist", "")
        val mark = if (data.optBoolean("playing", false)) "▶ " else "⏸ "
        // 歌詞現在行（mediaLyrics=true の時）優先、なければアーティスト
        var newSub = mark + artist
        if (btnData.optBoolean("mediaLyrics", true) && lyricsEnabled()) {
            val pos = PaaMedia.lyricPositionSec(data, mediaReceivedAt)
            holder.lastLyricIndex = if (pos >= 0) PaaMedia.lyricIndex(data, pos) else -1
            val line = PaaMedia.lyricLine(data, holder.lastLyricIndex)
            if (line.isNotEmpty()) newSub = line
        }
        if (newSub != mark + artist) setLyricText(sub, newSub)
        else if (sub.text.toString() != newSub) sub.text = newSub
        // 再生位置バー（補間）
        val dur = data.optDouble("durationSec", -1.0)
        val pos = PaaMedia.positionSec(data, mediaReceivedAt)
        if (dur > 0 && pos >= 0) {
            progress.visibility = View.VISIBLE
            progress.max = 1000
            progress.progress = (pos / dur * 1000).toInt().coerceIn(0, 1000)
        } else {
            progress.visibility = View.GONE
        }
    }

    private fun renderLyrics(holder: InfoViewHolder, btnData: JSONObject, data: JSONObject) {
        val value = holder.value; val unit = holder.unit; val sub = holder.sub
        if (!lyricsEnabled()) {
            if (value.text.toString() != "歌詞OFF") value.text = "歌詞OFF"
            // 歌詞表示時の文字サイズが残らないよう通常サイズへ戻す
            value.setTextSize(TypedValue.COMPLEX_UNIT_SP,
                btnData.optInt("infoFontSize", 18).coerceIn(8, 40).toFloat())
            unit.text = ""; sub.text = "設定で有効化できます"
            holder.progress.visibility = View.GONE
            return
        }
        if (!data.optBoolean("available", false) || !PaaMedia.hasLyrics(data)) {
            if (value.text.toString() != "♪") value.text = "♪"
            unit.text = ""
            sub.text = if (data.optBoolean("available", false)) "歌詞なし" else "再生中のメディアなし"
            holder.progress.visibility = View.GONE
            return
        }
        val pos = PaaMedia.lyricPositionSec(data, mediaReceivedAt)
        val idx = if (pos >= 0) PaaMedia.lyricIndex(data, pos) else -1
        holder.lastLyricIndex = idx
        val line = PaaMedia.lyricLine(data, idx)
        val shown = if (line.isNotEmpty()) line else data.optString("title", "♪")
        setLyricText(value, shown)
        val size = PaaUi.prefs(context).getInt("lyrics_size", 15).coerceIn(10, 26)
        value.setTextSize(TypedValue.COMPLEX_UNIT_SP, size.toFloat())
        unit.text = ""
        val next = PaaMedia.lyricLine(data, idx + 1)
        sub.text = if (next.isNotEmpty()) next else data.optString("artist", "")
        val dur = data.optDouble("durationSec", -1.0)
        if (dur > 0 && pos >= 0) {
            holder.progress.visibility = View.VISIBLE
            holder.progress.max = 1000
            holder.progress.progress = (pos / dur * 1000).toInt().coerceIn(0, 1000)
        } else holder.progress.visibility = View.GONE
    }

    private fun renderWeather(value: TextView, unit: TextView, sub: TextView,
                              data: JSONObject, format: String) {
        if (!data.optBoolean("available", false)) {
            value.text = "--"; unit.text = ""; sub.text = "天気未設定"; return
        }
        val temp = data.optDouble("tempC", Double.NaN)
        value.text = if (temp.isNaN()) "--" else fmtNum(temp)
        unit.text = "°C"
        val label = data.optString("label", "")
        val place = data.optString("place", "")
        val hum = data.optInt("humidity", -1)
        val wind = data.optDouble("windKmh", -1.0)
        sub.text = listOf(label, place,
            if (hum >= 0) "湿度$hum%" else "",
            if (wind >= 0) "風${fmtNum(wind)}km/h" else "")
            .filter { it.isNotEmpty() }.joinToString(" ")
    }

    private fun renderApi(value: TextView, unit: TextView, sub: TextView,
                          data: JSONObject, format: String) {
        val err = data.optString("error", "")
        if (!data.optBoolean("available", false) && err.isNotEmpty()) {
            value.text = "NG"; unit.text = ""; sub.text = err.take(40); return
        }
        val text = data.optString("text", "")
        val v = data.opt("value")
        value.text = when {
            text.isNotEmpty() -> text.take(24)
            v != null && v != JSONObject.NULL -> v.toString().take(24)
            else -> "--"
        }
        unit.text = ""
        sub.text = if (err.isNotEmpty()) err.take(40) else "API"
    }

    private fun renderUptime(value: TextView, unit: TextView, sub: TextView,
                             data: JSONObject, format: String) {
        val text = data.optString("text", "")
        if (text.isNotEmpty()) {
            value.text = text; unit.text = ""
        } else {
            val sec = data.optLong("sec", 0)
            value.text = fmtDuration(sec * 1000); unit.text = ""
        }
        sub.text = "稼働時間"
    }

    private fun renderProcess(value: TextView, unit: TextView, sub: TextView,
                              data: JSONObject, format: String) {
        val running = data.optBoolean("running", false)
        value.text = if (running) "●" else "○"
        unit.text = ""
        val name = data.optString("name", "")
        sub.text = (if (name.isNotEmpty()) "$name " else "") + if (running) "実行中" else "停止中"
    }

    private fun timerKey(btnData: JSONObject, cellIndex: Int) =
        btnData.optString("id", "timer$cellIndex")

    private fun timerMinutes(btnData: JSONObject): Double {
        val action = btnData.optJSONObject("action")
        return when {
            btnData.has("timerMinutes") -> btnData.optDouble("timerMinutes", 5.0)
            btnData.has("infoTimerMinutes") -> btnData.optDouble("infoTimerMinutes", 5.0)
            action != null && action.has("minutes") -> action.optDouble("minutes", 5.0)
            else -> 5.0
        }
    }

    private fun toggleLocalTimer(btnData: JSONObject, cellIndex: Int) {
        val key = timerKey(btnData, cellIndex)
        val st = PaaLocalTiles.timers.getOrPut(key) { PaaLocalTiles.TimerState() }
        if (st.running) {
            st.remainingMs = PaaLocalTiles.timerRemainingMs(st)
            st.running = false
        } else {
            if (st.remainingMs <= 0L || st.finished) {
                st.remainingMs = (timerMinutes(btnData) * 60_000).toLong().coerceAtLeast(1000L)
                st.finished = false
            }
            st.label = btnData.optString("infoLabel", btnData.optString("label", ""))
            st.endAtElapsed = SystemClock.elapsedRealtime() + st.remainingMs
            st.running = true
        }
    }

    private fun renderTimer(holder: InfoViewHolder, btnData: JSONObject, cellIndex: Int) {
        val key = timerKey(btnData, cellIndex)
        val st = PaaLocalTiles.timers[key]
        val totalMs = (timerMinutes(btnData) * 60_000).toLong().coerceAtLeast(1000L)
        holder.unit.text = ""
        if (st == null) {
            holder.value.text = fmtDuration(totalMs)
            holder.sub.text = "タップで開始"
            holder.progress.visibility = View.GONE
            return
        }
        val remain = PaaLocalTiles.timerRemainingMs(st)
        holder.value.text = fmtDuration(remain)
        holder.sub.text = when {
            st.finished -> "終了！長押しでリセット"
            st.running -> "実行中・タップで停止"
            else -> "停止中・タップで再開"
        }
        holder.progress.visibility = View.VISIBLE
        holder.progress.max = 1000
        holder.progress.progress = (remain.toFloat() / totalMs * 1000).toInt().coerceIn(0, 1000)
    }

    private fun renderCounter(holder: InfoViewHolder, btnData: JSONObject, cellIndex: Int) {
        val key = btnData.optString("id", "counter$cellIndex")
        holder.value.text = PaaLocalTiles.counterValue(context, key).toString()
        holder.unit.text = ""
        holder.sub.text = "タップで+1・長押しリセット"
        holder.progress.visibility = View.GONE
    }

    private fun renderForeground(value: TextView, unit: TextView, sub: TextView,
                                 data: JSONObject, format: String) {
        val proc = data.optString("process", "")
        value.text = if (proc.isEmpty()) "--" else proc
        unit.text = ""
        sub.text = data.optString("title", "")
    }

    private fun renderGpu(value: TextView, unit: TextView, sub: TextView,
                          progress: ProgressBar, data: JSONObject, format: String) {
        if (!data.optBoolean("available", false)) {
            value.text = "N/A"
            unit.text = ""
            sub.text = data.optString("model", "GPU取得不可")
            return
        }
        val usage = data.optDouble("usage", 0.0)
        value.text = fmtNum(usage)
        unit.text = "%"
        sub.text = data.optString("model", "GPU")
        if (format == "progress") {
            progress.visibility = View.VISIBLE
            progress.progress = usage.toInt().coerceIn(0, 100)
        }
    }

    private fun renderBattery(value: TextView, unit: TextView, sub: TextView,
                              progress: ProgressBar, data: JSONObject, format: String) {
        if (!data.optBoolean("hasBattery", false) || data.optInt("percent", -1) < 0) {
            value.text = "--"
            unit.text = ""
            sub.text = "バッテリーなし"
            return
        }
        val pct = data.optInt("percent", 0)
        value.text = pct.toString()
        unit.text = "%"
        sub.text = if (data.optBoolean("isCharging", false)) "充電中" else "バッテリー"
        if (format == "progress") {
            progress.visibility = View.VISIBLE
            progress.progress = pct.coerceIn(0, 100)
        }
    }

    private fun fmtNum(v: Double): String =
        if (v == v.toLong().toDouble()) v.toLong().toString() else String.format("%.1f", v)

    private fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0)
        if (bytes < 1024L * 1024 * 1024) return String.format("%.1f MB", bytes / 1024.0 / 1024)
        return String.format("%.2f GB", bytes / 1024.0 / 1024 / 1024)
    }

    // ============================================================
    // 背景
    // ============================================================
    private fun buildButtonBackground(colorHex: String, alphaPercent: Int, radiusDp: Float = CORNER_RADIUS_DP,
                                      color2Hex: String = "", borderWidthDp: Int = 1,
                                      borderColorHex: String = "", gradAngle: Int = 135): android.graphics.drawable.Drawable {
        val density = context.resources.displayMetrics.density
        val radiusPx = radiusDp * density
        val strokeW = (borderWidthDp * density).toInt()

        val baseColor = PaaUi.color(colorHex, Color.BLACK)
        val r = Color.red(baseColor); val g = Color.green(baseColor); val b = Color.blue(baseColor)
        val a = (255 * alphaPercent / 100f).toInt()
        val fillNormal = Color.argb(a, r, g, b)
        // 枠は背景の濃さ（bgAlpha）に連動させない。bgAlpha=0% でも、枠色が
        // 個別未指定なら全体設定の枠色で残る（枠も消す場合は枠の太さ0）。
        val effectiveBorderHex = borderColorHex.ifEmpty { PaaState.appearance.tileBorderColor }
        val strokeNormal = if (effectiveBorderHex.isNotEmpty())
            PaaUi.color(effectiveBorderHex, Color.WHITE)
            else Color.argb(0x22, 255, 255, 255)
        val fillPressed = Color.argb((a * 1.6f).toInt().coerceAtMost(255), 255, 255, 255)
        // 押下中も枠だけは通常時より薄くならない（bgAlpha=0% で枠が消えない）
        val strokePressed = Color.argb(
            maxOf(Color.alpha(strokeNormal), (a * 2.2f).toInt().coerceAtMost(255)),
            255, 255, 255)

        val secondColor = if (color2Hex.isNotEmpty()) {
            PaaUi.color(color2Hex, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }
        } else null

        val normal = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            if (secondColor != null) {
                val fill2 = Color.argb(a, Color.red(secondColor), Color.green(secondColor), Color.blue(secondColor))
                orientation = PaaUi.orientation(gradAngle)
                colors = intArrayOf(fillNormal, fill2)
            } else {
                setColor(fillNormal)
            }
            if (strokeW > 0) setStroke(strokeW, strokeNormal)
        }
        val pressed = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fillPressed)
            setStroke((strokeW * 1.5f).toInt(), strokePressed)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(), normal)
        }
    }

    private fun buildInfoBackground(colorHex: String, alphaPercent: Int, radiusDp: Float = CORNER_RADIUS_DP,
                                    borderWidthDp: Int = 1, borderColorHex: String = "",
                                    color2Hex: String = "", gradAngle: Int = 135): android.graphics.drawable.Drawable {
        val density = context.resources.displayMetrics.density
        val radiusPx = radiusDp * density
        val strokeW = (borderWidthDp * density).toInt()
        val baseColor = PaaUi.color(colorHex, Color.BLACK)
        val r = Color.red(baseColor); val g = Color.green(baseColor); val b = Color.blue(baseColor)
        val a = (255 * alphaPercent / 100f).toInt()
        val second = if (color2Hex.isNotEmpty()) PaaUi.color(color2Hex, Int.MIN_VALUE)
            .takeIf { it != Int.MIN_VALUE } else null
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            if (second != null) {
                orientation = PaaUi.orientation(gradAngle)
                colors = intArrayOf(Color.argb(a, r, g, b),
                    Color.argb(a, Color.red(second), Color.green(second), Color.blue(second)))
            } else {
                setColor(Color.argb(a, r, g, b))
            }
            // 枠は背景の濃さ（bgAlpha）に連動させない。bgAlpha=0% でも、枠色が
            // 個別未指定なら全体設定の枠色で残る（枠も消す場合は枠の太さ0）。
            val effectiveBorderHex = borderColorHex.ifEmpty { PaaState.appearance.tileBorderColor }
            if (strokeW > 0) setStroke(strokeW,
                if (effectiveBorderHex.isNotEmpty()) PaaUi.color(effectiveBorderHex, Color.WHITE)
                else Color.argb(0x22, 255, 255, 255))
        }
    }

    /** 空セル再利用時の残留消去（通常タイル）。早期return前に必ず呼ぶ。 */
    private fun resetEmptyCell(holder: CellViewHolder) {
        (holder.itemView as? SquareFrameLayout)?.let { it.spanX = 1; it.spanY = 1 }
        holder.boundBtnId = ""
        holder.boundBtnData = null
        holder.boundIconRef = null
        holder.normalBackground = null
        holder.icon.visibility = View.GONE
        holder.icon.setImageDrawable(null)
        holder.badge.visibility = View.GONE
        holder.badge.text = ""
        holder.label.text = ""
        holder.itemView.animate().cancel()
        holder.itemView.alpha = 1f
        holder.itemView.translationX = 0f
        holder.itemView.translationY = 0f
        holder.itemView.scaleX = 1f
        holder.itemView.scaleY = 1f
        holder.container.alpha = 1f
        holder.container.translationY = 0f
        holder.container.scaleX = 1f
        holder.container.scaleY = 1f
    }

    /** 空セル再利用時の残留消去（情報タイル）。早期return前に必ず呼ぶ。 */
    private fun resetEmptyInfo(holder: InfoViewHolder) {
        (holder.itemView as? SquareFrameLayout)?.let { it.spanX = 1; it.spanY = 1 }
        holder.container.visibility = View.INVISIBLE
        holder.artwork.visibility = View.GONE
        holder.artwork.setImageDrawable(null)
        holder.artworkDim.visibility = View.GONE
        holder.badge.visibility = View.GONE
        holder.badge.text = ""
        holder.boundArtworkKey = null
        holder.boundAppearance = null
        holder.boundOrderKey = null
        holder.boundImageStr = null
        holder.image.visibility = View.GONE
        holder.image.setImageDrawable(null)
        holder.progress.visibility = View.GONE
        holder.lastLyricIndex = Int.MIN_VALUE
        holder.value.animate().cancel(); holder.value.alpha = 1f
        holder.sub.animate().cancel(); holder.sub.alpha = 1f
        holder.itemView.animate().cancel()
        holder.itemView.alpha = 1f
        holder.itemView.translationX = 0f
        holder.itemView.translationY = 0f
        holder.itemView.scaleX = 1f
        holder.itemView.scaleY = 1f
        holder.container.alpha = 1f
        holder.container.translationY = 0f
        holder.container.scaleX = 1f
        holder.container.scaleY = 1f
    }

    private fun makeEmpty(container: LinearLayout) {
        container.setBackgroundColor(0x00000000)
        container.background = null
        container.setOnTouchListener(null)
        container.setOnClickListener(null)
        container.setOnLongClickListener(null)
        container.isClickable = false
        container.isLongClickable = false
        container.isFocusable = false
        container.isFocusableInTouchMode = false
        disableDescendantTouch(container)
    }

    private fun sendPress(btnId: String, long: Boolean = false) {
        if (!PaaConnection.isConnected()) { onDebug("未接続"); return }
        val seq = PaaPressSeq.next()
        val json = JSONObject().apply {
            put("type", "press"); put("id", btnId); put("page", pageIndex)
            put("long", long); put("seq", seq)
        }.toString()
        // ★ press は優先キューで即送信（通常メッセージの後ろに並ばない）
        PaaConnection.send(json, PaaConnection.PRIORITY_URGENT)
    }

    private fun loadIconFallback(iconStr: String, cellHolder: CellViewHolder, scale: Float, xPct: Float, yPct: Float) {
        // data:image は PaaImageCache.getAsync（裏デコード）で処理する。ここは http のみ。
        if (iconStr.startsWith("http")) {
            try {
                Glide.with(context).load(iconStr).into(cellHolder.icon)
                cellHolder.icon.alpha = 1f
            } catch (e: Exception) {
                Log.w(TAG, "アイコン読込失敗: ${e.message}")
            }
        }
    }

    // ============================================================
    // ★ ちらつき防止版 applyMatrix
    // レイアウト未確定の間は alpha=0 で隠し、matrix 適用後に表示する
    // ============================================================
    private fun applyMatrix(holder: CellViewHolder, bmpW: Int, bmpH: Int, scale: Float, xPct: Float, yPct: Float) {
        val iconView = holder.icon

        fun computeAndSet(): Boolean {
            val vw = iconView.width.toFloat()
            val vh = iconView.height.toFloat()
            if (vw <= 0 || vh <= 0) return false

            val matrix = Matrix()
            val fitScale = minOf(vw / bmpW, vh / bmpH)
            val finalScale = fitScale * scale
            val dx = vw / 2f - (bmpW * finalScale) / 2f + (vw * xPct / 100f)
            val dy = vh / 2f - (bmpH * finalScale) / 2f + (vh * yPct / 100f)

            matrix.postScale(finalScale, finalScale)
            matrix.postTranslate(dx, dy)
            iconView.imageMatrix = matrix
            return true
        }

        if (computeAndSet()) {
            iconView.alpha = 1f
        } else {
            iconView.alpha = 0f
            iconView.post {
                computeAndSet()
                iconView.alpha = 1f
            }
        }
    }
}