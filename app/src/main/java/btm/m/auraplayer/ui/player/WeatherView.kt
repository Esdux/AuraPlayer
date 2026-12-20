package btm.m.auraplayer.ui.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.Choreographer
import android.view.View
import btm.m.auraplayer.R
import java.util.Random
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 降雪 / 降雨层：自绘 View + Choreographer，不参与 Compose 的重组与布局。
 *
 * 为什么不用 Compose Canvas：按钮点按会让整个播放页重组 → 背景层重新 measure/draw，
 * 雪花的绘制被推到下一帧，肉眼看到的就是"极短地卡一下"。这个 View 的帧循环由
 * Choreographer 自己驱动，Compose 怎么重组都不影响它。
 *
 * 粒子序列与原先的 Compose 版逐项一致（Random(317)，64 个，同色同速）。
 */
internal class WeatherView(context: Context) : View(context), Choreographer.FrameCallback {

    private data class Particle(val x: Float, val y: Float, val speed: Float, val size: Float)

    private val particles: List<Particle> = Random(317).let { r ->
        List(64) { Particle(r.nextFloat(), r.nextFloat(), .08f + r.nextFloat() * .14f, .5f + r.nextFloat()) }
    }
    // 批量绘制缓冲：64 个粒子逐点 draw 会占满主线程，按钮按下时被挤掉几帧。
    // 分成"小点/大点"两组各一次 drawPoints，雨线一次 drawLines —— 调用数 64 → 3，画面不变。
    private val smallPoints = FloatArray(particles.count { it.size < 1.0f } * 2)
    private val bigPoints = FloatArray(particles.count { it.size >= 1.0f } * 2)
    private val linePoints = FloatArray(particles.size * 4)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFilterBitmap = true }
    private val density = resources.displayMetrics.density
    // 降雪 (真)：约 5% 的粒子换成白色雪花贴图（index % 21 == 0 且排除 63，64 个里 3 个）。
    private val snowflakeBitmap: Bitmap? = runCatching {
        val drawable = context.getDrawable(R.drawable.ic_snowflake) ?: return@runCatching null
        val w = 96
        val h = (w * 512f / 448f).roundToInt()
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, w, h)
        drawable.draw(Canvas(bitmap))
        bitmap
    }.getOrNull()
    private val snowflakeRect = RectF()
    private var rain = false
    private var dark = true
    private var snowflake = false
    private var startNanos = 0L
    private var running = false

    /** 只在天气/明暗真的变化时重设，避免 Compose 每次重组都触发重绘。 */
    fun bind(isRain: Boolean, isDark: Boolean, useSnowflake: Boolean = false) {
        if (rain == isRain && dark == isDark && snowflake == useSnowflake) return
        rain = isRain
        dark = isDark
        snowflake = useSnowflake
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startNanos = System.nanoTime()
        running = true
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun onDetachedFromWindow() {
        running = false
        Choreographer.getInstance().removeFrameCallback(this)
        super.onDetachedFromWindow()
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        invalidate()
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun onDraw(canvas: Canvas) {
        if (width == 0 || height == 0) return
        // 绝对时间：丢帧只少画一帧，位置不会跳也不会停。
        val time = ((System.nanoTime() - startNanos) / 1_000_000_000.0).toFloat()
        val tint = if (dark) Color.WHITE else Color.rgb(0x3E, 0x4A, 0x5C)
        val w = width.toFloat()
        val h = height.toFloat()
        paint.color = tint
        if (rain) {
            paint.alpha = ((if (dark) .22f else .24f) * 255f).toInt()
            paint.strokeWidth = .8f * density
            paint.strokeCap = Paint.Cap.BUTT
            var i = 0
            for ((index, p) in particles.withIndex()) {
                val y = ((p.y + time * p.speed * 3f) % 1f) * h
                val x = ((p.x - .04f * time) % 1f + 1f) % 1f * w
                linePoints[i++] = x
                linePoints[i++] = y
                linePoints[i++] = x - 4f * density
                linePoints[i++] = y + (10f + p.size * 8f) * density
                if (index == particles.lastIndex) Unit
            }
            canvas.drawLines(linePoints, 0, i, paint)
        } else {
            paint.alpha = ((if (dark) .40f else .34f) * 255f).toInt()
            paint.strokeCap = Paint.Cap.ROUND
            var small = 0
            var big = 0
            val useSnowflake = snowflake && snowflakeBitmap != null
            for ((index, p) in particles.withIndex()) {
                val x = ((p.x + .035f * sin(time * .55f + index)) % 1f + 1f) % 1f * w
                if (useSnowflake && index % 21 == 0 && index != 63) {
                    // 白色雪花贴图：大小随原粒子的 size 分布，透明度沿用降雪。
                    val sw = (6f + p.size * 5f) * density
                    val sh = sw * (512f / 448f)
                    // 回卷范围按贴图高度扩展，让整张雪花划出底边后才从顶部重新进入。
                    val y = ((p.y + time * p.speed) % 1f) * (h + sh) - sh / 2f
                    snowflakeRect.set(x - sw / 2f, y - sh / 2f, x + sw / 2f, y + sh / 2f)
                    canvas.drawBitmap(snowflakeBitmap!!, null, snowflakeRect, paint)
                    continue
                }
                val y = ((p.y + time * p.speed) % 1f) * h
                if (p.size < 1.0f) {
                    smallPoints[small++] = x
                    smallPoints[small++] = y
                } else {
                    bigPoints[big++] = x
                    bigPoints[big++] = y
                }
            }
            paint.strokeWidth = 1.6f * density
            canvas.drawPoints(smallPoints, 0, small, paint)
            paint.strokeWidth = 3.0f * density
            canvas.drawPoints(bigPoints, 0, big, paint)
        }
    }
}
