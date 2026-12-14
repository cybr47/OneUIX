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
    private var folders: List<FolderEntry> = emptyList()
    private var badges: Map<AppKey, Int> = emptyMap()
    /** The open folder, if any. */
    private var popup: PopupWindow? = null
    /** A long-press menu (may sit above an open folder). */
    private var menuPopup: PopupWindow? = null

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
        menuPopup?.dismiss()
        menuPopup = null
        popup?.dismiss()
        popup = null
        openFolderId = null
        folderGrid = null
        folderTitle = null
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

    /** A hidden drawer folder: its launcher id, title and launchable members in rank order. */
    class FolderEntry(val id: Int, val title: CharSequence, val apps: List<IconLoader.Entry>)

    fun setEntries(list: List<IconLoader.Entry>, folderList: List<FolderEntry>, badgeCounts: Map<AppKey, Int>) {
        entries = list
        folders = folderList
        badges = badgeCounts
        rebuildCells()
        // Keep an open folder in step (e.g. an app was uninstalled); close it if the folder is gone.
        openFolderId?.let { id ->
            val f = folderList.firstOrNull { it.id == id }
            if (f == null) dismissPopup() else folderGrid?.let { bindFolderGrid(it, f) }
        }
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
        // Folders first (as One UI's drawer shows them at their rank, Hidden Space lists them on top),
        // then apps in label order.
        val total = folders.size + entries.size
        while (grid.childCount > total) grid.removeViewAt(grid.childCount - 1)
        while (grid.childCount < total) grid.addView(Cell(context))
        folders.forEachIndexed { i, f -> (grid.getChildAt(i) as Cell).bindFolder(f, s) }
        entries.forEachIndexed { i, e -> (grid.getChildAt(folders.size + i) as Cell).bind(e, badges[e.key] ?: 0, s) }
        empty.visibility = if (total == 0) VISIBLE else GONE
        grid.visibility = if (total == 0) GONE else VISIBLE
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
        var folder: FolderEntry? = null
        /** Inside an open folder popup: long-press offers App info only. */
        var inFolder = false

        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isClickable = true
            isLongClickable = true
            isFocusable = true
            background = context.getDrawable(android.R.drawable.list_selector_background)?.apply { alpha = 0 }
            addView(icon)
            addView(label, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            setOnClickListener {
                folder?.let { openFolder(this, it) } ?: entry?.let {
                    launch(this, it)
                    if (inFolder) dismissPopup()
                }
            }
            setOnLongClickListener {
                folder?.let { showFolderMenu(this, it) } ?: entry?.let { showMenu(this, it, inFolder) }
                true
            }
        }

        fun bind(e: IconLoader.Entry, badge: Int, s: DrawerStyle, labelColor: Int = s.labelColor, shadow: Boolean = true) {
            entry = e
            folder = null
            icon.setImageDrawable(e.icon)
            icon.badge = badge
            applyCellStyle(s, labelColor, shadow)
            label.text = e.label
            contentDescription = if (badge > 0) "${e.label}, $badge" else e.label
        }

        fun bindFolder(f: FolderEntry, s: DrawerStyle) {
            entry = null
            folder = f
            icon.badge = 0
            icon.setImageDrawable(FolderPreview(f.apps.take(4).map { it.icon }, night()))
            applyCellStyle(s, s.labelColor, true)
            label.text = f.title.ifBlank { app.getString(CommonR.string.hiddenSpace_folder) }
            contentDescription = label.text
        }

        private fun applyCellStyle(s: DrawerStyle, labelColor: Int, shadow: Boolean) {
            (icon.layoutParams as LayoutParams).apply {
                width = s.iconSizePx; height = s.iconSizePx; bottomMargin = s.drawablePaddingPx
                topMargin = dp(4f)
            }
            label.setTextSize(TypedValue.COMPLEX_UNIT_PX, s.labelSizePx)
            label.setTextColor(labelColor)
            label.typeface = s.labelTypeface
            label.maxLines = max(1, s.labelMaxLines)
            if (shadow) label.setShadowLayer(s.shadowRadius, s.shadowDx, s.shadowDy, s.shadowColor)
            else label.setShadowLayer(0f, 0f, 0f, 0)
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

    private fun night() =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun popupFg() = if (night()) Color.rgb(0xF2, 0xF2, 0xF2) else Color.rgb(0x25, 0x25, 0x25)
    private fun popupBg() = if (night()) Color.argb(0xF2, 0x26, 0x26, 0x26) else Color.argb(0xF2, 0xFC, 0xFC, 0xFC)

    private fun showMenu(anchor: View, e: IconLoader.Entry, inFolder: Boolean) =
        showActions(anchor, buildList {
            // Apps inside a hidden folder belong to the folder: unhide the folder instead.
            if (!inFolder) add(Action(R.drawable.ic_hidden_space_unhide, CommonR.string.hiddenSpace_unhideApp) {
                HiddenSpace.unhideFromPanel(e.key)
            })
            add(Action(R.drawable.ic_hidden_space_info, CommonR.string.hiddenSpace_appInfo) {
                runCatching {
                    app.getSystemService(LauncherApps::class.java).startAppDetailsActivity(
                        e.key.component, e.key.user, null, null,
                    )
                }
            })
        })

    private fun showFolderMenu(anchor: View, f: FolderEntry) = showActions(anchor, listOf(
        Action(R.drawable.ic_hidden_space_unhide, CommonR.string.hiddenSpace_unhideFolder) {
            HiddenSpace.unhideFolderFromPanel(f.id)
        },
    ))

    private class Action(val iconRes: Int, val labelRes: Int, val run: () -> Unit)

    /** One UI-style context menu. Stacks above an open folder popup rather than replacing it. */
    private fun showActions(anchor: View, actions: List<Action>) {
        menuPopup?.dismiss()
        anchor.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        val fg = popupFg()
        val bg = popupBg()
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
        for (a in actions) item(a.iconRes, a.labelRes) {
            dismissPopup()
            a.run()
        }
        menu.measure(MeasureSpec.UNSPECIFIED, MeasureSpec.UNSPECIFIED)
        val loc = IntArray(2).also { anchor.getLocationInWindow(it) }
        val x = (loc[0] + anchor.width / 2 - menu.measuredWidth / 2).coerceIn(dp(8f), max(dp(8f), width - menu.measuredWidth - dp(8f)))
        val above = loc[1] - menu.measuredHeight - dp(4f)
        val y = if (above > dp(24f)) above else loc[1] + anchor.height + dp(4f)
        window.showAtLocation(this, Gravity.TOP or Gravity.START, x, y)
        menuPopup = window
    }

    // ---- folder popup -------------------------------------------------------------------

    private var openFolderId: Int? = null
    private var folderGrid: Grid? = null
    private var folderTitle: TextView? = null

    /** One UI-style open folder: a rounded card with the title and the folder's apps. */
    private fun openFolder(anchor: View, f: FolderEntry) {
        dismissPopup()
        val s = style ?: return
        val fg = popupFg()
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { setColor(popupBg()); cornerRadius = dp(28f).toFloat() }
            elevation = dp(8f).toFloat()
            setPadding(dp(12f), dp(20f), dp(12f), dp(16f))
            clipToOutline = true
            accessibilityPaneTitle = f.title
        }
        val titleView = TextView(context).apply {
            setSingleLine()
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setTextColor(fg)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, max(s.labelSizePx * 1.45f, dp(17f).toFloat()))
            typeface = Typeface.create(s.labelTypeface ?: Typeface.DEFAULT, 600, false)
            isAccessibilityHeading = true
            setPadding(dp(12f), 0, dp(12f), dp(12f))
        }
        val g = Grid(context).apply { columns = 4 }
        val inner = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(g, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        card.addView(titleView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        card.addView(inner, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        folderGrid = g
        folderTitle = titleView
        openFolderId = f.id
        bindFolderGrid(g, f)

        val margin = dp(24f)
        val cardWidth = (width - 2 * margin).coerceAtMost(dp(420f)).coerceAtLeast(dp(200f))
        val maxHeight = (height * 0.7f).roundToInt()
        card.measure(
            MeasureSpec.makeMeasureSpec(cardWidth, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST),
        )
        val window = PopupWindow(card, cardWidth, card.measuredHeight.coerceAtMost(maxHeight), true).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            isOutsideTouchable = true
            elevation = dp(8f).toFloat()
            animationStyle = android.R.style.Animation_Dialog
            setOnDismissListener {
                if (popup === this) { popup = null; openFolderId = null; folderGrid = null; folderTitle = null }
                menuPopup?.dismiss()
            }
        }
        anchor.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        window.showAtLocation(this, Gravity.CENTER, 0, 0)
        // Dim the Hidden Space behind the folder, as One UI does.
        runCatching {
            val root = window.contentView.rootView
            val lp = root.layoutParams as android.view.WindowManager.LayoutParams
            lp.flags = lp.flags or android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND
            lp.dimAmount = 0.35f
            context.getSystemService(android.view.WindowManager::class.java).updateViewLayout(root, lp)
        }
        popup = window
    }

    private fun bindFolderGrid(g: Grid, f: FolderEntry) {
        val s = style ?: return
        folderTitle?.text = f.title.ifBlank { app.getString(CommonR.string.hiddenSpace_folder) }
        while (g.childCount > f.apps.size) g.removeViewAt(g.childCount - 1)
        while (g.childCount < f.apps.size) g.addView(Cell(context).apply { inFolder = true })
        // Folder cards are opaque surfaces: use the popup text colour, without the wallpaper shadow.
        f.apps.forEachIndexed { i, e -> (g.getChildAt(i) as Cell).bind(e, badges[e.key] ?: 0, s, popupFg(), shadow = false) }
    }

    // ---- folder icon --------------------------------------------------------------------

    /**
     * One UI folder icon: a rounded-square plate with up to four app icons in a 2x2 grid.
     * Drawn from the members' own icons, so it matches the theme's icon shapes.
     */
    private class FolderPreview(private val icons: List<android.graphics.drawable.Drawable>, night: Boolean) :
        android.graphics.drawable.Drawable() {
        private val plate = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (night) Color.argb(0x66, 0xFF, 0xFF, 0xFF) else Color.argb(0x99, 0xFF, 0xFF, 0xFF)
        }
        private val rect = android.graphics.RectF()

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            rect.set(b)
            val radius = b.width() * 0.3f
            canvas.drawRoundRect(rect, radius, radius, plate)
            val pad = b.width() * 0.14f
            val gap = b.width() * 0.06f
            val cell = (b.width() - 2 * pad - gap) / 2f
            icons.forEachIndexed { i, d ->
                val col = i % 2
                val row = i / 2
                val l = b.left + pad + col * (cell + gap)
                val t = b.top + pad + row * (cell + gap)
                val saved = d.bounds.let { Rect(it) }
                d.setBounds(l.roundToInt(), t.roundToInt(), (l + cell).roundToInt(), (t + cell).roundToInt())
                d.draw(canvas)
                d.bounds = saved
            }
        }

        override fun setAlpha(alpha: Int) { plate.alpha = alpha }
        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) { plate.colorFilter = colorFilter }
        @Deprecated("Deprecated in Java")
        override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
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
            // The launcher's own cell height is only a minimum: the label must never be clipped,
            // whatever the icon view reported (One UI 9 icon views can be shorter than icon + label).
            var tallest = cellHeight
            for (i in 0 until childCount) {
                val c = getChildAt(i)
                c.measure(
                    MeasureSpec.makeMeasureSpec(cellW, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                )
                tallest = max(tallest, c.measuredHeight)
            }
            for (i in 0 until childCount) {
                getChildAt(i).measure(
                    MeasureSpec.makeMeasureSpec(cellW, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(tallest, MeasureSpec.EXACTLY),
                )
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
