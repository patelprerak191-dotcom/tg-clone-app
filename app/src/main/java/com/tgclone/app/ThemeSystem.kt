package com.tgclone.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.*
import com.google.android.material.snackbar.Snackbar

data class AppPalette(
    val isDark: Boolean,
    val bg: Int,
    val surface: Int,
    val surfaceElevated: Int,
    val stroke: Int,
    val textPrimary: Int,
    val textSecondary: Int,
    val primary: Int,
    val accent: Int,
    val success: Int,
    val warning: Int,
    val danger: Int,
    val bubbleIn: Int,
    val bubbleOut: Int
)

object ThemeSystem {

    fun isDarkTheme(context: Context, mode: String): Boolean {
        return when (mode.lowercase()) {
            "dark" -> true
            "light" -> false
            else -> {
                val nightFlags = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
                nightFlags == Configuration.UI_MODE_NIGHT_YES
            }
        }
    }

    fun palette(context: Context, themeMode: String = "system"): AppPalette {
        val dark = isDarkTheme(context, themeMode)
        return if (dark) {
            AppPalette(
                isDark = true,
                bg = Color.parseColor("#0A1020"),
                surface = Color.parseColor("#121D30"),
                surfaceElevated = Color.parseColor("#1B2A42"),
                stroke = Color.parseColor("#2A3B56"),
                textPrimary = Color.parseColor("#F8FAFC"),
                textSecondary = Color.parseColor("#94A3B8"),
                primary = Color.parseColor("#3B82F6"),
                accent = Color.parseColor("#14B8A6"),
                success = Color.parseColor("#10B981"),
                warning = Color.parseColor("#D97706"),
                danger = Color.parseColor("#DC2626"),
                bubbleIn = Color.parseColor("#121D30"),
                bubbleOut = Color.parseColor("#203B63")
            )
        } else {
            AppPalette(
                isDark = false,
                bg = Color.parseColor("#F5F7FB"),
                surface = Color.parseColor("#FFFFFF"),
                surfaceElevated = Color.parseColor("#EDF2F8"),
                stroke = Color.parseColor("#DCE4EF"),
                textPrimary = Color.parseColor("#0F172A"),
                textSecondary = Color.parseColor("#64748B"),
                primary = Color.parseColor("#2563EB"),
                accent = Color.parseColor("#0D9488"),
                success = Color.parseColor("#059669"),
                warning = Color.parseColor("#B45309"),
                danger = Color.parseColor("#B91C1C"),
                bubbleIn = Color.parseColor("#FFFFFF"),
                bubbleOut = Color.parseColor("#E1EDFF")
            )
        }
    }

    fun dp(ctx: Context, value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            ctx.resources.displayMetrics
        ).toInt()
    }

    fun roundedBg(fillColor: Int, radiusDp: Int, strokeColor: Int? = null, ctx: Context): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fillColor)
            cornerRadius = dp(ctx, radiusDp).toFloat()
            if (strokeColor != null) {
                setStroke(dp(ctx, 1).coerceAtLeast(1), strokeColor)
            }
        }
    }

    fun card(ctx: Context, pal: AppPalette, fillOverride: Int? = null, strokeOverride: Int? = null): LinearLayout {
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(fillOverride ?: pal.surface, 20, strokeOverride ?: pal.stroke, ctx)
            elevation = dp(ctx, 2).toFloat()
            clipToOutline = true
            val pad = dp(ctx, 18)
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, 0, 0, dp(ctx, 14))
            }
        }
    }

    fun titleWithHelp(
        ctx: Context,
        pal: AppPalette,
        titleText: String,
        helpTitle: String? = null,
        helpBody: String? = null
    ): LinearLayout {
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(ctx, 8))

            addView(TextView(ctx).apply {
                text = titleText
                setTextColor(pal.textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                typeface = Typeface.DEFAULT_BOLD
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })

            if (!helpTitle.isNullOrBlank() && !helpBody.isNullOrBlank()) {
                val infoBtn = ImageButton(ctx).apply {
                    setImageResource(R.drawable.ic_info)
                    contentDescription = "Info about $titleText"
                    background = null
                    minimumWidth = dp(ctx, 48)
                    minimumHeight = dp(ctx, 48)
                    setOnClickListener {
                        AlertDialog.Builder(ctx)
                            .setTitle(helpTitle)
                            .setMessage(helpBody)
                            .setPositiveButton("OK", null)
                            .show()
                    }
                }
                addView(infoBtn)
            }
        }
    }

    fun primaryButton(ctx: Context, label: String, bgColor: Int, onClick: () -> Unit): Button {
        return Button(ctx).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            minimumHeight = dp(ctx, 48) // P2 3.5: 48dp minimum touch target
            background = roundedBg(bgColor, 14, null, ctx)
            elevation = dp(ctx, 2).toFloat()
            setPadding(dp(ctx, 16), dp(ctx, 12), dp(ctx, 16), dp(ctx, 12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, dp(ctx, 6), 0, dp(ctx, 4))
            }
            setOnClickListener { onClick() }
        }
    }

    fun chipButton(
        ctx: Context,
        label: String,
        bgColor: Int,
        textColor: Int = Color.WHITE,
        weight: Float = 1f,
        marginEndDp: Int = 6,
        onClick: () -> Unit
    ): Button {
        return Button(ctx).apply {
            text = label
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            minimumHeight = dp(ctx, 48)
            background = roundedBg(bgColor, 12, null, ctx)
            setPadding(dp(ctx, 10), dp(ctx, 10), dp(ctx, 10), dp(ctx, 10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight).apply {
                setMargins(0, dp(ctx, 4), dp(ctx, marginEndDp), dp(ctx, 4))
            }
            setOnClickListener { onClick() }
        }
    }

    fun inputField(
        ctx: Context,
        pal: AppPalette,
        hintText: String,
        inputTypeFlags: Int = InputType.TYPE_CLASS_TEXT
    ): EditText {
        return EditText(ctx).apply {
            hint = hintText
            setHintTextColor(pal.textSecondary)
            setTextColor(pal.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            inputType = inputTypeFlags
            minimumHeight = dp(ctx, 48)
            background = roundedBg(pal.surfaceElevated, 14, pal.stroke, ctx)
            setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, dp(ctx, 4), 0, dp(ctx, 8))
            }
        }
    }

    fun showSnack(anchor: View, message: String, actionLabel: String? = null, onAction: (() -> Unit)? = null) {
        if (message.isBlank()) return
        val sb = Snackbar.make(anchor, message, Snackbar.LENGTH_LONG)
        if (!actionLabel.isNullOrBlank() && onAction != null) {
            sb.setAction(actionLabel) { onAction() }
        }
        sb.show()
    }

    fun confirmAction(ctx: Context, title: String, message: String, confirmLabel: String = "Confirm", onConfirm: () -> Unit) {
        AlertDialog.Builder(ctx)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(confirmLabel) { _, _ -> onConfirm() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun requestPermissionWithRationale(
        activity: Activity,
        title: String,
        rationale: String,
        onProceed: () -> Unit
    ) {
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(rationale)
            .setPositiveButton("Continue") { _, _ -> onProceed() }
            .setNegativeButton("Not Now", null)
            .show()
    }
}
