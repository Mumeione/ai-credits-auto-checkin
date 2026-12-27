package com.example.checkin.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.widget.TextView

/**
 * 1.5.0 视觉规范：白底 + 低饱和柔和蓝主按钮。
 * 所有按钮/卡片/输入框统一从这里取色与形状，避免样式散落在 MainActivity。
 */
object UiKit {
    val PageBg = Color.WHITE
    val Blue = Color.parseColor("#5B87E0")
    val BlueDeep = Color.parseColor("#3E6FC2")
    val BlueSoft = Color.parseColor("#F1F6FE")
    val BlueLine = Color.parseColor("#DCE7FA")
    val Panel = Color.parseColor("#F8FAFF")
    val FieldBg = Color.parseColor("#F9FAFB")
    val SegBg = Color.parseColor("#F3F4F6")
    val Ink = Color.parseColor("#111827")
    val Sub = Color.parseColor("#6B7280")
    val Faint = Color.parseColor("#9CA3AF")
    val Line = Color.parseColor("#E5E7EB")
    val DashLine = Color.parseColor("#B6C8EE")
    val Danger = Color.parseColor("#DC2626")
    val DangerSoft = Color.parseColor("#FEF2F2")
    val Ok = Color.parseColor("#16A34A")
    val OkSoft = Color.parseColor("#E8F7EE")
    val Warn = Color.parseColor("#D97706")
    val WarnSoft = Color.parseColor("#FFF7ED")

    enum class Btn { PRIMARY, SOFT, OUTLINE, DANGER }

    private const val RippleDark = 0x1A000000

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    fun dpf(context: Context, value: Float): Float =
        value * context.resources.displayMetrics.density

    fun shape(
        context: Context,
        fillColor: Int,
        radiusDp: Int,
        strokeDp: Int = 0,
        strokeColor: Int = Color.TRANSPARENT,
    ): GradientDrawable = GradientDrawable().apply {
        setColor(fillColor)
        cornerRadius = dpf(context, radiusDp.toFloat())
        if (strokeDp > 0) setStroke(dp(context, strokeDp), strokeColor)
    }

    fun dashedShape(context: Context, fillColor: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(fillColor)
            cornerRadius = dpf(context, radiusDp.toFloat())
            setStroke(dp(context, 2), DashLine, dpf(context, 4f), dpf(context, 4f))
        }

    fun ripple(
        context: Context,
        fillColor: Int,
        radiusDp: Int,
        strokeDp: Int = 0,
        strokeColor: Int = Color.TRANSPARENT,
        rippleColor: Int = RippleDark,
    ): RippleDrawable = RippleDrawable(
        ColorStateList.valueOf(rippleColor),
        shape(context, fillColor, radiusDp, strokeDp, strokeColor),
        null,
    )

    /** 统一按钮文字样式；高度由调用方 LayoutParams 决定。 */
    fun styleButton(
        context: Context,
        tv: TextView,
        label: String,
        kind: Btn,
        sizeSp: Float = 14f,
        bold: Boolean = true,
    ) {
        tv.text = label
        tv.textSize = sizeSp
        tv.gravity = Gravity.CENTER
        tv.isSingleLine = true
        tv.ellipsize = TextUtils.TruncateAt.END
        tv.includeFontPadding = false
        tv.setTypeface(null, if (bold) Typeface.BOLD else Typeface.NORMAL)
        when (kind) {
            Btn.PRIMARY -> {
                tv.background = ripple(context, Blue, 15, rippleColor = 0x33FFFFFF)
                tv.setTextColor(Color.WHITE)
            }
            Btn.SOFT -> {
                tv.background = ripple(context, BlueSoft, 14, rippleColor = 0x1F5B87E0)
                tv.setTextColor(BlueDeep)
            }
            Btn.OUTLINE -> {
                tv.background = ripple(context, Color.WHITE, 14, 1, Line, 0x14000000)
                tv.setTextColor(BlueDeep)
            }
            Btn.DANGER -> {
                tv.background = ripple(context, DangerSoft, 10, rippleColor = 0x1FDC2626)
                tv.setTextColor(Danger)
            }
        }
    }

    fun button(
        context: Context,
        label: String,
        kind: Btn,
        sizeSp: Float = 14f,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        styleButton(context, this, label, kind, sizeSp)
        setOnClickListener { onClick() }
    }
}
