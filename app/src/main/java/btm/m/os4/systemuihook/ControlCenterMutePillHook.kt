// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright 2026 btm_m
package btm.m.os4.systemuihook

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import btm.m.os4.systemuihook.ModuleLog as Log
import io.github.libxposed.api.XposedInterface.ExceptionMode
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap
import kotlin.math.roundToInt

/**
 * Gives the wide (2x1 or wider) system `mute` tile the same iOS-style capsule pill used by
 * [ControlCenterFocusModeHook]:
 * - Left circular icon button: taps through to the native mute toggle.
 * - Right label + ArrowUpDown chevron zone (or long-press): opens a ringer picker
 *   (Ring / Vibrate / Silent) rendered inside the Control Center window.
 *
 * The pill stays on the native frosted-glass card background; only the circular badge flips to
 * solid white + accent when the ringer is silent. This is a separate hook on purpose: the Focus
 * Mode pipeline stays untouched so an already-working DND pill cannot regress.
 */
internal class ControlCenterMutePillHook(private val module: XposedModule) {
    private val scheduled = Collections.newSetFromMap(WeakHashMap<Class<*>, Boolean>())
    private val installed = Collections.newSetFromMap(WeakHashMap<Class<*>, Boolean>())
    private val cardStates = WeakHashMap<ViewGroup, MuteCardState>()
    private val viewIdCache = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val cornerRadiusMethodCache = WeakHashMap<Class<*>, Method>()
    private val cornerRadiusFieldCache = WeakHashMap<Class<*>, Field>()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private var preferenceListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var activeOverlay: ActiveMuteOverlay? = null

    @Volatile private var muteWideEnabled = false

    private class MuteCardState {
        var isMuteCard: Boolean = false
        var ringerMode: Int = AudioManager.RINGER_MODE_NORMAL
        var pillApplied: Boolean = false
        var visualSignature: String? = null
        var nativeClickAction: Any? = null
        var nativeLongClickAction: Any? = null
        var lastTouchX: Float = -1f
        var overlayRow: LinearLayout? = null
        var iconCircle: FrameLayout? = null
        var iconView: ImageView? = null
        var labelView: TextView? = null
        var arrowView: ImageView? = null
    }

    private class ActiveMuteOverlay(
        val host: ViewGroup,
        val overlayRoot: FrameLayout,
        val stack: LinearLayout,
        val hiddenPanelTarget: View?,
        val collapseDeltaY: Float,
    )

    private data class RingerOption(
        val mode: Int,
        val title: String,
        val subtitle: String,
    )

    fun install(classLoader: ClassLoader, preferences: SharedPreferences) {
        syncPreferenceState(preferences)
        runCatching { classLoader.loadClass(QS_CARD_ITEM_VIEW) }.getOrNull()?.let {
            onClassLoaded(it, preferences)
        }
    }

    @Synchronized
    fun onClassLoaded(clazz: Class<*>, preferences: SharedPreferences) {
        if (clazz.name != QS_CARD_ITEM_VIEW || !scheduled.add(clazz)) return
        syncPreferenceState(preferences)
        // Never enumerate target methods inside ClassLoader.loadClass (ART crash audit).
        mainHandler.post { installCardHooks(clazz) }
    }

    private fun syncPreferenceState(preferences: SharedPreferences) {
        muteWideEnabled = readIsMuteWide(preferences)
        if (preferenceListener != null) return
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (
                key == null ||
                key == KEY_CC_TILE_LAYOUT_ENABLED ||
                key == KEY_CC_TILE_LAYOUT ||
                key == KEY_CC_TILE_LAYOUT_LANDSCAPE ||
                key == KEY_CC_TILE_LAYOUT_LANDSCAPE_ADAPTIVE
            ) {
                muteWideEnabled = readIsMuteWide(preferences)
                mainHandler.post { refreshTrackedCards() }
            }
        }
        preferenceListener = listener
        preferences.registerOnSharedPreferenceChangeListener(listener)
    }

    private fun readIsMuteWide(preferences: SharedPreferences): Boolean {
        val layout = readCcTileLayoutSettings(preferences)
        if (!layout.enabled) return false
        if (layout.tiles.any { it.id == "mute" && it.w >= 2 }) return true
        val landscape = readCcTileLayoutLandscapeSettings(preferences)
        return !landscape.adaptive && landscape.tiles.any { it.id == "mute" && it.w >= 2 }
    }

    private fun installCardHooks(clazz: Class<*>) {
        if (!installed.add(clazz)) return
        runCatching {
            method(clazz, "updateState", 3)?.let { target ->
                module.hook(target)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .setId("cc-mute-pill:card-state")
                    .intercept { chain ->
                        val result = chain.proceed()
                        val card = chain.thisObject as? ViewGroup ?: return@intercept result
                        val stateObj = chain.getArg(0)
                        val spec = field(stateObj, "spec") as? String
                        val cardState = cardStates.getOrPut(card) { MuteCardState() }
                        cardState.isMuteCard = isMuteSpec(spec)
                        cardState.ringerMode = readRingerMode(card)
                        syncPillAppearance(card, cardState)
                        if (cardState.isMuteCard && activeOverlay != null) {
                            refreshActiveOverlaySelection(card, cardState)
                        }
                        result
                    }
            }

            method(clazz, "updateBackground", 2)?.let { target ->
                module.hook(target)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .setId("cc-mute-pill:card-bg")
                    .intercept { chain ->
                        val card = chain.thisObject as? ViewGroup
                        val cardState = card?.let { cardStates[it] }
                        val tileStateObj = card?.let { field(it, "state") }
                        val stateField = tileStateObj?.let { findField(it.javaClass, "state") }
                        val suppressActiveFill = card != null &&
                            cardState != null &&
                            shouldApplyPill(card, cardState) &&
                            stateField != null &&
                            runCatching { stateField.getInt(tileStateObj) == 2 }.getOrDefault(false)
                        if (suppressActiveFill) {
                            // Keep HyperOS native frosted glass even while silent; only the circular
                            // icon badge flips to solid white + accent (same contract as Focus Mode).
                            val fieldRef = stateField
                            val stateRef = tileStateObj
                            if (fieldRef != null && stateRef != null) {
                                fieldRef.setInt(stateRef, 1)
                                try {
                                    chain.proceed()
                                } finally {
                                    fieldRef.setInt(stateRef, 2)
                                }
                            } else {
                                chain.proceed()
                            }
                        } else {
                            chain.proceed()
                        }
                    }
            }

            method(clazz, "updateCornerRadius", 0)?.let { target ->
                module.hook(target)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .setId("cc-mute-pill:card-radius")
                    .intercept { chain ->
                        val result = chain.proceed()
                        val card = chain.thisObject as? ViewGroup ?: return@intercept result
                        val cardState = cardStates[card] ?: return@intercept result
                        if (shouldApplyPill(card, cardState)) {
                            applyPillCornerRadius(card)
                        }
                        result
                    }
            }

            method(clazz, "attachListeners", 4)?.let { target ->
                module.hook(target)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .setId("cc-mute-pill:card-listeners")
                    .intercept { chain ->
                        val card = chain.thisObject as? ViewGroup
                        val rawClick = chain.getArg(0)
                        val rawLongClick = chain.getArg(3)
                        if (card != null) {
                            val cardState = cardStates.getOrPut(card) { MuteCardState() }
                            cardState.nativeClickAction = rawClick
                            cardState.nativeLongClickAction = rawLongClick
                            val wrappedClick = rawClick?.let { wrapFunction1(it, card, isLongClick = false) }
                            val wrappedLongClick = rawLongClick?.let { wrapFunction1(it, card, isLongClick = true) }
                            val args = arrayOf(
                                wrappedClick ?: rawClick,
                                chain.getArg(1),
                                chain.getArg(2),
                                wrappedLongClick ?: rawLongClick,
                            )
                            return@intercept chain.proceed(args)
                        }
                        chain.proceed()
                    }
            }

            method(clazz, "onTouchEvent", 1)?.let { target ->
                module.hook(target)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .setId("cc-mute-pill:card-touch")
                    .intercept { chain ->
                        val card = chain.thisObject as? ViewGroup
                        val event = chain.getArg(0) as? MotionEvent
                        if (card != null && event != null) {
                            if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_UP) {
                                cardStates.getOrPut(card) { MuteCardState() }.lastTouchX = event.x
                            }
                        }
                        chain.proceed()
                    }
            }

            method(clazz, "onLayout", 5)?.let { target ->
                module.hook(target)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .setId("cc-mute-pill:card-layout")
                    .intercept { chain ->
                        val result = chain.proceed()
                        val card = chain.thisObject as? ViewGroup ?: return@intercept result
                        val cardState = cardStates[card] ?: return@intercept result
                        syncPillAppearance(card, cardState)
                        if (cardState.pillApplied) {
                            layoutPillOverlay(card, cardState)
                            applyPillCornerRadius(card)
                        }
                        result
                    }
            }

            method(clazz, "onDetachedFromWindow", 0)?.let { target ->
                module.hook(target)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .setId("cc-mute-pill:card-detach")
                    .intercept { chain ->
                        val card = chain.thisObject as? ViewGroup
                        if (card != null && cardStates[card]?.isMuteCard == true) {
                            dismissRingerPicker(immediate = true)
                        }
                        chain.proceed()
                    }
            }
        }.onFailure { error ->
            installed.remove(clazz)
            HookModuleLogger.log(module, Log.WARN, "HyperChanger", "Could not install Mute pill hooks", error)
        }
    }

    private fun wrapFunction1(original: Any, card: ViewGroup, isLongClick: Boolean): Any? {
        val fnInterface = original.javaClass.interfaces.firstOrNull { iface ->
            iface.declaredMethods.any { it.name == "invoke" && it.parameterCount == 1 }
        } ?: return null
        val cardRef = WeakReference(card)
        return runCatching {
            Proxy.newProxyInstance(fnInterface.classLoader, arrayOf(fnInterface)) { _, method, args ->
                if (method.name == "invoke" && args?.size == 1) {
                    val view = cardRef.get()
                    val state = view?.let { cardStates[it] }
                    if (view != null && state != null && shouldApplyPill(view, state)) {
                        if (isLongClick) {
                            showRingerPicker(view, state)
                            return@newProxyInstance true
                        }
                        val tappedIcon = isTouchOnIconCircle(view, state)
                        if (tappedIcon) {
                            return@newProxyInstance invokeFunction1(original, args[0])
                        } else {
                            showRingerPicker(view, state)
                            return@newProxyInstance Unit
                        }
                    }
                }
                method.invoke(original, *(args ?: emptyArray()))
            }
        }.getOrNull()
    }

    private fun invokeFunction1(fn: Any?, arg: Any?): Any? {
        fn ?: return null
        val m = fn.javaClass.methods.firstOrNull { it.name == "invoke" && it.parameterCount == 1 } ?: return null
        m.isAccessible = true
        return m.invoke(fn, arg)
    }

    private fun isTouchOnIconCircle(card: ViewGroup, state: MuteCardState): Boolean {
        val x = state.lastTouchX
        if (x < 0f) return false
        val circle = state.iconCircle ?: return false
        val d = card.resources.displayMetrics.density
        val slop = 8f * d
        val rtl = card.layoutDirection == View.LAYOUT_DIRECTION_RTL
        return if (rtl) {
            x >= (circle.left - slop)
        } else {
            x <= (circle.right + slop)
        }
    }

    private fun isMuteSpec(spec: String?): Boolean {
        val s = spec?.lowercase(Locale.ROOT) ?: return false
        return s == "mute" || s == "silence" || s == "ringmode" || s == "ringermode"
    }

    private fun shouldApplyPill(card: ViewGroup, state: MuteCardState): Boolean {
        if (!state.isMuteCard) return false
        // Prefer the rendered geometry: the tile can be wide even when the saved layout entry
        // is stale or auto-filled, and a 1x1 tile must always keep its native look.
        if (card.width <= 0 || card.height <= 0) return muteWideEnabled
        return card.width >= (card.height * 1.5f)
    }

    private fun readRingerMode(card: View): Int =
        (card.context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.ringerMode
            ?: AudioManager.RINGER_MODE_NORMAL

    private fun refreshTrackedCards() {
        cardStates.entries.toList().forEach { (card, state) ->
            if (!state.isMuteCard) return@forEach
            state.ringerMode = readRingerMode(card)
            syncPillAppearance(card, state)
            runCatching { call(card, "updateBackground", false, true) }
            card.requestLayout()
            card.invalidate()
        }
    }

    private fun syncPillAppearance(card: ViewGroup, state: MuteCardState) {
        val shouldApply = shouldApplyPill(card, state)
        val scaleContent = find(card, "scale_content") as? ViewGroup
        if (!shouldApply) {
            if (state.pillApplied) {
                state.pillApplied = false
                state.visualSignature = null
                state.overlayRow?.visibility = View.GONE
                scaleContent?.let { content ->
                    for (i in 0 until content.childCount) {
                        val child = content.getChildAt(i)
                        if (child !== state.overlayRow) child.visibility = View.VISIBLE
                    }
                }
                runCatching { call(card, "updateCornerRadius") }
            }
            return
        }

        val host = scaleContent ?: card
        for (i in 0 until host.childCount) {
            val child = host.getChildAt(i)
            if (child !== state.overlayRow) child.visibility = View.INVISIBLE
        }

        val row = ensurePillOverlay(card, host, state)
        row.visibility = View.VISIBLE
        state.pillApplied = true

        val ringer = state.ringerMode
        val silent = ringer == AudioManager.RINGER_MODE_SILENT
        val locale = card.resources.configuration.locales[0] ?: Locale.getDefault()
        // onLayout runs on every scroll frame; only rebuild drawables/text when something that
        // actually affects the pill changes. Geometry is re-laid out unconditionally below.
        val signature = "$ringer|${card.width}x${card.height}|${locale.language}"
        if (state.visualSignature != signature) {
            state.visualSignature = signature

            val circle = state.iconCircle
            val iconView = state.iconView
            val labelView = state.labelView
            val arrowView = state.arrowView

            val circleBg = (circle?.background as? GradientDrawable) ?: GradientDrawable().also {
                it.shape = GradientDrawable.OVAL
                circle?.background = it
            }
            circleBg.setColor(if (silent) Color.WHITE else 0x2EFFFFFF)

            iconView?.setImageDrawable(
                CcFocusIcons.ringerDrawable(ringer, if (silent) ACCENT else Color.WHITE),
            )

            val title = ringerTitle(locale)
            val status = ringerStatus(ringer, locale)
            val text = SpannableString("$title\n$status")
            val statusStart = title.length + 1
            text.setSpan(
                RelativeSizeSpan(0.78f),
                statusStart,
                text.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            text.setSpan(
                ForegroundColorSpan(if (silent) 0xCCFFFFFF.toInt() else 0xA8FFFFFF.toInt()),
                statusStart,
                text.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            labelView?.text = text
            labelView?.setTextColor(if (silent) Color.WHITE else 0xF2FFFFFF.toInt())

            arrowView?.setImageDrawable(
                CcFocusIcons.arrowUpDownDrawable(if (silent) 0xCCFFFFFF.toInt() else 0xA8FFFFFF.toInt()),
            )
        }

        if (card.width > 0 && card.height > 0) {
            layoutPillOverlay(card, state)
            applyPillCornerRadius(card)
        }
    }

    private fun ringerTitle(locale: Locale): String = when (locale.language.lowercase(Locale.ROOT)) {
        "ja" -> "サイレント"
        "en" -> "Silent"
        else -> "静音"
    }

    private fun ringerStatus(mode: Int, locale: Locale): String {
        val lang = locale.language.lowercase(Locale.ROOT)
        return when (mode) {
            AudioManager.RINGER_MODE_SILENT -> when (lang) {
                "ja" -> "サイレント"
                "en" -> "Silent"
                else -> "已静音"
            }
            AudioManager.RINGER_MODE_VIBRATE -> when (lang) {
                "ja" -> "バイブ"
                "en" -> "Vibrate"
                else -> "振动"
            }
            else -> when (lang) {
                "ja" -> "着信音"
                "en" -> "Ring"
                else -> "响铃"
            }
        }
    }

    private fun ensurePillOverlay(card: ViewGroup, host: ViewGroup, state: MuteCardState): LinearLayout {
        state.overlayRow?.let { existing ->
            if (existing.parent === host) return existing
            (existing.parent as? ViewGroup)?.removeView(existing)
            host.addView(existing)
            return existing
        }
        val context = card.context
        val d = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).roundToInt()

        val circle = FrameLayout(context).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isClickable = false
            isFocusable = false
        }
        val icon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        circle.addView(icon, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))

        val label = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            includeFontPadding = false
            setLineSpacing(0f, 1.02f)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        val arrow = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            addView(circle)
            addView(label)
            addView(arrow)
        }
        host.addView(row, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        state.overlayRow = row
        state.iconCircle = circle
        state.iconView = icon
        state.labelView = label
        state.arrowView = arrow
        return row
    }

    private fun layoutPillOverlay(card: ViewGroup, state: MuteCardState) {
        val row = state.overlayRow ?: return
        val circle = state.iconCircle ?: return
        val icon = state.iconView ?: return
        val label = state.labelView ?: return
        val arrow = state.arrowView ?: return
        val w = card.width
        val h = card.height
        if (w <= 0 || h <= 0) return

        val d = card.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).roundToInt()

        val circleSize = minOf(dp(44), (h * 0.64f).roundToInt()).coerceAtLeast(dp(32))
        val iconSize = (circleSize * 0.46f).roundToInt().coerceAtLeast(dp(16))
        val startPad = ((h - circleSize) / 2).coerceIn(dp(10), dp(16))
        val gapAfterCircle = dp(10)
        val arrowW = dp(10)
        val arrowH = dp(15)
        val gapBeforeArrow = dp(6)
        val endPad = dp(14)

        row.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
        )
        row.layout(0, 0, w, h)

        val rtl = card.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val circleY = (h - circleSize) / 2
        val circleX = if (rtl) w - startPad - circleSize else startPad
        circle.measure(
            View.MeasureSpec.makeMeasureSpec(circleSize, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(circleSize, View.MeasureSpec.EXACTLY),
        )
        circle.layout(circleX, circleY, circleX + circleSize, circleY + circleSize)

        val iconInset = (circleSize - iconSize) / 2
        icon.measure(
            View.MeasureSpec.makeMeasureSpec(iconSize, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(iconSize, View.MeasureSpec.EXACTLY),
        )
        icon.layout(iconInset, iconInset, iconInset + iconSize, iconInset + iconSize)

        val arrowY = (h - arrowH) / 2
        val arrowX = if (rtl) endPad else w - endPad - arrowW
        arrow.measure(
            View.MeasureSpec.makeMeasureSpec(arrowW, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(arrowH, View.MeasureSpec.EXACTLY),
        )
        arrow.layout(arrowX, arrowY, arrowX + arrowW, arrowY + arrowH)

        val labelAvailW = (w - startPad - circleSize - gapAfterCircle - gapBeforeArrow - arrowW - endPad).coerceAtLeast(1)
        label.measure(
            View.MeasureSpec.makeMeasureSpec(labelAvailW, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec((h - dp(8)).coerceAtLeast(1), View.MeasureSpec.AT_MOST),
        )
        val labelW = label.measuredWidth.coerceAtMost(labelAvailW)
        val labelH = label.measuredHeight.coerceAtMost(h)
        val labelY = (h - labelH) / 2
        val labelX = if (rtl) {
            (arrowX + arrowW + gapBeforeArrow + (labelAvailW - labelW)).coerceAtLeast(0)
        } else {
            circleX + circleSize + gapAfterCircle
        }
        label.layout(labelX, labelY, labelX + labelW, labelY + labelH)
    }

    private fun applyPillCornerRadius(card: ViewGroup) {
        val h = card.height
        if (h <= 0) return
        val w = card.width
        val targetRadius = if (w > h * 1.4f) h / 2f else (26f * card.resources.displayMetrics.density)
        val clazz = card.javaClass
        runCatching {
            val radiusField = cornerRadiusFieldCache[clazz] ?: findField(clazz, "_cornerRadius")?.also {
                cornerRadiusFieldCache[clazz] = it
            }
            radiusField?.setFloat(card, targetRadius)
            val radiusMethod = cornerRadiusMethodCache[clazz] ?: method(clazz, "setCornerRadius", 1)?.also {
                cornerRadiusMethodCache[clazz] = it
            }
            radiusMethod?.invoke(card, targetRadius)
            card.invalidateOutline()
        }
    }

    // --- Ringer picker overlay (same visual language as the Focus Mode picker) ---

    private fun resolveOverlayHostAndPanelTarget(card: ViewGroup): Pair<ViewGroup, View?>? {
        val rootView = card.rootView as? ViewGroup ?: return null
        var cursor: View? = card
        var mainPanelContainer: View? = null
        while (cursor != null && cursor !== rootView) {
            val entryName = if (cursor.id != View.NO_ID) {
                runCatching { cursor.resources.getResourceEntryName(cursor.id) }.getOrNull()
            } else {
                null
            }
            if (entryName == "main_panel_container") {
                mainPanelContainer = cursor
                break
            }
            cursor = cursor.parent as? View
        }
        val mainPanelRoot = mainPanelContainer?.parent as? ViewGroup
        val windowContainer = mainPanelRoot?.parent as? ViewGroup
        if (mainPanelRoot != null && windowContainer != null) {
            return windowContainer to mainPanelRoot
        }
        var childOfRoot: View? = card
        while (childOfRoot != null && childOfRoot.parent !== rootView) {
            childOfRoot = childOfRoot.parent as? View
        }
        return rootView to childOfRoot
    }

    private fun showRingerPicker(card: ViewGroup, cardState: MuteCardState) {
        dismissRingerPicker(immediate = true)
        val (host, hiddenPanelTarget) = resolveOverlayHostAndPanelTarget(card) ?: return
        val context = card.context
        val pluginLoader = card.javaClass.classLoader
        val d = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).roundToInt()

        cardState.ringerMode = readRingerMode(card)

        val cardLoc = IntArray(2)
        val hostLoc = IntArray(2)
        card.getLocationOnScreen(cardLoc)
        host.getLocationOnScreen(hostLoc)
        val hostCenterY = hostLoc[1] + host.height / 2f
        val cardCenterY = cardLoc[1] + card.height / 2f
        val initialDeltaY = ((cardCenterY - hostCenterY) * 0.22f).coerceIn(-96f * d, 96f * d)

        val overlayRoot = FrameLayout(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            isClickable = true
            isFocusable = true
            isFocusableInTouchMode = true
            clipChildren = false
            clipToPadding = false
            alpha = 0f
            elevation = 24f * d
            setOnClickListener { dismissRingerPicker(immediate = false) }
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    dismissRingerPicker(immediate = false)
                    true
                } else {
                    false
                }
            }
        }

        val scrollView = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = false
            clipChildren = false
            clipToPadding = false
        }

        val maxCardWidth = minOf(dp(336), (host.width - dp(44)).coerceAtLeast(dp(240)))
        val stack = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(24), 0, dp(24))
            clipChildren = false
            clipToPadding = false
        }

        val locale = context.resources.configuration.locales[0] ?: Locale.getDefault()
        val useNativeMaterial = isNativeTileMaterialEnabled(pluginLoader, context)
        val options = ringerOptions(locale)
        val activeMode = cardState.ringerMode

        options.forEachIndexed { index, option ->
            val pill = buildRingerPickerRow(
                context = context,
                pluginLoader = pluginLoader,
                useNativeMaterial = useNativeMaterial,
                option = option,
                active = option.mode == activeMode,
                widthPx = maxCardWidth,
            ) {
                applyRingerMode(card, cardState, option.mode)
            }
            val lp = LinearLayout.LayoutParams(maxCardWidth, dp(72)).apply {
                if (index > 0) topMargin = dp(12)
            }
            stack.addView(pill, lp)
        }

        scrollView.addView(
            stack,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL,
            ),
        )
        overlayRoot.addView(
            scrollView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )

        updateBlurEnhanceClip(pluginLoader, overlayRoot, false)
        updateBlurEnhanceClip(pluginLoader, scrollView, false)
        updateBlurEnhanceClip(pluginLoader, stack, false)

        host.addView(
            overlayRoot,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        overlayRoot.requestFocus()

        val overlayRecord = ActiveMuteOverlay(host, overlayRoot, stack, hiddenPanelTarget, initialDeltaY)
        activeOverlay = overlayRecord
        ControlCenterOverlayBackRouter.setActiveOverlay(
            module = module,
            classLoader = card.javaClass.classLoader,
            token = overlayRecord,
            onBackDismiss = { dismissRingerPicker(immediate = false) },
            onForceClose = { dismissRingerPicker(immediate = true) },
        )

        hiddenPanelTarget?.let { target ->
            target.animate().cancel()
            target.pivotX = target.width / 2f
            target.pivotY = target.height / 2f
            target.animate()
                .alpha(0f)
                .scaleX(0.95f)
                .scaleY(0.95f)
                .setDuration(180L)
                .setInterpolator(DecelerateInterpolator())
                .withEndAction {
                    if (activeOverlay === overlayRecord) {
                        target.visibility = View.INVISIBLE
                    }
                }
                .start()
        }

        stack.scaleX = 0.88f
        stack.scaleY = 0.88f
        stack.translationY = initialDeltaY
        overlayRoot.animate()
            .alpha(1f)
            .setDuration(200L)
            .setInterpolator(DecelerateInterpolator())
            .start()
        stack.animate()
            .scaleX(1f)
            .scaleY(1f)
            .translationY(0f)
            .setDuration(240L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun ringerOptions(locale: Locale): List<RingerOption> {
        val lang = locale.language.lowercase(Locale.ROOT)
        return when (lang) {
            "ja" -> listOf(
                RingerOption(AudioManager.RINGER_MODE_NORMAL, "着信音", "すべての音を通常再生"),
                RingerOption(AudioManager.RINGER_MODE_VIBRATE, "バイブ", "着信と通知をバイブに"),
                RingerOption(AudioManager.RINGER_MODE_SILENT, "サイレント", "着信音と通知を消音"),
            )
            "en" -> listOf(
                RingerOption(AudioManager.RINGER_MODE_NORMAL, "Ring", "Play all sounds normally"),
                RingerOption(AudioManager.RINGER_MODE_VIBRATE, "Vibrate", "Calls and alerts vibrate"),
                RingerOption(AudioManager.RINGER_MODE_SILENT, "Silent", "Mute ringtones and alerts"),
            )
            else -> listOf(
                RingerOption(AudioManager.RINGER_MODE_NORMAL, "响铃", "所有声音正常播放"),
                RingerOption(AudioManager.RINGER_MODE_VIBRATE, "振动", "来电与通知改为振动"),
                RingerOption(AudioManager.RINGER_MODE_SILENT, "静音", "铃声与通知全部静音"),
            )
        }
    }

    private fun applyRingerMode(card: ViewGroup, state: MuteCardState, mode: Int) {
        val audio = card.context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (audio != null && runCatching { audio.setRingerMode(mode) }.isSuccess) {
            // Read back instead of trusting the request: DND / policy can refuse a ringer change
            // without throwing, and the pill must show what the device actually did.
            state.ringerMode = runCatching { audio.ringerMode }.getOrDefault(mode)
            syncPillAppearance(card, state)
        } else {
            HookModuleLogger.log(
                module,
                Log.WARN,
                "HyperChanger",
                "Could not set ringer mode to $mode; falling back to native tile click",
            )
            if (mode == AudioManager.RINGER_MODE_SILENT || mode == AudioManager.RINGER_MODE_NORMAL) {
                runCatching { invokeFunction1(state.nativeClickAction, card) }
            }
        }
        dismissRingerPicker(immediate = false)
    }

    private fun buildRingerPickerRow(
        context: Context,
        pluginLoader: ClassLoader?,
        useNativeMaterial: Boolean,
        option: RingerOption,
        active: Boolean,
        widthPx: Int,
        onClick: () -> Unit,
    ): FrameLayout {
        val d = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).roundToInt()
        val cornerRadiusPx = 36f * d

        val pill = FrameLayout(context).apply {
            isClickable = true
            isFocusable = true
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
                }
            }
            setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(90L).start()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        v.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                }
                false
            }
            setOnClickListener { onClick() }
        }

        val nativeMaterialApplied = useNativeMaterial && applyNativeTileMaterial(pluginLoader, pill, active)
        if (!nativeMaterialApplied) {
            pill.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = cornerRadiusPx
                if (active) {
                    setColor(0xF0FFFFFF.toInt())
                    setStroke(dp(1), 0x4DFFFFFF)
                } else {
                    setColor(0x36FFFFFF)
                    setStroke(dp(1), 0x42FFFFFF)
                }
            }
        }

        val iconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageDrawable(
                CcFocusIcons.ringerDrawable(option.mode, if (active) ACCENT else Color.WHITE),
            )
        }
        pill.addView(
            iconView,
            FrameLayout.LayoutParams(dp(24), dp(24), Gravity.START or Gravity.CENTER_VERTICAL).apply {
                marginStart = dp(24)
            },
        )

        val textColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        val titleView = TextView(context).apply {
            text = option.title
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(if (active) 0xFF1C1C1E.toInt() else 0xF5FFFFFF.toInt())
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        textColumn.addView(titleView)

        if (option.subtitle.isNotBlank()) {
            val subtitleView = TextView(context).apply {
                text = option.subtitle
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
                setTextColor(if (active) 0x991C1C1E.toInt() else 0xB8FFFFFF.toInt())
                gravity = Gravity.CENTER
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
                setPadding(0, dp(2), 0, 0)
            }
            textColumn.addView(subtitleView)
        }

        val horizontalSafeMargin = dp(64).coerceAtMost((widthPx * 0.24f).roundToInt())
        pill.addView(
            textColumn,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ).apply {
                marginStart = horizontalSafeMargin
                marginEnd = horizontalSafeMargin
            },
        )

        return pill
    }

    private fun isNativeTileMaterialEnabled(pluginLoader: ClassLoader?, context: Context): Boolean {
        val loader = pluginLoader ?: return false
        return runCatching {
            val utilsClass = loader.loadClass("miui.systemui.controlcenter.utils.ControlCenterUtils")
            val m = utilsClass.getMethod("getBackgroundMaterialOpenedWithoutSuperPower", Context::class.java)
            (m.invoke(null, context) as? Boolean) == true
        }.getOrDefault(false)
    }

    private fun applyNativeTileMaterial(pluginLoader: ClassLoader?, view: View, active: Boolean): Boolean {
        val loader = pluginLoader ?: return false
        return runCatching {
            val blurCompatClass = loader.loadClass("miui.systemui.util.MiBlurCompat")
            val blendTokenClass = loader.loadClass("miui.systemui.util.MiuiColorBlendToken")
            val bgStyleClass = loader.loadClass("miui.systemui.util.MiBackgroundStyle")

            val blendInstance = blendTokenClass.getField("INSTANCE").get(null)
            val bgStyleInstance = bgStyleClass.getField("INSTANCE").get(null)

            val colorTokenMethod = if (active) {
                "getCC_TILE_ON_BLEND_COLORS"
            } else {
                "getCC_TILE_DEFAULT_BLEND_COLORS"
            }
            val glassTokenMethod = if (active) {
                "getACTIVATED_GLASS_TOKEN"
            } else {
                "getDEFAULT_GLASS_TOKEN"
            }
            val colorToken = blendTokenClass.getMethod(colorTokenMethod).invoke(blendInstance) ?: return false
            val glassToken = bgStyleClass.getMethod(glassTokenMethod).invoke(bgStyleInstance) ?: return false

            view.background = null
            val setBlurMode = blurCompatClass.getMethod("setMiViewBlurModeCompat", View::class.java, Int::class.javaPrimitiveType)
            setBlurMode.invoke(null, view, 1)

            val setStyle = bgStyleClass.methods.firstOrNull {
                it.name == "setMiBackgroundStyle" && it.parameterCount == 3
            } ?: return false
            setStyle.invoke(null, view, colorToken, glassToken)
            true
        }.getOrDefault(false)
    }

    private fun updateBlurEnhanceClip(pluginLoader: ClassLoader?, viewGroup: ViewGroup, clip: Boolean) {
        val loader = pluginLoader ?: return
        runCatching {
            val utilsClass = loader.loadClass("miui.systemui.controlcenter.utils.ControlCenterUtils")
            val instance = utilsClass.getField("INSTANCE").get(null)
            val m = utilsClass.methods.firstOrNull {
                it.name == "updateBlurEnhanceClip" && it.parameterCount == 2
            } ?: return
            m.invoke(instance, viewGroup, clip)
        }
    }

    private fun refreshActiveOverlaySelection(card: ViewGroup, cardState: MuteCardState) {
        if (activeOverlay == null) return
        cardState.ringerMode = readRingerMode(card)
        syncPillAppearance(card, cardState)
    }

    private fun dismissRingerPicker(immediate: Boolean) {
        val current = activeOverlay ?: return
        activeOverlay = null
        ControlCenterOverlayBackRouter.clearActiveOverlay(current)
        current.overlayRoot.animate().cancel()
        current.stack.animate().cancel()
        current.hiddenPanelTarget?.let { target ->
            target.animate().cancel()
            target.visibility = View.VISIBLE
            if (immediate) {
                target.alpha = 1f
                target.scaleX = 1f
                target.scaleY = 1f
            } else {
                target.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(180L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            }
        }
        if (immediate) {
            runCatching { current.host.removeView(current.overlayRoot) }
            return
        }
        current.stack.animate()
            .scaleX(0.90f)
            .scaleY(0.90f)
            .translationY(current.collapseDeltaY)
            .setDuration(150L)
            .setInterpolator(DecelerateInterpolator())
            .start()
        current.overlayRoot.animate()
            .alpha(0f)
            .setDuration(150L)
            .withEndAction {
                runCatching { current.host.removeView(current.overlayRoot) }
            }
            .start()
    }

    private fun find(view: View, name: String): View? {
        val id = viewIdCache.getOrPut(name) {
            view.resources.getIdentifier(name, "id", PLUGIN_PACKAGE)
        }
        return if (id != 0) view.findViewById(id) else null
    }

    private fun field(target: Any?, name: String): Any? =
        target?.let { findField(it.javaClass, name)?.get(it) }

    private fun findField(clazz: Class<*>, name: String): Field? =
        generateSequence(clazz) { it.superclass }
            .mapNotNull { runCatching { it.getDeclaredField(name).apply { isAccessible = true } }.getOrNull() }
            .firstOrNull()

    private fun method(clazz: Class<*>, name: String, count: Int): Method? =
        generateSequence(clazz) { it.superclass }
            .mapNotNull { type -> type.declaredMethods.firstOrNull { it.name == name && it.parameterCount == count } }
            .firstOrNull()
            ?.apply { isAccessible = true }

    private fun call(target: Any?, name: String, vararg args: Any): Any? {
        target ?: return null
        val m = generateSequence(target.javaClass) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .firstOrNull { m ->
                m.name == name && m.parameterCount == args.size && m.parameterTypes.zip(args).all { (type, arg) ->
                    type.isInstance(arg) ||
                        (type == Int::class.javaPrimitiveType && arg is Int) ||
                        (type == Float::class.javaPrimitiveType && arg is Float) ||
                        (type == Boolean::class.javaPrimitiveType && arg is Boolean)
                }
            } ?: return null
        return m.apply { isAccessible = true }.invoke(target, *args)
    }

    companion object {
        private const val PLUGIN_PACKAGE = "miui.systemui.plugin"
        private const val QS_CARD_ITEM_VIEW = "miui.systemui.controlcenter.qs.tileview.QSCardItemView"
        private val ACCENT = 0xFF5E5CE6.toInt()
    }
}
