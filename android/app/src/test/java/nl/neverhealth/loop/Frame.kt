package nl.neverhealth.loop

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import java.io.File
import kotlin.math.abs

/**
 * A neutral phone frame around a screen image: a plain rounded body with no brand, no camera and no buttons. The area
 * around it is transparent, thus the image fits the light and the dark theme of GitHub.
 */
object Frame {
    // In dp of the screen.
    private const val BODY = 9f
    private const val CORNER = 38f
    private const val RIM = 1.5f
    /** A change of a color channel up to this value is noise at the edges of letters and lines. */
    const val NOISE = 48

    fun read(file: File): Bitmap = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inScaled = false })

    fun write(image: Bitmap, file: File) {
        file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** [shot] has 3 pixels for each dp. [shrink]: a block of 2 × 2 or 3 × 3 pixels becomes one pixel. */
    fun phone(shot: Bitmap, shrink: Int): Bitmap {
        val screen = shrink(shot, shrink)
        val u = 3f / shrink // pixels for each dp
        val pad = (BODY * u).toInt()
        val out = Bitmap.createBitmap(screen.width + 2 * pad, screen.height + 2 * pad, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        fun rect(inset: Float, corner: Float, paint: Paint) =
            canvas.drawRoundRect(RectF(inset, inset, out.width - inset, out.height - inset), corner, corner, paint)
        rect(0f, (CORNER + BODY) * u, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2A2628.toInt() })
        // The rim: visible on a white and on a black page.
        rect(RIM / 2 * u, (CORNER + BODY - RIM / 2) * u, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF7D7679.toInt()
            style = Paint.Style.STROKE
            strokeWidth = RIM * u
        })
        // The screen, with round corners.
        rect(pad.toFloat(), CORNER * u, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = BitmapShader(screen, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                setLocalMatrix(Matrix().apply { setTranslate(pad.toFloat(), pad.toFloat()) })
            }
        })
        return out
    }

    /** Phones next to each other. */
    fun row(phones: List<Bitmap>): Bitmap {
        val gap = phones[0].width / 12
        val out = Bitmap.createBitmap(phones.sumOf { it.width } + gap * (phones.size - 1), phones[0].height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        phones.forEachIndexed { i, p -> canvas.drawBitmap(p, (i * (p.width + gap)).toFloat(), 0f, null) }
        return out
    }

    private fun pixels(b: Bitmap) = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }

    /** The mean of each block of [n] × [n] pixels, in whole numbers. */
    private fun shrink(img: Bitmap, n: Int): Bitmap {
        val w = img.width / n
        val h = img.height / n
        val from = pixels(img)
        val to = IntArray(w * h) { i ->
            fun mean(shift: Int): Int {
                var sum = n * n / 2
                for (dy in 0 until n) for (dx in 0 until n) sum += from[(i / w * n + dy) * img.width + i % w * n + dx] ushr shift and 255
                return sum / (n * n) shl shift
            }
            0xFF shl 24 or mean(16) or mean(8) or mean(0)
        }
        return Bitmap.createBitmap(to, w, h, Bitmap.Config.ARGB_8888)
    }

    /** What is different between [image] and the image in [file], or null when they show the same. */
    fun difference(image: Bitmap, file: File): String? {
        if (!file.exists()) return "missing"
        val old = read(file)
        if (old.width != image.width || old.height != image.height) return "${old.width} × ${old.height}, now ${image.width} × ${image.height}"
        val a = pixels(image)
        val b = pixels(old)
        val changed = a.indices.count { i ->
            a[i] != b[i] && listOf(24, 16, 8, 0).any { abs((a[i] ushr it and 255) - (b[i] ushr it and 255)) > NOISE }
        }
        return if (changed == 0) null else "$changed pixels changed"
    }
}
