package com.paadesk.client

import android.content.Context
import android.util.AttributeSet
import android.widget.FrameLayout

/**
 * 幅に合わせて高さを同じ値にして正方形を強制する FrameLayout。
 */
class SquareFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    // ウィジェット感覚のタイルサイズ（横span × 縦span）。1×1が既定。
    var spanX: Int = 1
    var spanY: Int = 1

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // LayoutManager が正確な高さ（spanY 分）を指定した場合はそれを尊重する。
        // ここで正方形計算に潰すと span 配置の矩形が壊れる。
        if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        val widthSize = MeasureSpec.getSize(widthMeasureSpec)
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        // 1セル分の幅から高さを決める（2×1なら横長、1×2なら縦長、2×2なら大きい正方形）
        val cell = if (spanX > 0) widthSize / spanX else widthSize
        val heightSize = cell * spanY.coerceAtLeast(1)
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(widthSize, widthMode),
            MeasureSpec.makeMeasureSpec(heightSize, MeasureSpec.EXACTLY))
    }
}