package xyz.orachen.health.panel

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView

internal object PanelBootOverlay {
    private const val fadeDurationMs = 140L

    fun create(context: Context, dark: Boolean): View {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        return FrameLayout(context).apply {
            setBackgroundColor(if (dark) Color.BLACK else Color.parseColor("#F2F2F7"))
            contentDescription = "Health Panel 正在启动"
            isClickable = true
            isFocusable = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES

            addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO

                    addView(
                        ImageView(context).apply {
                            setImageResource(R.mipmap.ic_launcher)
                            contentDescription = null
                            layoutParams = LinearLayout.LayoutParams(dp(96), dp(96))
                        },
                    )
                    addView(
                        TextView(context).apply {
                            text = "Health Panel"
                            textSize = 18f
                            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                            setTextColor(if (dark) Color.WHITE else Color.rgb(28, 28, 30))
                            gravity = Gravity.CENTER
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                            ).apply {
                                topMargin = dp(20)
                            }
                        },
                    )
                    addView(
                        ProgressBar(
                            context,
                            null,
                            android.R.attr.progressBarStyleSmall,
                        ).apply {
                            indeterminateTintList = ColorStateList.valueOf(
                                Color.parseColor(if (dark) "#0A84FF" else "#006DAE"),
                            )
                            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply {
                                topMargin = dp(18)
                            }
                        },
                    )
                }.apply {
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.CENTER,
                    )
                },
            )
        }
    }

    fun dismiss(overlay: View?) {
        if (overlay == null || overlay.visibility != View.VISIBLE || !overlay.isClickable) return
        // Also make repeated page-ready callbacks harmless while the first fade is running.
        overlay.isClickable = false
        overlay.animate()
            .alpha(0f)
            .setDuration(fadeDurationMs)
            .withEndAction { overlay.visibility = View.GONE }
            .start()
    }
}
