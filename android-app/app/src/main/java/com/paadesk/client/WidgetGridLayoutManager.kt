package com.paadesk.client

import android.content.Context
import android.util.AttributeSet
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * span 配置の1エントリ。cellIndex は buttons 配列上のセル番号（row * cols + col）、
 * adapter position は entries リスト上の順序で、両者は span があると一致しない。
 */
data class WidgetEntry(
    val cellIndex: Int,
    val col: Int,
    val row: Int,
    val spanX: Int,
    val spanY: Int
)

/**
 * ウィジェット配置用 LayoutManager。
 * GridLayoutManager の span は「後続をずらす」だけで被覆セルを吸収できず、
 * spanY も行高を膨らませるだけだったため、絶対配置で置き換える。
 *
 * - セル幅 = (幅 - 左右padding) / cols、セル高 = セル幅（正方形維持）
 * - 各エントリを (paddingLeft + col*cellW, paddingTop + row*cellH - scrollY) に
 *   spanX*cellW × spanY*cellH で配置する（端数は丸めて隙間なく埋める）
 * - マージン（tileGap）は measureChildWithMargins / layoutDecoratedWithMargins で尊重する
 * - 総高さが画面を超える場合のみ縦スクロール可。アイテム数は最大80程度なので全件レイアウトする
 */
class WidgetGridLayoutManager(
    private val cols: Int,
    private val rows: Int,
    private val entriesProvider: () -> List<WidgetEntry>
) : RecyclerView.LayoutManager() {

    private var scrollY: Int = 0

    override fun generateDefaultLayoutParams(): RecyclerView.LayoutParams =
        RecyclerView.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )

    override fun generateLayoutParams(c: Context, attrs: AttributeSet): RecyclerView.LayoutParams =
        RecyclerView.LayoutParams(c, attrs)

    override fun generateLayoutParams(lp: ViewGroup.LayoutParams): RecyclerView.LayoutParams =
        if (lp is ViewGroup.MarginLayoutParams) RecyclerView.LayoutParams(lp)
        else RecyclerView.LayoutParams(lp)

    override fun checkLayoutParams(lp: RecyclerView.LayoutParams): Boolean = true

    override fun supportsPredictiveItemAnimations(): Boolean = false

    private fun cellWidthPx(): Float {
        val avail = width - paddingLeft - paddingRight
        if (avail <= 0 || cols <= 0) return 0f
        return avail.toFloat() / cols
    }

    private fun totalHeightPx(): Int {
        val cell = cellWidthPx()
        if (cell <= 0f) return height
        return paddingTop + (rows.coerceAtLeast(0) * cell).roundToInt() + paddingBottom
    }

    private fun maxScrollY(): Int = max(0, totalHeightPx() - height)

    override fun canScrollVertically(): Boolean = maxScrollY() > 0

    override fun onAdapterChanged(
        oldAdapter: RecyclerView.Adapter<*>?,
        newAdapter: RecyclerView.Adapter<*>?
    ) {
        super.onAdapterChanged(oldAdapter, newAdapter)
        scrollY = 0
    }

    override fun onLayoutChildren(recycler: RecyclerView.Recycler, state: RecyclerView.State) {
        if (itemCount == 0) {
            detachAndScrapAttachedViews(recycler)
            scrollY = 0
            return
        }
        val cell = cellWidthPx()
        if (cell <= 0f) {
            // 幅未確定。次のレイアウトパスで配置する。
            detachAndScrapAttachedViews(recycler)
            return
        }
        scrollY = scrollY.coerceIn(0, maxScrollY())
        val entries = entriesProvider()
        detachAndScrapAttachedViews(recycler)
        for (position in 0 until itemCount) {
            val entry = entries.getOrNull(position)
                ?: WidgetEntry(position, 0, 0, 1, 1)
            val view = recycler.getViewForPosition(position)
            addView(view)
            val left = paddingLeft + (entry.col * cell).roundToInt()
            val right = paddingLeft + ((entry.col + entry.spanX) * cell).roundToInt()
            val top = paddingTop + (entry.row * cell).roundToInt()
            val bottom = paddingTop + ((entry.row + entry.spanY) * cell).roundToInt()
            // マージン分を引いた実寸を LayoutParams に入れてから測る。
            // （match_parent のままだと measureChildWithMargins が全幅で測ってしまう）
            val lp = view.layoutParams as? RecyclerView.LayoutParams
                ?: generateDefaultLayoutParams().also { view.layoutParams = it }
            lp.width = max(1, (right - left) - lp.leftMargin - lp.rightMargin)
            lp.height = max(1, (bottom - top) - lp.topMargin - lp.bottomMargin)
            measureChildWithMargins(view, 0, 0)
            layoutDecoratedWithMargins(view, left, top - scrollY, right, bottom - scrollY)
        }
    }

    override fun scrollVerticallyBy(
        dy: Int,
        recycler: RecyclerView.Recycler,
        state: RecyclerView.State
    ): Int {
        if (dy == 0 || childCount == 0) return 0
        val target = (scrollY + dy).coerceIn(0, maxScrollY())
        val consumed = target - scrollY
        if (consumed != 0) {
            scrollY = target
            offsetChildrenVertical(-consumed)
        }
        return consumed
    }

    override fun computeVerticalScrollRange(state: RecyclerView.State): Int = totalHeightPx()

    override fun computeVerticalScrollExtent(state: RecyclerView.State): Int =
        min(height, totalHeightPx())

    override fun computeVerticalScrollOffset(state: RecyclerView.State): Int = scrollY
}
