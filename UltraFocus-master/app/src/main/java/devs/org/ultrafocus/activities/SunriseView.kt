package devs.org.ultrafocus.activities

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import devs.org.ultrafocus.R

/** The sun crosses the sky as a session runs. null = not running (sun waits at the left). */
class SunriseView(context: Context) : View(context) {
    var progress: Float? = null
        set(value) {
            field = value
            invalidate()
        }

    private val d = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val arc = RectF()
    private val dashes = DashPathEffect(floatArrayOf(4 * d, 8 * d), 0f)

    override fun onDraw(canvas: Canvas) {
        val sun = 18 * d
        val pad = sun * 1.8f
        val cx = width / 2f
        val ground = height - pad / 2
        val rx = cx - pad
        val ry = ground - pad
        arc.set(cx - rx, ground - ry, cx + rx, ground + ry)
        val p = progress ?: 0f

        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = 3 * d
        paint.color = context.getColor(R.color.card_stroke)
        paint.pathEffect = dashes
        canvas.drawArc(arc, 180f, 180f, false, paint)
        paint.pathEffect = null
        canvas.drawLine(pad / 2, ground, width - pad / 2, ground, paint)

        paint.strokeWidth = 6 * d
        paint.color = context.getColor(R.color.primary)
        canvas.drawArc(arc, 180f, 180f * p, false, paint)

        val a = Math.toRadians(180.0 + 180.0 * p)
        val x = cx + rx * Math.cos(a).toFloat()
        val y = ground + ry * Math.sin(a).toFloat()
        paint.style = Paint.Style.FILL
        paint.color = context.getColor(R.color.soft_block_amber)
        paint.alpha = 60
        canvas.drawCircle(x, y, sun * 1.6f, paint)
        paint.alpha = 255
        canvas.drawCircle(x, y, sun, paint)
    }
}
