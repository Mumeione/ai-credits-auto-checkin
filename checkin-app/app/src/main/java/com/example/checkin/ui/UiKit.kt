package com.example.checkin.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.widget.TextView
import androidx.core.content.ContextCompat

/**
 * 2.0 视觉规范（方案 A「分页钱包」）：
 * - WorkBuddy 用绿色、Trae 用蓝色，浅底 + 渐变主卡 + 圆角白色账号卡；
 * - 所有按钮/卡片/弹层统一从这里取色与形状，避免样式散落在 Activity。
 */
object UiKit {
    // ---------- 基础中性色 ----------
    val PageBg = Color.parseColor("#F4F6FB")
    val Ink = Color.parseColor("#0F1B33")
    val Sub = Color.parseColor("#5D6B85")
    val Faint = Color.parseColor("#93A0B8")
    val Line = Color.parseColor("#E7ECF5")
    val Hair = Color.parseColor("#EEF2F7")
    val SegBg = Color.parseColor("#E8EDF6")
    val Panel = Color.parseColor("#F8FAFD")
    val FieldBg = Color.parseColor("#F7F9FC")

    // ---------- WorkBuddy：绿色 ----------
    val Wb = Color.parseColor("#119C7E")
    val WbDeep = Color.parseColor("#0A7359")
    val WbSoft = Color.parseColor("#E7F7F1")
    val WbLine = Color.parseColor("#CDEBE0")
    val WbGradStart = Color.parseColor("#0A7A5F")
    val WbGradEnd = Color.parseColor("#17A98C")

    // ---------- Trae：蓝色 ----------
    val Trae = Color.parseColor("#4C7FE0")
    val TraeDeep = Color.parseColor("#2F5FBF")
    val TraeSoft = Color.parseColor("#EDF3FF")
    val TraeLine = Color.parseColor("#DCE7FA")
    val TraeGradStart = Color.parseColor("#2C59C0")
    val TraeGradEnd = Color.parseColor("#6E9BEF")

    // 兼容旧命名（授权流程弹窗等沿用蓝色系）
    val Blue = Trae
    val BlueDeep = TraeDeep
    val BlueSoft = TraeSoft
    val BlueLine = TraeLine

    // ---------- 语义色 ----------
    val Ok = Color.parseColor("#16A34A")
    val OkSoft = Color.parseColor("#E9F8EF")
    val Warn = Color.parseColor("#D97706")
    val WarnInk = Color.parseColor("#B45309")
    val WarnSoft = Color.parseColor("#FEF0D6")
    val Danger = Color.parseColor("#DC2626")
    val DangerInk = Color.parseColor("#B91C1C")
    val DangerSoft = Color.parseColor("#FEF2F2")
    val DangerCard = Color.parseColor("#FFF8F7")
    val DangerCardLine = Color.parseColor("#F6D6D1")
    val DangerBtnLine = Color.parseColor("#F0B8B0")
    val DangerAvatarBg = Color.parseColor("#FEE7E5")
    val DangerHintBg = Color.parseColor("#FDECEA")
    val DangerTagBg = Color.parseColor("#FEE2E2")
    val DangerIconStroke = Color.parseColor("#F8E0DC")
    val DangerSubInk = Color.parseColor("#A15A55")
    val DotWarn = Color.parseColor("#E39A2D")
    val DotIdle = Color.parseColor("#B6C0D2")
    val BadgeUnknown = Color.parseColor("#C3CCDC")
    val HandleBg = Color.parseColor("#D8DFEA")
    val CloseBg = Color.parseColor("#F3F5F9")
    val SwitchTrackOff = Color.parseColor("#D9E0EC")
    val WarnChipBg = Color.parseColor("#FFF1D6")
    val WarnChipInk = Color.parseColor("#8A4B00")

    /** 单个平台的视觉配色（绿 = WorkBuddy，蓝 = Trae）。 */
    data class Accent(
        val main: Int,
        val deep: Int,
        val soft: Int,
        val line: Int,
        val gradStart: Int,
        val gradEnd: Int,
        val letter: String,
        val name: String,
    )

    val TraeAccent = Accent(Trae, TraeDeep, TraeSoft, TraeLine, TraeGradStart, TraeGradEnd, "T", "Trae")
    val WbAccent = Accent(Wb, WbDeep, WbSoft, WbLine, WbGradStart, WbGradEnd, "W", "WorkBuddy")

    fun accent(isTrae: Boolean): Accent = if (isTrae) TraeAccent else WbAccent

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

    /** 左上→右下的线性渐变（主卡背景）。 */
    fun gradient(
        context: Context,
        startColor: Int,
        endColor: Int,
        radiusDp: Int,
    ): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        intArrayOf(startColor, endColor),
    ).apply {
        cornerRadius = dpf(context, radiusDp.toFloat())
    }

    /** 仅顶部两角圆角的白色弹层背景。 */
    fun topRoundedShape(context: Context, fillColor: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(fillColor)
            val r = dpf(context, radiusDp.toFloat())
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }

    fun dashedShape(context: Context, fillColor: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(fillColor)
            cornerRadius = dpf(context, radiusDp.toFloat())
            setStroke(dp(context, 2), BlueLine, dpf(context, 4f), dpf(context, 4f))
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

    /** 取矢量图标并按指定颜色着色、限定 dp 尺寸（用于 compound drawable / ImageView）。 */
    fun icon(context: Context, resId: Int, color: Int, sizeDp: Int): Drawable? {
        val d = ContextCompat.getDrawable(context, resId)?.mutate() ?: return null
        d.setTint(color)
        val px = dp(context, sizeDp)
        d.setBounds(0, 0, px, px)
        return d
    }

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
                tv.background = ripple(context, BlueSoft, 14, rippleColor = 0x1F4C7FE0)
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
