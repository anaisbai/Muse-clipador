package com.kaur.museclipador

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView

/** Componentes de interface em código (sem XML, sem dependências). */
object Ui {
    val BG = Color.parseColor("#0E1116")
    val CARD = Color.parseColor("#161C24")
    val ACCENT = Color.parseColor("#FF7A1A")
    val TEXT = Color.parseColor("#F2F4F8")
    val MUTED = Color.parseColor("#9AA4B2")
    val GREEN = Color.parseColor("#34C759")
    val RED = Color.parseColor("#FF453A")

    fun dp(ctx: Context, value: Int): Int = (value * ctx.resources.displayMetrics.density).toInt()

    fun roundedBg(color: Int, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radiusDp * 2.5f
        }

    fun screen(ctx: Context): Pair<ScrollView, LinearLayout> {
        val column = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 20), dp(ctx, 24), dp(ctx, 20), dp(ctx, 32))
            setBackgroundColor(BG)
        }
        val scroll = ScrollView(ctx).apply {
            setBackgroundColor(BG)
            addView(column, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        return scroll to column
    }

    fun title(ctx: Context, text: String): TextView = TextView(ctx).apply {
        this.text = text
        textSize = 26f
        setTextColor(TEXT)
        paint.isFakeBoldText = true
        setPadding(0, 0, 0, dp(ctx, 4))
    }

    fun subtitle(ctx: Context, text: String): TextView = TextView(ctx).apply {
        this.text = text
        textSize = 14f
        setTextColor(MUTED)
        setPadding(0, 0, 0, dp(ctx, 16))
    }

    fun section(ctx: Context, text: String): TextView = TextView(ctx).apply {
        this.text = text
        textSize = 16f
        setTextColor(ACCENT)
        paint.isFakeBoldText = true
        setPadding(0, dp(ctx, 20), 0, dp(ctx, 8))
    }

    fun body(ctx: Context, text: String): TextView = TextView(ctx).apply {
        this.text = text
        textSize = 14f
        setTextColor(TEXT)
        setPadding(0, 0, 0, dp(ctx, 8))
        setLineSpacing(0f, 1.25f)
    }

    fun button(ctx: Context, text: String, primary: Boolean = false, onClick: () -> Unit): Button =
        Button(ctx).apply {
            this.text = text
            textSize = 15f
            isAllCaps = false
            setTextColor(if (primary) Color.WHITE else TEXT)
            background = roundedBg(if (primary) ACCENT else CARD, 14f)
            setPadding(dp(ctx, 16), dp(ctx, 12), dp(ctx, 16), dp(ctx, 12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(ctx, 10) }
            setOnClickListener { onClick() }
        }

    fun card(ctx: Context): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = roundedBg(CARD, 16f)
        setPadding(dp(ctx, 16), dp(ctx, 16), dp(ctx, 16), dp(ctx, 8))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(ctx, 12) }
    }

    /** Slider com rótulo e valor; [format] exibe o valor atual. */
    fun slider(
        ctx: Context, label: String, min: Float, max: Float, value: Float,
        format: (Float) -> String, onChange: (Float) -> Unit
    ): View {
        val wrap = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val text = TextView(ctx).apply {
            setTextColor(TEXT); textSize = 14f
            this.text = "$label: ${format(value)}"
        }
        val seek = SeekBar(ctx).apply {
            this.max = 1000
            progress = (((value - min) / (max - min)) * 1000).toInt().coerceIn(0, 1000)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    val v = min + (max - min) * progress / 1000f
                    text.text = "$label: ${format(v)}"
                    if (fromUser) onChange(v)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) = Unit
                override fun onStopTrackingTouch(sb: SeekBar?) = Unit
            })
        }
        wrap.addView(text)
        wrap.addView(seek)
        return wrap
    }

    fun toggle(ctx: Context, label: String, value: Boolean, onChange: (Boolean) -> Unit): View =
        Switch(ctx).apply {
            text = label
            textSize = 15f
            setTextColor(TEXT)
            isChecked = value
            setPadding(0, dp(ctx, 8), 0, dp(ctx, 8))
            setOnCheckedChangeListener { _, checked -> onChange(checked) }
        }

    fun statusLine(ctx: Context, label: String, ok: Boolean, okText: String, badText: String): TextView =
        TextView(ctx).apply {
            text = "${if (ok) "🟢" else "🔴"} $label — ${if (ok) okText else badText}"
            textSize = 14f
            setTextColor(if (ok) GREEN else MUTED)
            setPadding(0, dp(ctx, 2), 0, dp(ctx, 2))
        }
}
