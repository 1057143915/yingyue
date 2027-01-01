// SPDX-License-Identifier: GPL-3.0-only
package org.maocide.undeadwallpaper.render.layer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.opengl.GLES20
import android.opengl.GLUtils
import android.opengl.Matrix
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Locale

/**
 * In-wallpaper progress bar (方案二). Drawn as a 2D texture overlay inside GLVideoRenderer, so it
 * belongs to the wallpaper layer and disappears/animates naturally with the wallpaper (no extra
 * overlay window lingering over recents or app launch animations).
 */
class ProgressBarLayer(private val context: Context) : GLLayer {

    @Volatile var isShown: Boolean = false
    @Volatile private var offsetDpValue: Int = 36
    @Volatile private var barWidthPercent: Int = 80
    @Volatile private var barAlpha: Float = 1f
    @Volatile private var posMs: Long = 0L
    @Volatile private var durMs: Long = 0L
    @Volatile private var dragMs: Long = -1L

    fun setVisible(v: Boolean) {
        isShown = v
    }

    fun setState(positionMs: Long, durationMs: Long, dragPositionMs: Long = -1L) {
        posMs = positionMs
        durMs = durationMs
        dragMs = dragPositionMs
    }

    fun setOffsetDp(dp: Int) {
        offsetDpValue = dp
    }

    fun setBarWidthPct(pct: Int) {
        barWidthPercent = pct.coerceIn(50, 100)
    }

    fun setBarAlpha(a: Float) {
        barAlpha = a.coerceIn(0.1f, 1f)
    }

    private var programId = 0
    private var positionHandle = 0
    private var textureCoordHandle = 0
    private var mvpMatrixHandle = 0
    private var textureUniformHandle = 0
    private var alphaUniformHandle = 0
    private var textureId = 0

    private val orthoMatrix = FloatArray(16)
    private val verticesData = FloatArray(20)
    private val vertices: FloatBuffer = ByteBuffer.allocateDirect(20 * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()

    private val vertexShaderCode = """
        attribute vec4 aPosition;
        attribute vec2 aTextureCoord;
        uniform mat4 uMVPMatrix;
        varying vec2 vTextureCoord;
        void main() {
          gl_Position = uMVPMatrix * aPosition;
          vTextureCoord = aTextureCoord;
        }
    """.trimIndent()

    private val fragmentShaderCode = """
        precision mediump float;
        varying vec2 vTextureCoord;
        uniform sampler2D uTexture;
        uniform float uAlpha;
        void main() {
          gl_FragColor = texture2D(uTexture, vTextureCoord) * uAlpha;
        }
    """.trimIndent()

    private val bitmap: Bitmap = Bitmap.createBitmap(BITMAP_W, BITMAP_H, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bitmap)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 34f
        typeface = Typeface.DEFAULT_BOLD
    }
    private val textStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xE6000000.toInt()
        textSize = 34f
        typeface = Typeface.DEFAULT_BOLD
        style = Paint.Style.STROKE
        strokeWidth = 7f
        strokeJoin = Paint.Join.ROUND
    }
    private val bubbleBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xE60A0F0C.toInt()
        style = Paint.Style.FILL
    }
    private val bubbleBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x993CDC84.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    private val bubbleTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 44f
        typeface = Typeface.DEFAULT_BOLD
    }
    private val bubbleRect = RectF()
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x99FFFFFF.toInt()
        strokeWidth = 8f
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.STROKE
    }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF3CDC84.toInt()
        strokeWidth = 8f
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.STROKE
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF3CDC84.toInt()
        style = Paint.Style.FILL
    }
    private val trackRect = RectF()

    private var drawnPos = Long.MIN_VALUE
    private var drawnDur = Long.MIN_VALUE
    private var drawnDrag = Long.MIN_VALUE

    override fun isActive(frame: FrameContext): Boolean {
        return isShown && !frame.isPreview && frame.viewportWidth > 0 && frame.viewportHeight > 0
    }

    override fun draw(frame: FrameContext) {
        val viewportWidth = frame.viewportWidth
        val viewportHeight = frame.viewportHeight
        val baseProgramId = frame.baseProgramId
        if (textureId == 0) initGL()
        if (textureId == 0 || programId == 0) return

        val drag = dragMs
        if (drawnPos != posMs || drawnDur != durMs || drawnDrag != drag) {
            redrawBitmap()
            uploadTexture()
            drawnPos = posMs
            drawnDur = durMs
            drawnDrag = drag
        }

        val density = context.resources.displayMetrics.density
        val barWidth = (viewportWidth * barWidthPercent / 100f).coerceAtLeast(120f)
        val barHeight = barWidth * BITMAP_H / BITMAP_W
        val left = (viewportWidth - barWidth) / 2f
        val bottom = viewportHeight - offsetDpValue * density
        val top = bottom - barHeight
        val right = left + barWidth
        if (bottom <= 0f || barHeight <= 0f) return

        verticesData[0] = left; verticesData[1] = top; verticesData[2] = 0f; verticesData[3] = 0f; verticesData[4] = 0f
        verticesData[5] = right; verticesData[6] = top; verticesData[7] = 0f; verticesData[8] = 1f; verticesData[9] = 0f
        verticesData[10] = left; verticesData[11] = bottom; verticesData[12] = 0f; verticesData[13] = 0f; verticesData[14] = 1f
        verticesData[15] = right; verticesData[16] = bottom; verticesData[17] = 0f; verticesData[18] = 1f; verticesData[19] = 1f

        vertices.position(0)
        vertices.put(verticesData).position(0)
        Matrix.orthoM(orthoMatrix, 0, 0f, viewportWidth.toFloat(), viewportHeight.toFloat(), 0f, -1f, 1f)

        GLES20.glEnable(GLES20.GL_BLEND)
        // Bitmap pixels are premultiplied by alpha on upload.
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glUseProgram(programId)

        vertices.position(0)
        GLES20.glVertexAttribPointer(positionHandle, 3, GLES20.GL_FLOAT, false, 20, vertices)
        GLES20.glEnableVertexAttribArray(positionHandle)
        vertices.position(3)
        GLES20.glVertexAttribPointer(textureCoordHandle, 2, GLES20.GL_FLOAT, false, 20, vertices)
        GLES20.glEnableVertexAttribArray(textureCoordHandle)

        GLES20.glUniformMatrix4fv(mvpMatrixHandle, 1, false, orthoMatrix, 0)
        if (alphaUniformHandle != -1) GLES20.glUniform1f(alphaUniformHandle, barAlpha)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
        GLES20.glUniform1i(textureUniformHandle, 1)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(positionHandle)
        GLES20.glDisableVertexAttribArray(textureCoordHandle)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glUseProgram(baseProgramId)
    }

    private fun redrawBitmap() {
        canvas.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR)
        val dur = durMs
        if (dur <= 0L) {
            drawnPos = Long.MIN_VALUE
            return
        }
        val dragging = dragMs >= 0L
        val shown = if (dragging) dragMs.coerceIn(0L, dur) else posMs.coerceIn(0L, dur)
        val frac = (shown.toFloat() / dur.toFloat()).coerceIn(0f, 1f)

        val trackLeft = 150f
        val trackRight = BITMAP_W - 150f
        val centerY = BAR_TOP + BAR_H / 2f
        canvas.drawLine(trackLeft, centerY, trackRight, centerY, trackPaint)
        val thumbX = trackLeft + (trackRight - trackLeft) * frac
        if (thumbX > trackLeft + 1f) {
            canvas.drawLine(trackLeft, centerY, thumbX, centerY, progressPaint)
        }
        canvas.drawCircle(thumbX, centerY, 14f, thumbPaint)

        val leftText = fmt(shown)
        val rightText = fmt(dur)
        val fm = textPaint.fontMetrics
        val baseline = centerY - (fm.ascent + fm.descent) / 2f
        // Outlined text so the bar stays readable on both bright and dark videos.
        canvas.drawText(leftText, 14f, baseline, textStrokePaint)
        canvas.drawText(leftText, 14f, baseline, textPaint)
        val rw = textPaint.measureText(rightText)
        canvas.drawText(rightText, BITMAP_W - 14f - rw, baseline, textStrokePaint)
        canvas.drawText(rightText, BITMAP_W - 14f - rw, baseline, textPaint)

        if (dragging) {
            val bubbleText = "${fmt(shown)} / ${fmt(dur)}"
            val tw = bubbleTextPaint.measureText(bubbleText)
            val bw = (tw + 72f).coerceAtLeast(360f)
            val bh = 84f
            bubbleRect.set((BITMAP_W - bw) / 2f, 8f, (BITMAP_W + bw) / 2f, 8f + bh)
            canvas.drawRoundRect(bubbleRect, 42f, 42f, bubbleBgPaint)
            canvas.drawRoundRect(bubbleRect, 42f, 42f, bubbleBorderPaint)
            val bfm = bubbleTextPaint.fontMetrics
            val bBase = bubbleRect.centerY() - (bfm.ascent + bfm.descent) / 2f
            canvas.drawText(bubbleText, (BITMAP_W - tw) / 2f, bBase, bubbleTextPaint)
        }
    }

    private fun fmt(ms: Long): String {
        val total = (ms / 1000L).coerceAtLeast(0L)
        val h = total / 3600L
        val m = (total % 3600L) / 60L
        val s = total % 60L
        return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.ROOT, "%d:%02d", m, s)
    }

    private fun initGL() {
        if (textureId != 0) return
        try {
            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            textureId = textures[0]
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            canvas.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)

            val vs = loadShader(GLES20.GL_VERTEX_SHADER, vertexShaderCode)
            val fs = loadShader(GLES20.GL_FRAGMENT_SHADER, fragmentShaderCode)
            val prog = GLES20.glCreateProgram()
            GLES20.glAttachShader(prog, vs)
            GLES20.glAttachShader(prog, fs)
            GLES20.glLinkProgram(prog)
            val status = IntArray(1)
            GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0)
            if (status[0] == 0) {
                GLES20.glDeleteProgram(prog)
                GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
                textureId = 0
                return
            }
            programId = prog
            positionHandle = GLES20.glGetAttribLocation(programId, "aPosition")
            textureCoordHandle = GLES20.glGetAttribLocation(programId, "aTextureCoord")
            mvpMatrixHandle = GLES20.glGetUniformLocation(programId, "uMVPMatrix")
            textureUniformHandle = GLES20.glGetUniformLocation(programId, "uTexture")
            alphaUniformHandle = GLES20.glGetUniformLocation(programId, "uAlpha")
            GLES20.glUseProgram(programId)
            if (textureUniformHandle != -1) GLES20.glUniform1i(textureUniformHandle, 1)
            GLES20.glUseProgram(0)
        } catch (_: Throwable) {
            textureId = 0
            programId = 0
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        }
    }

    private fun uploadTexture() {
        if (textureId == 0) return
        try {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
            GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bitmap)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        } catch (_: Throwable) {
        }
    }

    override fun release() {
        if (textureId != 0) {
            try { GLES20.glDeleteTextures(1, intArrayOf(textureId), 0) } catch (_: Throwable) {}
            textureId = 0
        }
        if (programId != 0) {
            try { GLES20.glDeleteProgram(programId) } catch (_: Throwable) {}
            programId = 0
        }
        drawnPos = Long.MIN_VALUE
        drawnDur = Long.MIN_VALUE
        drawnDrag = Long.MIN_VALUE
    }

    private fun loadShader(type: Int, code: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, code)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            GLES20.glDeleteShader(shader)
            throw IllegalStateException("shader compile failed")
        }
        return shader
    }

    companion object {
        private const val BITMAP_W = 1024
        private const val BAR_H = 72
        private const val BITMAP_H = BAR_H + 118 // 118px bubble area above the bar (transparent unless dragging)
        private const val BAR_TOP = 118f
    }
}
