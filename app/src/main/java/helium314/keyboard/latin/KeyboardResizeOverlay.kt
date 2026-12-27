// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.content.edit
import helium314.keyboard.keyboard.KeyboardSwitcher
import helium314.keyboard.latin.settings.Defaults
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.settings.createPrefKeyForBooleanSettings
import helium314.keyboard.latin.settings.findIndexOfDefaultSetting
import helium314.keyboard.latin.utils.prefs
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Keystone's keyboard resize mode, in the shape of SwiftKey's (Oscar's
 * order, 2026-12-27, from his photo): a frame over the keyboard with a
 * grip at the top, Reset and OK pills at the bottom. Dragging the top
 * strip up or down rewrites the same height-scale preference the
 * Appearance slider writes, and the keyboard rebuilds under the frame.
 *
 * The drag is measured in raw screen coordinates: growing the keyboard
 * grows the IME window upward, which would move this view's own top
 * edge mid-drag and corrupt local coordinates (the keyboard would
 * fight the finger). Raw Y does not move when the window does.
 */
@SuppressLint("ViewConstructor")
class KeyboardResizeOverlay(context: Context) : FrameLayout(context) {

    private val density = context.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()

    private val percentLabel = TextView(context).apply {
        setTextColor(Color.WHITE)
        textSize = 17f
        setShadowLayer(4f, 0f, 1f, Color.BLACK)
        gravity = Gravity.CENTER
    }
    private var currentScale = 1f

    private var dragging = false
    private var dragStartRawY = 0f
    private var dragStartScale = 1f
    private var dragStartHeightPx = 0
    private var lastAppliedScale = -1f
    private var lastApplyAtMs = 0L

    val isShowing: Boolean get() = visibility == View.VISIBLE

    init {
        visibility = View.GONE
        isClickable = true
        setBackgroundColor(Color.argb(0x59, 0, 0, 0))
        val frameColor = Color.rgb(0x3D, 0x7B, 0xF2)

        val border = View(context).apply {
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setStroke(dp(2), frameColor)
                cornerRadius = dp(6).toFloat()
            }
        }
        addView(border, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT).apply {
            setMargins(dp(5), dp(5), dp(5), dp(5))
        })

        val grip = View(context).apply {
            background = GradientDrawable().apply {
                setColor(frameColor)
                cornerRadius = dp(3).toFloat()
            }
        }
        addView(grip, LayoutParams(dp(56), dp(6)).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = dp(10)
        })

        addView(percentLabel, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = dp(24)
        })

        addView(pillButton(context.getString(R.string.resize_reset)) { resetToDefault() },
            LayoutParams(dp(116), dp(46)).apply {
                gravity = Gravity.BOTTOM or Gravity.START
                setMargins(dp(26), 0, 0, dp(20))
            })
        addView(pillButton(context.getString(android.R.string.ok)) {
            KeyboardSwitcher.getInstance().hideKeyboardResizeOverlay()
        }, LayoutParams(dp(116), dp(46)).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            setMargins(0, 0, dp(26), dp(20))
        })
    }

    private fun pillButton(text: String, onClick: () -> Unit): Button {
        return Button(context).apply {
            this.text = text
            textSize = 16f
            setTextColor(Color.rgb(0x22, 0x22, 0x22))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(23).toFloat()
            }
            setOnClickListener { onClick() }
        }
    }

    fun showOverlay() {
        currentScale = readScale()
        lastAppliedScale = currentScale
        updateLabel()
        visibility = View.VISIBLE
    }

    fun hideOverlay() {
        dragging = false
        visibility = View.GONE
    }

    private fun isLandscape() =
        resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    private fun scaleKey(): String {
        val index = findIndexOfDefaultSetting(isLandscape())
        return createPrefKeyForBooleanSettings(Settings.PREF_KEYBOARD_HEIGHT_SCALE_PREFIX, index, 1)
    }

    private fun readScale(): Float =
        Settings.readHeightScale(context.prefs(), isLandscape(), Settings.getValues().mScreenProfile)

    private fun defaultScale(): Float {
        val index = findIndexOfDefaultSetting(isLandscape())
        val defaults = if (Settings.getValues().mScreenProfile.isLarge())
            Defaults.PREF_UNFOLDED_KEYBOARD_HEIGHT_SCALE else Defaults.PREF_KEYBOARD_HEIGHT_SCALE
        return defaults[index]
    }

    private fun applyScale(value: Float, force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && (now - lastApplyAtMs < 120 || abs(value - lastAppliedScale) < 0.005f)) return
        lastAppliedScale = value
        lastApplyAtMs = now
        currentScale = value
        // the same key the Appearance slider writes; the Settings
        // singleton reloads its values on any preference change, and
        // reloadKeyboard rebuilds the keys at the new height
        context.prefs().edit { putFloat(scaleKey(), value) }
        KeyboardSwitcher.getInstance().reloadKeyboard()
        updateLabel()
    }

    private fun resetToDefault() {
        applyScale(defaultScale(), force = true)
    }

    private fun updateLabel() {
        percentLabel.text = "${(currentScale * 100).roundToInt()}%"
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // only the top strip drags; the rest of the frame just
                // swallows touches so the keys underneath stay dead
                if (event.y < dp(72)) {
                    val kbHeight = KeyboardSwitcher.getInstance().mainKeyboardView?.height ?: 0
                    if (kbHeight > 0) {
                        dragging = true
                        dragStartRawY = event.rawY
                        dragStartScale = currentScale
                        dragStartHeightPx = kbHeight
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragging) {
                    val dy = dragStartRawY - event.rawY // up is taller
                    val newHeight = (dragStartHeightPx + dy).coerceAtLeast(1f)
                    val candidate = (dragStartScale * newHeight / dragStartHeightPx)
                        .coerceIn(MIN_SCALE, MAX_SCALE)
                    currentScale = candidate
                    updateLabel()
                    applyScale(candidate, force = false)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    dragging = false
                    applyScale(currentScale, force = true)
                }
            }
        }
        return true
    }

    companion object {
        // the Appearance slider's own range
        private const val MIN_SCALE = 0.3f
        private const val MAX_SCALE = 1.5f
    }
}
