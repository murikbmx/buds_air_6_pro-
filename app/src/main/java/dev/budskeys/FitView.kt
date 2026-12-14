package dev.budskeys

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import kotlin.math.min

/**
 * Картинка проверки прилегания: два наушника (Л и П).
 * Во время проверки от наушников расходятся звуковые волны, после — у каждого
 * появляется зелёная галочка («Хорошо») или жёлтый восклицательный знак («Не идеально»).
 */
class FitView(context: Context) : View(context) {

    enum class State { IDLE, TESTING, RESULT }

    /** Результат по наушнику: 1 хорошо, 0 не идеально, null нет данных. */
    var left: Int? = null; private set
    var right: Int? = null; private set
    var state = State.IDLE; private set

    private val good = Color.parseColor("#2ECC71")
    private val bad = Color.parseColor("#FFC107")
    private val wave = Color.parseColor("#FFC107")

    private var phase = 0f          // 0..1, бег волн
    private var reveal = 1f         // 0..1, появление результата
    private val d = resources.displayMetrics.density

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val path = Path()
    private val rect = RectF()

    private val waves = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1600; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator()
        addUpdateListener { phase = it.animatedValue as Float; invalidate() }
    }
    private var revealAnim: ValueAnimator? = null

    fun idle() { waves.cancel(); state = State.IDLE; left = null; right = null; invalidate() }

    fun testing() {
        state = State.TESTING; left = null; right = null
        if (!waves.isStarted) waves.start()
        invalidate()
    }

    fun result(l: Int?, r: Int?) {
        waves.cancel()
        state = State.RESULT; left = l; right = r
        revealAnim?.cancel()
        revealAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 600; interpolator = OvershootInterpolator(2f)
            addUpdateListener { reveal = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    /** Плавное появление и затухание волны. */
    private fun sin01(t: Float) = kotlin.math.sin(t * Math.PI).toFloat()

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        waves.cancel(); revealAnim?.cancel()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, (min(w, (360 * d).toInt()) * 0.78f).toInt())
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val s = min(w, 360 * d) / 360f           // масштаб рисунка
        val cy = height * 0.38f
        drawBud(c, w * 0.30f, cy, s, mirror = false, res = left, label = "L")
        drawBud(c, w * 0.70f, cy, s, mirror = true, res = right, label = "R")
    }

    private fun drawBud(c: Canvas, cx: Float, cy: Float, s: Float, mirror: Boolean, res: Int?, label: String) {
        val dir = if (mirror) -1f else 1f
        // голова наушника — центр звука; амбушюра смотрит внутрь (к центру экрана)
        val hx = cx + dir * 6 * s
        val hy = cy - 10 * s

        // звуковые волны
        if (state == State.TESTING) {
            p.style = Paint.Style.STROKE; p.strokeWidth = 3 * s
            p.strokeCap = Paint.Cap.ROUND
            val ox = cx + dir * 38 * s; val oy = cy - 26 * s   // амбушюра
            val start = if (mirror) 130f else -50f            // дуги смотрят внутрь, к центру
            for (k in 0 until 3) {
                val t = (phase + k / 3f) % 1f
                p.color = wave; p.alpha = (sin01(t) * 230).toInt()
                val r = 14 * s + t * 30 * s
                rect.set(ox - r, oy - r, ox + r, oy + r)
                c.drawArc(rect, start, 100f, false, p)
            }
        }

        // подсветка результата
        val col = when (res) { 1 -> good; 0 -> bad; else -> Color.GRAY }
        if (state == State.RESULT) {
            p.style = Paint.Style.FILL; p.color = col; p.alpha = (50 * reveal.coerceIn(0f, 1f)).toInt()
            c.drawCircle(hx, hy + 20 * s, 64 * s * reveal, p)
        }

        c.save()
        c.rotate(-14f * dir, cx, cy)
        p.style = Paint.Style.FILL
        // ножка
        path.reset()
        path.moveTo(cx - 9 * s, cy); path.lineTo(cx + 9 * s, cy)
        path.lineTo(cx + 11 * s, cy + 78 * s)
        path.quadTo(cx, cy + 90 * s, cx - 11 * s, cy + 78 * s); path.close()
        p.color = Color.parseColor("#4A4A4A"); c.drawPath(path, p)
        p.color = Color.parseColor("#5E5E5E")
        rect.set(cx - 3 * s, cy + 4 * s, cx + 3 * s, cy + 80 * s); c.drawRoundRect(rect, 3 * s, 3 * s, p)
        // голова
        p.color = Color.parseColor("#3A3A3A")
        rect.set(cx - 36 * s, cy - 50 * s, cx + 36 * s, cy + 10 * s); c.drawOval(rect, p)
        p.color = Color.parseColor("#6B6B6B")
        rect.set(cx - 26 * s, cy - 42 * s, cx + 26 * s, cy - 2 * s); c.drawOval(rect, p)
        // амбушюра
        val ex = cx + dir * 40 * s
        p.color = Color.parseColor("#2A2A2A")
        rect.set(ex - 13 * s, cy - 34 * s, ex + 13 * s, cy - 6 * s); c.drawOval(rect, p)
        // огонёк
        p.color = if (state == State.TESTING) wave else Color.parseColor("#888888")
        if (state == State.TESTING) p.alpha = (120 + 135 * kotlin.math.abs(kotlin.math.sin(phase * Math.PI * 2))).toInt()
        c.drawCircle(cx - dir * 10 * s, cy - 30 * s, 4 * s, p)
        p.alpha = 255
        c.restore()

        // значок результата
        if (state == State.RESULT && res != null) {
            val r = 15 * s * reveal
            val bx = cx + dir * 34 * s; val by = cy - 52 * s
            p.style = Paint.Style.FILL; p.color = col; c.drawCircle(bx, by, r, p)
            p.style = Paint.Style.STROKE; p.color = Color.BLACK; p.strokeWidth = 3.5f * s * reveal
            p.strokeCap = Paint.Cap.ROUND
            if (res == 1) {
                path.reset()
                path.moveTo(bx - 7 * s * reveal, by); path.lineTo(bx - 2 * s * reveal, by + 5 * s * reveal)
                path.lineTo(bx + 7 * s * reveal, by - 5 * s * reveal)
                c.drawPath(path, p)
            } else {
                c.drawLine(bx, by - 7 * s * reveal, bx, by + 2 * s * reveal, p)
                p.style = Paint.Style.FILL; c.drawCircle(bx, by + 7 * s * reveal, 1.8f * s * reveal, p)
            }
        }

        // буква Л/П в кружке
        val ly = cy + 112 * s
        p.style = Paint.Style.FILL; p.color = Color.parseColor("#3A3A3A")
        c.drawCircle(cx, ly, 14 * s, p)
        text.color = Color.LTGRAY; text.textSize = 15 * s; text.typeface = Typeface.DEFAULT_BOLD
        c.drawText(label, cx, ly + 5 * s, text)

        // подпись
        val caption = when (state) {
            State.IDLE -> ""
            State.TESTING -> "Проверка…"
            State.RESULT -> when (res) { 1 -> "Хорошо"; 0 -> "Не идеально"; else -> "Нет данных" }
        }
        text.textSize = 17 * s
        text.color = if (state == State.RESULT) col else Color.LTGRAY
        text.alpha = if (state == State.RESULT) (255 * reveal.coerceIn(0f, 1f)).toInt() else 255
        c.drawText(caption, cx, ly + 40 * s, text)
        text.alpha = 255
    }
}
