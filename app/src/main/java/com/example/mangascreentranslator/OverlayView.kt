package com.example.mangascreentranslator

import android.content.Context
import android.graphics.*
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.View

data class TranslatedBlock(
    val boundingBox: Rect,
    val translatedText: String,
    val bgColor: Int = Color.WHITE,
    val textColor: Int = Color.BLACK
)

class OverlayView(context: Context) : View(context) {

    private var blocks: List<TranslatedBlock> = emptyList()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        textSize = 36f
        typeface = Typeface.DEFAULT_BOLD
    }

    fun updateTranslations(newBlocks: List<TranslatedBlock>) {
        this.blocks = newBlocks
        postInvalidate()
    }

    fun clear() {
        this.blocks = emptyList()
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        for (block in blocks) {
            val rect = RectF(block.boundingBox)
            rect.inset(-6f, -6f)

            bgPaint.color = block.bgColor
            canvas.drawRoundRect(rect, 12f, 12f, bgPaint)

            val width = rect.width().toInt().coerceAtLeast(24)
            textPaint.color = block.textColor
            textPaint.textSize = calculateOptimalTextSize(block.translatedText, width, rect.height().toInt())

            val staticLayout = StaticLayout.Builder
                .obtain(block.translatedText, 0, block.translatedText.length, textPaint, width)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setLineSpacing(0f, 1.05f)
                .build()

            canvas.save()
            val textY = rect.top + (rect.height() - staticLayout.height) / 2f
            canvas.translate(rect.left, textY.coerceAtLeast(rect.top))
            staticLayout.draw(canvas)
            canvas.restore()
        }
    }

    private fun calculateOptimalTextSize(text: String, boxWidth: Int, boxHeight: Int): Float {
        var size = 40f
        val minSize = 18f
        while (size > minSize) {
            textPaint.textSize = size
            val layout = StaticLayout.Builder
                .obtain(text, 0, text.length, textPaint, boxWidth)
                .build()
            if (layout.height <= boxHeight) break
            size -= 2f
        }
        return size
    }
}
