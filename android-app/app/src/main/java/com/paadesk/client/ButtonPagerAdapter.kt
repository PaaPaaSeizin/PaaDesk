package com.paadesk.client

import android.content.Context
import android.graphics.Matrix
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.os.Vibrator
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONArray
import org.json.JSONObject

class ButtonPagerAdapter(
    private val context: Context,
    private val vibrator: Vibrator,
    private val onDebug: (String) -> Unit = {},
    private val onMediaClick: () -> Unit = {}
) : RecyclerView.Adapter<ButtonPagerAdapter.PageViewHolder>() {

    companion object {
        private const val TAG = "PaaDeskPager"
        private const val DEFAULT_COLS = 5
        private const val DEFAULT_ROWS = 6
        private const val MIN_COLS = 2
        private const val MAX_COLS = 8
        private const val MIN_ROWS = 1
        private const val MAX_ROWS = 10
    }

    var pages: JSONArray = JSONArray()
        private set

    // ★ 情報キャッシュを保持
    private val infoCache = JSONObject()

    // ★ 最適化: 表示中のグリッドへの参照を保持し、情報更新ではページャ全体を再描画しない
    private val activeGrids = mutableMapOf<Int, ButtonGridAdapter>()

    fun updateInfo(key: String, data: JSONObject) {
        infoCache.put(key, data)
        // ページャの notifyDataSetChanged() はページ再生成＝グリッド再構築になるため呼ばない
        val grids = activeGrids.values.toList()
        for (grid in grids) {
            grid.updateInfo(key, data)
        }
    }

    fun updateInfoSnapshot(snapshot: JSONObject) {
        val keys = snapshot.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            infoCache.put(k, snapshot.opt(k))
        }
        val grids = activeGrids.values.toList()
        for (grid in grids) {
            grid.updateInfoSnapshot(infoCache)
        }
    }

    fun tick() {
        for (grid in activeGrids.values.toList()) grid.tick()
    }

    fun refreshBadges() {
        for (grid in activeGrids.values.toList()) grid.refreshBadges()
    }

    fun flashAck(btnId: String, ok: Boolean) {
        val grids = activeGrids.values.toList()
        for (grid in grids) {
            grid.flashAck(btnId, ok)
        }
    }

    fun refreshInfoSource(key: String) {
        for (grid in activeGrids.values.toList()) grid.refreshInfoSource(key)
    }

    /** ローカル設定変更後の全ページ再描画（設定画面から戻った時に呼ぶ）。 */
    fun refreshAllTiles() {
        for (grid in activeGrids.values.toList()) grid.refreshAllTiles()
    }

    /** ページ表示時: 画面外で止めていた情報更新をそのページだけ追いつかせる。 */
    fun refreshPage(position: Int) {
        activeGrids[position]?.refreshVisibleInfo()
    }

    fun updatePages(newPages: JSONArray) {
        pages = newPages
        notifyDataSetChanged()
    }

    class PageViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val grid: RecyclerView = view.findViewById(R.id.buttonGrid)
        val bg: ImageView = view.findViewById(R.id.pageBackground)
        val dim: View = view.findViewById(R.id.pageDim)
        var layoutListener: View.OnLayoutChangeListener? = null
        var gridAdapter: ButtonGridAdapter? = null
        var gridCols: Int = -1
        var gridRows: Int = -1
        var gridTotalCells: Int = -1
        var boundBgRef: String? = null
        var boundPosition: Int = -1
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.page_grid, parent, false)
        return PageViewHolder(view)
    }

    override fun onBindViewHolder(holder: PageViewHolder, position: Int) {
        holder.boundPosition = position
        val page = pages.optJSONObject(position)
        if (page == null) { holder.grid.adapter = null; holder.gridAdapter = null; return }

        val buttons = page.optJSONArray("buttons") ?: JSONArray()
        val cols = page.optInt("columns", DEFAULT_COLS).coerceIn(MIN_COLS, MAX_COLS)
        val rows = page.optInt("rows", DEFAULT_ROWS).coerceIn(MIN_ROWS, MAX_ROWS)
        val totalCells = cols * rows

        val bgScale = page.optDouble("bgScale", 100.0).toFloat()
        val bgX = page.optDouble("bgX", 0.0).toFloat()
        val bgY = page.optDouble("bgY", 0.0).toFloat()

        applyBackground(holder, page, bgScale, bgX, bgY)

        onDebug("page${position}: ${cols}x${rows} btn=${buttons.length()}")

        val padPx = (PaaState.appearance.pagePadding *
            context.resources.displayMetrics.density).toInt()
        if (holder.grid.paddingLeft != padPx || holder.grid.paddingTop != padPx ||
            holder.grid.paddingRight != padPx || holder.grid.paddingBottom != padPx) {
            holder.grid.setPadding(padPx, padPx, padPx, padPx)
        }
        // ★ 高速化: グリッドアダプタ/LayoutManager は作り直さず再利用する
        //   （ページ切替・レイアウト更新のたびの全セル再生成を避ける）
        val existing = holder.gridAdapter
        val gridAdapter: ButtonGridAdapter
        if (existing != null && holder.gridCols == cols && holder.gridRows == rows &&
            holder.gridTotalCells == totalCells && existing.pageIndex == position) {
            gridAdapter = existing
            gridAdapter.pageBtnSize = page.optInt("btnSize", 90)
            gridAdapter.updateButtons(buttons)
            gridAdapter.updateInfoSnapshot(infoCache)
        } else {
            gridAdapter = ButtonGridAdapter(
                context = context,
                buttons = buttons,
                totalCells = totalCells,
                cols = cols,
                rows = rows,
                pageIndex = position,
                vibrator = vibrator,
                onDebug = onDebug,
                onMediaClick = onMediaClick
            )
            // span の被覆セルを吸収する絶対配置。entries はアダプタの最新を参照するので、
            // updateButtons（notifyDataSetChanged）で再レイアウトが効く。
            holder.grid.layoutManager = WidgetGridLayoutManager(cols, rows) { gridAdapter.entries }
            holder.grid.isNestedScrollingEnabled = false
            // ★ ちらつき対策: 既定の変更アニメーション（旧セルと新セルのクロスフェード）が
            //   情報更新のたびに文字を点滅させるため、グリッドのアニメータを無効化する
            holder.grid.itemAnimator = null
            holder.grid.setHasFixedSize(true)
            gridAdapter.pageBtnSize = page.optInt("btnSize", 90)
            // ★ 情報キャッシュを引き継ぐ
            gridAdapter.updateInfoSnapshot(infoCache)
            holder.grid.adapter = gridAdapter
            holder.gridAdapter = gridAdapter
            holder.gridCols = cols
            holder.gridRows = rows
            holder.gridTotalCells = totalCells
        }
        activeGrids[position] = gridAdapter
    }

    override fun onViewRecycled(holder: PageViewHolder) {
        super.onViewRecycled(holder)
        val pos = holder.bindingAdapterPosition
        if (pos != RecyclerView.NO_POSITION) {
            activeGrids.remove(pos)
        }
    }

    private fun applyBackground(
        holder: PageViewHolder,
        page: JSONObject,
        scale: Float,
        xPx: Float,
        yPx: Float
    ) {
        val bgView = holder.bg

        holder.layoutListener?.let { bgView.removeOnLayoutChangeListener(it) }
        holder.layoutListener = null

        val ap = PaaState.appearance
        holder.dim.visibility = if (ap.bgDim > 0) View.VISIBLE else View.GONE
        holder.dim.alpha = ap.bgDim / 100f
        val bgStr = page.optString("background", "")
        if (bgStr.isEmpty() || !bgStr.startsWith("data:image")) {
            bgView.visibility = View.GONE
            bgView.setImageDrawable(null)
            holder.boundBgRef = null
            return
        }
        if (holder.boundBgRef != null && holder.boundBgRef == bgStr.hashCode().toString() + ":" + bgStr.length && bgView.drawable != null) {
            // 同一背景表示中: 再デコードなし。ただし位置は毎回再適用（再接続でずれない）
            bgView.visibility = View.VISIBLE
            applyBgBlur(bgView)
            val d = bgView.drawable
            if (d != null) {
                val bw = d.intrinsicWidth; val bh = d.intrinsicHeight
                bgView.post {
                    val vw = bgView.width.toFloat(); val vh = bgView.height.toFloat()
                    if (vw > 0f && vh > 0f && bw > 0 && bh > 0) {
                        val fs = (vw / bw.toFloat()) * (scale / 100f)
                        val m = Matrix(); m.postScale(fs, fs)
                        m.postTranslate(vw / 2f - bw * fs / 2f + xPx, vh / 2f - bh * fs / 2f + yPx)
                        bgView.imageMatrix = m
                    }
                }
            }
            return
        }
        val bmp = PaaImageCache.get(bgStr)
        if (bmp == null) {
            // ★ 高速化: メインでデコードしない。裏で完了したらそのページだけ差し替える。
            holder.boundBgRef = bgStr.hashCode().toString() + ":" + bgStr.length
            val posSnapshot = holder.boundPosition
            PaaImageCache.getAsync(bgStr) { decoded ->
                if (decoded != null && holder.boundBgRef == bgStr.hashCode().toString() + ":" + bgStr.length &&
                    holder.boundPosition == posSnapshot) {
                    bgView.visibility = View.VISIBLE
                    bgView.setImageBitmap(decoded)
                    applyBgBlur(bgView)
                    holder.layoutListener?.let { bgView.removeOnLayoutChangeListener(it) }
                    val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                        applyBgMatrix(bgView, decoded, scale, xPx, yPx)
                    }
                    holder.layoutListener = listener
                    bgView.addOnLayoutChangeListener(listener)
                    bgView.post { applyBgMatrix(bgView, decoded, scale, xPx, yPx) }
                }
            }
            return
        }
        holder.boundBgRef = bgStr.hashCode().toString() + ":" + bgStr.length
        bgView.visibility = View.VISIBLE
        bgView.setImageBitmap(bmp)
        applyBgBlur(bgView)

        bgView.post { applyBgMatrix(bgView, bmp, scale, xPx, yPx) }
        val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            applyBgMatrix(bgView, bmp, scale, xPx, yPx)
        }
        holder.layoutListener = listener
        bgView.addOnLayoutChangeListener(listener)
    }

    private fun applyBgBlur(bgView: ImageView) {
        val ap = PaaState.appearance
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                if (ap.bgBlur > 0) bgView.setRenderEffect(RenderEffect.createBlurEffect(
                    ap.bgBlur.toFloat(), ap.bgBlur.toFloat(), Shader.TileMode.CLAMP))
                else bgView.setRenderEffect(null)
            } catch (_: Exception) {}
        }
    }

    private fun applyBgMatrix(bgView: ImageView, bmp: android.graphics.Bitmap,
                              scale: Float, xPx: Float, yPx: Float) {
        val vw = bgView.width.toFloat()
        val vh = bgView.height.toFloat()
        if (vw > 0f && vh > 0f && bmp.width > 0 && bmp.height > 0) {
            val baseScale = vw / bmp.width.toFloat()
            val finalScale = baseScale * (scale / 100f)
            val dx = vw / 2f - (bmp.width * finalScale) / 2f + xPx
            val dy = vh / 2f - (bmp.height * finalScale) / 2f + yPx
            val m = Matrix()
            m.postScale(finalScale, finalScale)
            m.postTranslate(dx, dy)
            bgView.imageMatrix = m
        }
    }

    override fun getItemCount(): Int = pages.length()
}