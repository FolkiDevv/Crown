package io.nekohasekai.sagernet.update

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout

/**
 * The button row of [UpdateActivity]: one line while its buttons fit, one button per line (aligned to the end) when
 * they do not, as AlertDialog stacks its buttons. A narrow screen with Russian labels cut off the third button.
 */
class StackingButtonBar @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    LinearLayout(context, attrs) {

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val available = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        var wanted = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == View.GONE) continue
            child.measure(MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED), heightMeasureSpec)
            val params = child.layoutParams as LayoutParams
            wanted += child.measuredWidth + params.leftMargin + params.rightMargin
        }
        // Set only when it changes: each change asks for another layout pass.
        val stacked = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED && wanted > available
        val wantedOrientation = if (stacked) VERTICAL else HORIZONTAL
        if (orientation != wantedOrientation) orientation = wantedOrientation
        // As setGravity stores them (an axis left out becomes START or TOP), so an unchanged one compares equal.
        val wantedGravity = if (stacked) Gravity.END or Gravity.TOP else Gravity.START or Gravity.CENTER_VERTICAL
        if (gravity != wantedGravity) gravity = wantedGravity
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
