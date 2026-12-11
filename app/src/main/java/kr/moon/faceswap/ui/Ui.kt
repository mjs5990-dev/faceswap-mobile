package kr.moon.faceswap.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/** 다크 크리에이터 UI 공통 값·위젯 헬퍼. */
object Ui {
    val INK = 0xFF0A0C11.toInt()
    val SURFACE = 0xFF141824.toInt()
    val SURFACE2 = 0xFF1C2130.toInt()
    val STROKE = 0xFF262C3C.toInt()
    val TEXT = 0xFFF2F4F8.toInt()
    val MUTED = 0xFF8C93A6.toInt()
    val MINT = 0xFF6EE7B7.toInt()
    val MINT_DARK = 0xFF06231A.toInt()
    val VIOLET = 0xFFA78BFA.toInt()
    val AMBER = 0xFFFBBF24.toInt()
    val DANGER = 0xFFF87171.toInt()

    fun dp(c: Context, v: Float): Int =
        (v * c.resources.displayMetrics.density + 0.5f).roundToInt()

    fun sp(c: Context, v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, c.resources.displayMetrics)

    fun roundRect(
        fill: Int,
        radiusDp: Float,
        strokeColor: Int? = null,
        strokeDp: Float = 1f,
        c: Context,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(c, radiusDp).toFloat()
        setColor(fill)
        if (strokeColor != null) setStroke(dp(c, strokeDp), strokeColor)
    }

    fun text(
        c: Context,
        sizeSp: Float,
        color: Int = TEXT,
        bold: Boolean = false,
    ): TextView = TextView(c).apply {
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        includeFontPadding = false
        if (bold) {
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
    }

    fun card(c: Context): LinearLayout = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        background = roundRect(SURFACE, 16f, STROKE, 1f, c)
        setPadding(dp(c, 14f), dp(c, 14f), dp(c, 14f), dp(c, 14f))
    }

    fun sectionHeader(c: Context, no: String, title: String, hint: String?): LinearLayout {
        val head = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val badge = text(c, 10f, MINT_DARK, true).apply {
            text = no
            gravity = Gravity.CENTER
            background = roundRect(MINT, 8f, null, 0f, c)
            setPadding(dp(c, 7f), dp(c, 2f), dp(c, 7f), dp(c, 2f))
        }
        head.addView(badge, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { marginEnd = dp(c, 8f) })
        val label = text(c, 13.5f, TEXT, true).apply { this.text = title }
        head.addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (hint != null) {
            val tip = text(c, 10.5f, MUTED).apply {
                text = hint
                gravity = Gravity.END
            }
            head.addView(tip, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
        }
        return head
    }

    /**
     * 줄바꿈되는 칩 줄 — 360dp 에서도 마지막 칩이 잘리지 않게 스스로 접는다.
     */
    class ChipRow(context: Context, labels: List<String>) : android.view.ViewGroup(context) {
        private val chips = ArrayList<TextView>()

        var selectedIndex: Int = 0
            private set
        var onSelected: ((Int) -> Unit)? = null

        /**
         * 실행용 칩(격자 분할 버튼 등) — 누른 뒤에도 '선택됨' 색으로 남기지 않는다.
         * 선택 상태가 의미 없는 버튼에 초록 강조가 남으면 오해를 준다.
         */
        var action = false
            set(value) {
                field = value
                applySelection()
            }

        init {
            labels.forEachIndexed { index, label ->
                val chip = text(context, 12f, MUTED, true).apply {
                    this.text = label
                    gravity = Gravity.CENTER
                    setPadding(dp(context, 13f), dp(context, 9f), dp(context, 13f), dp(context, 9f))
                    minHeight = dp(context, 36f)
                    background = roundRect(SURFACE2, 18f, STROKE, 1f, context)
                    setOnClickListener { select(index) }
                }
                chips.add(chip)
                addView(chip)
            }
            applySelection()
        }

        fun select(index: Int) {
            if (index !in chips.indices) return
            selectedIndex = index
            applySelection()
            onSelected?.invoke(index)
        }

        fun labelsOf(): List<String> = chips.map { it.text.toString() }

        fun chipAt(index: Int): TextView? = chips.getOrNull(index)

        private fun applySelection() {
            chips.forEachIndexed { i, chip ->
                val on = !action && i == selectedIndex
                chip.background = roundRect(
                    if (on) MINT else SURFACE2,
                    18f,
                    if (on) MINT else STROKE,
                    1f,
                    chip.context,
                )
                chip.setTextColor(if (on) MINT_DARK else MUTED)
            }
        }

        private val gapH = dp(context, 7f)
        private val gapV = dp(context, 7f)

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val maxWidth = MeasureSpec.getSize(widthMeasureSpec)
            var rowWidth = 0
            var rowHeight = 0
            var totalHeight = 0
            for (chip in chips) {
                chip.measure(
                    MeasureSpec.makeMeasureSpec(maxWidth, MeasureSpec.AT_MOST),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                )
                if (rowWidth > 0 && rowWidth + gapH + chip.measuredWidth > maxWidth) {
                    totalHeight += rowHeight + gapV
                    rowWidth = 0
                    rowHeight = 0
                }
                if (rowWidth > 0) rowWidth += gapH
                rowWidth += chip.measuredWidth
                rowHeight = maxOf(rowHeight, chip.measuredHeight)
            }
            totalHeight += rowHeight
            setMeasuredDimension(maxWidth, totalHeight)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val maxWidth = r - l
            var x = 0
            var y = 0
            var rowHeight = 0
            for (chip in chips) {
                if (x > 0 && x + gapH + chip.measuredWidth > maxWidth) {
                    x = 0
                    y += rowHeight + gapV
                    rowHeight = 0
                }
                if (x > 0) x += gapH
                chip.layout(x, y, x + chip.measuredWidth, y + chip.measuredHeight)
                x += chip.measuredWidth
                rowHeight = maxOf(rowHeight, chip.measuredHeight)
            }
        }
    }

    /** 회색 라벨 + 값 + SeekBar 한 줄 묶음 */
    class SliderRow(
        context: Context,
        label: String,
        private val minValue: Int,
        private val maxValue: Int,
        value: Int,
        private val suffix: (Int) -> String,
    ) : LinearLayout(context) {
        private val title = text(context, 11.5f, MUTED)
        private val valueLabel = text(context, 11.5f, MINT, true)
        val bar = android.widget.SeekBar(context)
        var onChanged: ((Int) -> Unit)? = null

        init {
            orientation = VERTICAL
            title.text = label
            valueLabel.text = suffix(value)
            val head = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            head.addView(title, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            head.addView(valueLabel, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            addView(head, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            bar.max = maxValue - minValue
            bar.progress = (value - minValue).coerceIn(0, maxValue - minValue)
            bar.setPadding(0, dp(context, 6f), 0, 0)
            addView(bar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            bar.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    val v = progress + minValue
                    valueLabel.text = suffix(v)
                    onChanged?.invoke(v)
                }

                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) {}
            })
        }

        fun setValue(v: Int) {
            bar.progress = (v - minValue).coerceIn(0, maxValue - minValue)
            valueLabel.text = suffix(v)
        }
    }

    fun spacer(c: Context, heightDp: Float): View = View(c).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(c, heightDp))
    }

    fun toggleChip(c: Context): TextView = text(c, 12f, MUTED, true).apply {
        gravity = Gravity.CENTER
        setPadding(dp(c, 13f), dp(c, 9f), dp(c, 13f), dp(c, 9f))
        minHeight = dp(c, 36f)
        background = roundRect(SURFACE2, 18f, STROKE, 1f, c)
    }

    fun styleToggle(chip: TextView, on: Boolean) {
        chip.background = roundRect(
            if (on) VIOLET else SURFACE2,
            18f,
            if (on) VIOLET else STROKE,
            1f,
            chip.context,
        )
        chip.setTextColor(if (on) 0xFF140A2E.toInt() else MUTED)
    }

    fun input(c: Context, hint: String): android.widget.EditText =
        android.widget.EditText(c).apply {
            this.hint = hint
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(TEXT)
            setHintTextColor(0xFF5C6376.toInt())
            background = roundRect(SURFACE2, 12f, STROKE, 1f, c)
            setPadding(dp(c, 12f), dp(c, 10f), dp(c, 12f), dp(c, 10f))
            minHeight = dp(c, 44f)
            maxLines = 2
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            isSingleLine = false
            includeFontPadding = false
        }

    fun badge(c: Context, label: String, color: Int = MINT): TextView = text(c, 10f, color, true).apply {
        text = label
        gravity = Gravity.CENTER
        setPadding(dp(c, 9f), dp(c, 4f), dp(c, 9f), dp(c, 4f))
        background = roundRect(Color.TRANSPARENT, 10f, color, 1f, c)
    }
}
