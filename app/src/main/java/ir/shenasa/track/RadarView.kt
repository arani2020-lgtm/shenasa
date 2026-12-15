package ir.shenasa.track

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.cos
import kotlin.math.sin

// Sky radar view: azimuth/elevation of satellites from the user's position.
class RadarView(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {

    private var sats: List<OrbitalEngine.SatInfo> = emptyList()
    private var aps: List<WifiAp> = emptyList()

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = 0xFF232833.toInt(); strokeWidth = 2f
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF8B93A3.toInt(); textSize = 26f
    }
    private val satPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF7C9CFF.toInt(); style = Paint.Style.FILL
    }
    private val inViewPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF41D9A8.toInt(); style = Paint.Style.FILL
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x6641D9A8; strokeWidth = 2f
    }
    private val satLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFB9C0CC.toInt(); textSize = 20f
    }

    fun setData(sats: List<OrbitalEngine.SatInfo>, aps: List<WifiAp>) {
        this.sats = sats; this.aps = aps; invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        val cx = w / 2; val cy = h / 2
        val r = minOf(w, h) / 2 - 60f
        canvas.save()
        canvas.translate(cx, cy)

        // rings: elevation 0, 30, 60 degrees
        for (elDeg in intArrayOf(0, 30, 60)) {
            val rr = r * (90 - elDeg) / 90f
            canvas.drawCircle(0f, 0f, rr, ringPaint)
        }
        canvas.drawLine(-r, 0f, r, 0f, ringPaint)
        canvas.drawLine(0f, -r, 0f, r, ringPaint)
        canvas.drawText("N", -14f, -r - 12f, labelPaint)
        canvas.drawText("S", -14f, r + 34f, labelPaint)
        canvas.drawText("E", r + 8f, 8f, labelPaint)
        canvas.drawText("W", -r - 30f, 8f, labelPaint)
        canvas.drawText("60°", 6f, -r * 0.333f + 8f, labelPaint)
        canvas.drawText("30°", 6f, -r * 0.667f + 8f, labelPaint)

        // satellites
        val visible = sats.filter { it.el > 0 }.sortedByDescending { it.el }
        for (s in visible) {
            val rr = r * (90 - s.el.toFloat()) / 90f
            val azR = Math.toRadians(s.az)
            val x = rr * sin(azR).toFloat()
            val y = -rr * cos(azR).toFloat()
            val p = if (s.el > 10) inViewPaint else satPaint
            canvas.drawCircle(x, y, if (s.el > 10) 9f else 5f, p)
            if (s.el > 10) canvas.drawLine(0f, 0f, x, y, linePaint)
        }
        // label the strongest few
        for (s in visible.take(6)) {
            val rr = r * (90 - s.el.toFloat()) / 90f
            val azR = Math.toRadians(s.az)
            val x = rr * sin(azR).toFloat() + 12f
            val y = -rr * cos(azR).toFloat() - 8f
            canvas.drawText(s.tle.name.take(14), x, y, satLabelPaint)
        }

        // wifi ring summary (distance band, bearing unknown)
        if (aps.isNotEmpty()) {
            val strongest = aps.first()
            val dKm = strongest.estDistanceM / 1000.0
            canvas.drawText("وای‌فای: ${aps.size} نقطه، نزدیک‌ترین ≈ ${"%.0f".format(strongest.estDistanceM)} متر",
                -r, r + 56f, labelPaint)
        }
        canvas.restore()
    }
}
