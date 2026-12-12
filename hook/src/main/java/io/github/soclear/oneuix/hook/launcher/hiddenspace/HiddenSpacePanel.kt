package io.github.soclear.oneuix.hook.launcher.hiddenspace

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import io.github.soclear.oneuix.hook.R
import kotlin.math.max
import kotlin.math.roundToInt
import io.github.soclear.oneuix.common.R as CommonR

/** Visual parameters copied from a live drawer icon so Hidden Space matches the drawer exactly. */
internal data class DrawerStyle(
    val columns: Int,
    val iconSizePx: Int,
    val drawablePaddingPx: Int,
    val labelSizePx: Float,
    val labelColor: Int,
    val labelTypeface: Typeface?,
    val labelMaxLines: Int,
    val shadowRadius: Float,
    val shadowDx: Float,
    val shadowDy: Float,
    val shadowColor: Int,
    val sidePaddingPx: Int,
    val titleTopPx: Int,
    val titleHeightPx: Int,
    val cellHeightPx: Int,
)

/**
 * The Hidden Space surface. A plain child of One UI Home's `AppscreenContainerView`, laid out at
 * all times (invisible while closed) so the first swipe never builds or measures anything.
 * Vertical scrolling only; no scrollbar, index or page indicator.
 */
@SuppressLint("ViewConstructor")
internal class HiddenSpacePanel(context: Context) : FrameLayout(context) {
    private val app = HiddenSpaceStore.app
    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = (v * density).roundToInt()

    val scroll = object : ScrollView(context) {
        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.className = ScrollView::class.java.name
        }
    }.apply {
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        isVerticalFadingEdgeEnabled = false
        isFillViewport = true
        clipToPadding = false
    }

    private val title = TextView(context).apply {
        setSingleLine()
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
        textDirection = View.TEXT_DIRECTION_LOCALE
        isAccessibilityHeading = true
    }

    private val grid = Grid(context)
    private val empty = TextView(context).apply {
        gravity = Gravity.CENTER
        visibility = GONE
    }
    private val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
    }

    private var style: DrawerStyle? = null
    private var entries: List<IconLoader.Entry> = emptyList()
    private var badges: Map<AppKey, Int> = emptyMap()
    private var popup: PopupWindow? = null

    init {
        clipChildren = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        content.addView(title, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        content.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        content.addView(empty, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        scroll.addView(content, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(scroll, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        applyTexts()
    }

    private fun applyTexts() {
        title.text = app.getString(CommonR.string.hiddenSpace_title)
        empty.text = app.getString(CommonR.string.hiddenSpace_empty)
        contentDescription = title.text
        accessibilityPaneTitle = title.text
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        applyTexts()
        dismissPopup()
        HiddenSpacePanelHost.requestPrepare(this, force = true)
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (!isVisible) dismissPopup()
    }

    fun dismissPopup() {
        popup?.dismiss()
        popup = null
    }

    fun applyStyle(s: DrawerStyle) {
        if (s == style) return
        style = s
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, max(s.labelSizePx * 1.9f, dp(22f).toFloat()))
        title.setTextColor(s.labelColor)
        title.typeface = Typeface.create(s.labelTypeface ?: Typeface.DEFAULT, 600, false)
        title.setShadowLayer(s.shadowRadius, s.shadowDx, s.shadowDy, s.shadowColor)
        (title.layoutParams as LinearLayout.LayoutParams).apply {
            topMargin = s.titleTopPx
            height = max(s.titleHeightPx, dp(48f))
            marginStart = s.sidePaddingPx + dp(8f)
            marginEnd = s.sidePaddingPx + dp(8f)
            bottomMargin = dp(12f)
        }
        empty.setTextColor(s.labelColor)
        empty.alpha = 0.7f
        empty.setTextSize(TypedValue.COMPLEX_UNIT_PX, s.labelSizePx * 1.15f)
        empty.typeface = s.labelTypeface
        grid.setPadding(s.sidePaddingPx, 0, s.sidePaddingPx, dp(24f))
        rebuildCells()
        requestLayout()
    }

    fun setEntries(list: List<IconLoader.Entry>, badgeCounts: Map<AppKey, Int>) {
        entries = list
        badges = badgeCounts
        rebuildCells()
    }

    fun setBottomInset(px: Int) {
        if (scroll.paddingBottom != px) scroll.setPadding(0, 0, 0, px)
    }

    fun scrollToTop() = scroll.scrollTo(0, 0)

    private fun rebuildCells() {
        val s = style ?: return
        grid.columns = s.columns
        grid.cellHeight = s.cellHeightPx
        // Reuse existing cell views; only add/remove the difference (no full rebuild).
        while (grid.childCount > entries.size) grid.removeViewAt(grid.childCount - 1)
        while (grid.childCount < entries.size) grid.addView(Cell(context))
        entries.forEachIndexed { i, e -> (grid.getChildAt(i) as Cell).bind(e, badges[e.key] ?: 0, s) }
        empty.visibility = if (entries.isEmpty()) VISIBLE else GONE
        grid.visibility = if (entries.isEmpty()) GONE else VISIBLE
    }

    // ---- cells --------------------------------------------------------------------------

    private inner class Cell(context: Context) : LinearLayout(context) {
        val icon = BadgedIcon(context)
        val label = TextView(context).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            ellipsize = TextUtils.TruncateAt.END
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        var entry: IconLoader.Entry? = null

        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isClickable = true
            isLongClickable = true
            isFocusable = true
            background = context.getDrawable(android.R.drawable.list_selector_background)?.apply { alpha = 0 }
            addView(icon)
            addView(label, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            setOnClickListener { entry?.let { launch(this, it) } }
            setOnLongClickListener {
                entry?.let { showMenu(this, it) }
                true
            }
        }

        fun bind(e: IconLoader.Entry, badge: Int, s: DrawerStyle) {
            entry = e
            icon.setImageDrawable(e.icon)
            icon.badge = badge
            (icon.layoutParams as LayoutParams).apply {
                width = s.iconSizePx; height = s.iconSizePx; bottomMargin = s.drawablePaddingPx
                topMargin = dp(4f)
            }
            label.text = e.label
            label.setTextSize(TypedValue.COMPLEX_UNIT_PX, s.labelSizePx)
            label.setTextColor(s.labelColor)
            label.typeface = s.labelTypeface
            label.maxLines = max(1, s.labelMaxLines)
            label.setShadowLayer(s.shadowRadius, s.shadowDx, s.shadowDy, s.shadowColor)
            contentDescription = if (badge > 0) "${e.label}, $badge" else e.label
        }
    }

    /** Icon with a notification-count badge in the One UI position (top end). */
    private inner class BadgedIcon(context: Context) : ImageView(context) {
        var badge = 0
            set(v) { if (field != v) { field = v; invalidate() } }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0xF2, 0x6B, 0x3A) }
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textAlign = Paint.Align.CENTER; typeface = Typeface.DEFAULT_BOLD
        }

        init { scaleType = ScaleType.FIT_CENTER; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (badge <= 0) return
            val r = width * 0.17f
            val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
            val cx = if (rtl) r else width - r
            val cy = r
            canvas.drawCircle(cx, cy, r, fill)
            text.textSize = r * 1.15f
            val s = if (badge > 99) "99+" else badge.toString()
            canvas.drawText(s, cx, cy - (text.descent() + text.ascent()) / 2, text)
        }
    }

    private fun launch(view: View, e: IconLoader.Entry) {
        runCatching {
            val la = app.getSystemService(LauncherApps::class.java)
            val bounds = Rect().also { view.getGlobalVisibleRect(it) }
            val opts = ActivityOptions.makeClipRevealAnimation(view, 0, 0, view.width, view.height).toBundle()
            la.startMainActivity(e.key.component, e.key.user, bounds, opts)
        }.onFailure { HiddenSpace.log("launch", it) }
    }

    private fun showMenu(anchor: View, e: IconLoader.Entry) {
        dismissPopup()
        anchor.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val fg = if (night) Color.rgb(0xF2, 0xF2, 0xF2) else Color.rgb(0x25, 0x25, 0x25)
        val bg = if (night) Color.argb(0xF2, 0x26, 0x26, 0x26) else Color.argb(0xF2, 0xFC, 0xFC, 0xFC)
        val menu = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8f), 0, dp(8f))
            background = GradientDrawable().apply { setColor(bg); cornerRadius = dp(26f).toFloat() }
            elevation = dp(8f).toFloat()
        }
        val window = PopupWindow(menu, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            isOutsideTouchable = true
            elevation = dp(8f).toFloat()
        }
        fun item(iconRes: Int, labelRes: Int, action: () -> Unit) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumWidth = dp(200f)
                setPadding(dp(20f), dp(12f), dp(24f), dp(12f))
                isClickable = true
                isFocusable = true
                val tv = TypedValue()
                if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
                    foreground = context.getDrawable(tv.resourceId)
                }
            }
            val iv = ImageView(context).apply {
                setImageDrawable(app.getDrawable(iconRes)?.mutate()?.also { it.setTint(fg) })
            }
            row.addView(iv, LinearLayout.LayoutParams(dp(22f), dp(22f)).apply { marginEnd = dp(16f) })
            row.addView(TextView(context).apply {
                text = app.getString(labelRes)
                setTextColor(fg)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            })
            row.setOnClickListener { window.dismiss(); action() }
            menu.addView(row)
        }
        item(R.drawable.ic_hidden_space_unhide, CommonR.string.hiddenSpace_unhideApp) {
            HiddenSpace.unhideFromPanel(e.key)
        }
        item(R.drawable.ic_hidden_space_info, CommonR.string.hiddenSpace_appInfo) {
            runCatching {
                app.getSystemService(LauncherApps::class.java).startAppDetailsActivity(
                    e.key.component, e.key.user, null, null,
                )
            }
        }
        menu.measure(MeasureSpec.UNSPECIFIED, MeasureSpec.UNSPECIFIED)
        val loc = IntArray(2).also { anchor.getLocationInWindow(it) }
        val x = (loc[0] + anchor.width / 2 - menu.measuredWidth / 2).coerceIn(dp(8f), max(dp(8f), width - menu.measuredWidth - dp(8f)))
        val above = loc[1] - menu.measuredHeight - dp(4f)
        val y = if (above > dp(24f)) above else loc[1] + anchor.height + dp(4f)
        window.showAtLocation(this, Gravity.TOP or Gravity.START, x, y)
        popup = window
    }

    // ---- grid ---------------------------------------------------------------------------

    private class Grid(context: Context) : ViewGroup(context) {
        var columns = 5
            set(v) { if (field != v) { field = max(1, v); requestLayout() } }
        var cellHeight = 0
            set(v) { if (field != v) { field = v; requestLayout() } }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = MeasureSpec.getSize(widthMeasureSpec)
            val cellW = (width - paddingLeft - paddingRight) / columns
            var tallest = cellHeight
            for (i in 0 until childCount) {
                val c = getChildAt(i)
                c.measure(
                    MeasureSpec.makeMeasureSpec(cellW, MeasureSpec.EXACTLY),
                    if (cellHeight > 0) MeasureSpec.makeMeasureSpec(cellHeight, MeasureSpec.EXACTLY)
                    else MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                )
                tallest = max(tallest, c.measuredHeight)
            }
            val rows = (childCount + columns - 1) / columns
            setMeasuredDimension(width, paddingTop + paddingBottom + rows * tallest)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val cellW = (width - paddingLeft - paddingRight) / columns
            val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
            for (i in 0 until childCount) {
                val c = getChildAt(i)
                val col = i % columns
                val row = i / columns
                val x = if (rtl) width - paddingRight - (col + 1) * cellW else paddingLeft + col * cellW
                val y = paddingTop + row * c.measuredHeight
                c.layout(x, y, x + c.measuredWidth, y + c.measuredHeight)
            }
        }
    }

    companion object {
        fun styleFallback(context: Context): DrawerStyle {
            val d = context.resources.displayMetrics.density
            val night = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
            return DrawerStyle(
                columns = 5, iconSizePx = (56 * d).roundToInt(), drawablePaddingPx = (6 * d).roundToInt(),
                labelSizePx = 12 * context.resources.configuration.fontScale * d,
                labelColor = if (night) Color.WHITE else Color.rgb(0x25, 0x25, 0x25), labelTypeface = null,
                labelMaxLines = 1, shadowRadius = 0f, shadowDx = 0f, shadowDy = 0f, shadowColor = 0,
                sidePaddingPx = (12 * d).roundToInt(), titleTopPx = (48 * d).roundToInt(),
                titleHeightPx = (56 * d).roundToInt(), cellHeightPx = 0,
            )
        }
    }
}
