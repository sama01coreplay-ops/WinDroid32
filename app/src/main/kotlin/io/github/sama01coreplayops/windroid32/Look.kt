package io.github.sama01coreplayops.windroid32

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.graphics.fonts.FontStyle
import android.os.SystemClock
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.Button
import android.widget.CompoundButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Light or dark, and the accent: as the user has them in Windows, which says so whenever it runs (kernel/src/nt/colors.cpp).
 * Before it has run for the first time they are those that its image begins with.
 */
data class Colors(val light: Boolean, val accent: Int) {
    companion object {
        private val FIRST = Colors(false, 0xFF3E65FF.toInt())

        private fun prefs(context: Context) = context.getSharedPreferences("colors", Context.MODE_PRIVATE)

        fun of(context: Context): Colors = prefs(context).run { Colors(getBoolean("light", FIRST.light), getInt("accent", FIRST.accent)) }

        fun keep(context: Context, c: Colors) = prefs(context).edit().putBoolean("light", c.light).putInt("accent", c.accent).apply()
    }
}

/**
 * The look of the app's own pages: that of Windows 10 Mobile's settings, so that one is not somewhere else when Windows is not
 * on the screen. The sizes, colours and movements were measured in Windows' own Settings and Alarms & Clock.
 */
class Look(private val context: Context, val colors: Colors = Colors.of(context)) {
    /** Text and signs, and what a page is made of. */
    val fore = if (colors.light) Color.BLACK else Color.WHITE
    val back = if (colors.light) Color.WHITE else Color.BLACK
    val soft = part(0.6f)

    /** Behind the title of a page and behind a list of pages; behind tabs and commands; and behind Windows' three buttons. */
    val chrome = if (colors.light) 0xFFF2F2F2.toInt() else 0xFF171717.toInt()
    val band = if (colors.light) 0xFFE6E6E6.toInt() else 0xFF1F1F1F.toInt()
    val foot = if (colors.light) 0xFFCCCCCC.toInt() else Color.BLACK
    val dialog = if (colors.light) 0xFFE6E6E6.toInt() else 0xFF393939.toInt()

    /** [fore], with so much of what is behind it to be seen. */
    fun part(of: Float) = fore and 0xFFFFFF or ((of * 255).roundToInt() shl 24)

    /**
     * Windows' unit, of which its screen is 360 wide and 640 high. Windows is shown as large as it fits, and so everything here
     * is as large as it is there. Android's own unit is another one on most phones.
     */
    private val unit = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds.run {
        minOf(minOf(width(), height()) / 360f, maxOf(width(), height()) / 640f)
    }

    fun epx(n: Float) = n * unit
    fun epx(n: Int) = (n * unit).roundToInt()

    /** Windows' own fonts, read from its drive. As long as there is none, Android's. */
    enum class Face(val file: String, val weight: Int, val android: String) {
        LIGHT("segoeuil.ttf", 300, "sans-serif-light"),
        REGULAR("segoeui.ttf", 400, "sans-serif"),
        SEMIBOLD("seguisb.ttf", 600, "sans-serif-medium"),
    }

    private var borrowed = false

    private fun face(f: Face): Typeface = faces[f] ?: load(context, f)?.also { faces[f] = it } ?: Typeface.create(f.android, Typeface.NORMAL).also { borrowed = true }

    /** Whether the pages made with this would look otherwise now: there are other colours, or Windows' fonts have come. */
    fun old() = Colors.of(context) != colors || borrowed && File(context.filesDir, "$FONTS/${Face.REGULAR.file}").isFile

    fun text(size: Float = 15f, color: Int = fore, face: Face = Face.REGULAR) = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_PX, epx(size) * resources.configuration.fontScale)
        setTextColor(color)
        typeface = face(face)
        includeFontPadding = false
        setLineSpacing(0f, 1.05f)
        highlightColor = colors.accent and 0xFFFFFF or 0x66000000
    }

    /** What stands over a part of a page. */
    fun heading(what: CharSequence = "") = text(20f).apply {
        text = what
        isAccessibilityHeading = true
    }

    fun icon(what: Int, color: Int) = ImageView(context).apply {
        setImageResource(what)
        imageTintList = ColorStateList.valueOf(color)
    }

    /** What a finger leaves on a row or a sign as long as it is there. */
    fun pressed(under: Drawable? = null, over: Int = part(0.2f)) = StateListDrawable().apply {
        setExitFadeDuration(120)
        addState(intArrayOf(android.R.attr.state_pressed), ColorDrawable(over))
        addState(intArrayOf(), under ?: ColorDrawable(Color.TRANSPARENT))
    }

    /** A sign that can be tapped, in a place that is 48 high. [says]: for those who hear the screen. */
    fun iconButton(what: Int, says: Int, color: Int = fore, tap: () -> Unit) = icon(what, color).apply {
        contentDescription = context.getString(says)
        setPadding(0, epx(14), 0, epx(14))
        background = pressed()
        setOnClickListener { tap() }
    }

    fun button(what: Int = 0, tap: () -> Unit = {}): Button = Button(context, null, 0, 0).apply {
        if (what != 0) setText(what)
        isFocusable = true
        isAllCaps = false
        gravity = Gravity.CENTER
        typeface = face(Face.REGULAR)
        setTextSize(TypedValue.COMPLEX_UNIT_PX, epx(15f) * resources.configuration.fontScale)
        includeFontPadding = false
        setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()), intArrayOf(part(0.4f), fore)))
        minHeight = epx(32)
        setPadding(epx(14), epx(5), epx(14), epx(6))
        background = pressed(ColorDrawable(part(0.2f)), part(0.4f))
        setOnClickListener { tap() }
        sink(this)
    }

    /** Words in the accent's colour that lead somewhere. */
    fun link(what: Int, tap: () -> Unit) = text(color = colors.accent).apply {
        setText(what)
        isFocusable = true
        setTextColor(ColorStateList(arrayOf(intArrayOf(android.R.attr.state_pressed), intArrayOf()), intArrayOf(soft, colors.accent)))
        setPadding(0, epx(6), 0, epx(6))
        setOnClickListener { tap() }
    }

    /** It gives way a little under the finger, as Windows' buttons do. */
    @SuppressLint("ClickableViewAccessibility")
    private fun sink(view: View) = view.setOnTouchListener { v, e ->
        val to = when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> 0.975f
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> 1f
            else -> return@setOnTouchListener false
        }
        v.animate().scaleX(to).scaleY(to).setDuration(90)
        false
    }

    fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    fun row() = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    /** Two buttons of one width beside each other, or below each other if their words are too long for that. */
    fun pair(first: Button, second: Button) = object : LinearLayout(context) {
        override fun onMeasure(w: Int, h: Int) {
            val shown = listOf(first, second).filter { it.visibility != GONE }
            val half = (MeasureSpec.getSize(w) - epx(4)) / 2
            val beside = shown.all { it.paint.measureText(it.text.toString()) + epx(16) <= half }
            orientation = if (beside) HORIZONTAL else VERTICAL
            shown.forEachIndexed { i, b ->
                b.setPadding(epx(8), b.paddingTop, epx(8), b.paddingBottom)
                (b.layoutParams as LayoutParams).apply {
                    // One alone has its half, at the right, where one goes on.
                    width = if (beside) half else LayoutParams.MATCH_PARENT
                    leftMargin = if (!beside) 0 else if (i > 0) epx(4) else if (shown.size == 1) half + epx(4) else 0
                    topMargin = if (beside || i == 0) 0 else epx(8)
                }
            }
            super.onMeasure(w, h)
        }
    }.apply {
        addView(first, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(second, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    fun full(above: Int) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = epx(above) }

    /** As wide as it has to be. */
    fun own(above: Int) = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = epx(above) }

    /** A page that can be moved up and down, with the thin line at its edge that says where one is. */
    fun scroll(what: View) = ScrollView(context).apply {
        isFillViewport = true
        scrollBarSize = epx(2)
        verticalScrollbarThumbDrawable = GradientDrawable().apply { setColor(part(0.5f)) }
        addView(what)
    }

    /** An entry of the list of pages: a picture, what it is, and something about it. Gives the row and the view of the last. */
    fun entry(icon: Int, title: Int, tap: () -> Unit): Pair<View, TextView> {
        val about = text(13f, soft)
        val row = row().apply {
            minimumHeight = epx(64)
            setPadding(epx(12), epx(8), epx(12), epx(8))
            background = pressed()
            addView(icon(icon, colors.accent), LinearLayout.LayoutParams(epx(32), epx(32)))
            addView(column().apply {
                addView(text().apply { setText(title) })
                addView(about, full(3))
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = epx(11) })
            setOnClickListener { tap() }
        }
        return row to about
    }

    /** One page goes and another comes in its place: Windows has the old one fade away and the new one grow into its place. */
    fun turn(from: View, to: View, deeper: Boolean) {
        to.animate().cancel()
        from.animate().cancel()
        from.visibility = View.VISIBLE
        from.animate().alpha(0f).scaleX(if (deeper) 1.04f else 0.96f).scaleY(if (deeper) 1.04f else 0.96f).setStartDelay(0).setDuration(100)
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    from.visibility = View.GONE
                }
            })
        to.visibility = View.VISIBLE
        to.alpha = 0f
        to.scaleX = if (deeper) 0.94f else 1.06f
        to.scaleY = to.scaleX
        to.animate().alpha(1f).scaleX(1f).scaleY(1f).setStartDelay(60).setDuration(330).setInterpolator(COMES).setListener(null)
    }

    companion object {
        private val COMES = PathInterpolator(0.1f, 0.9f, 0.2f, 1f)
        private val faces = HashMap<Face, Typeface>()

        /**
         * The font is copied into memory: the file belongs to Windows' drive, and an update of the image may put another one in
         * its place while it is in use. Chinese comes from Windows, too; it is large, so only who reads Chinese has it.
         */
        private fun load(context: Context, face: Face): Typeface? {
            val fonts = File(context.filesDir, FONTS)
            fun family(name: String, number: Int = 0): FontFamily {
                val bytes = File(fonts, name).inputStream().channel.use { c ->
                    ByteBuffer.allocateDirect(c.size().toInt()).also { while (it.hasRemaining() && c.read(it) >= 0) Unit }
                }
                bytes.flip()
                return FontFamily.Builder(Font.Builder(bytes).setTtcIndex(number).setWeight(if (number == 0) face.weight else 400).build()).build()
            }
            if (!File(fonts, face.file).isFile) return null
            return try {
                val all = Typeface.CustomFallbackBuilder(family(face.file))
                if (context.resources.configuration.locales[0].language == "zh" && File(fonts, CHINESE).isFile) all.addCustomFallback(chinese ?: family(CHINESE, 1).also { chinese = it })
                all.setStyle(FontStyle(face.weight, FontStyle.FONT_SLANT_UPRIGHT)).setSystemFallback(face.android).build()
            } catch (e: Exception) { // half of it, as the drive is just being made
                Log.i(Session.TAG, "font ${face.file}", e)
                null
            }
        }

        private const val FONTS = "windows/c/Windows/Fonts"
        private const val CHINESE = "msyh.ttc"
        private var chinese: FontFamily? = null

        /** The page goes on under Android's bars, on every version alike. */
        fun bars(activity: Activity) {
            activity.window.setDecorFitsSystemWindows(false)
            // Nothing that can be read is under the bar at the bottom: no veil there.
            activity.window.isNavigationBarContrastEnforced = false
        }

        /** Dark signs in Android's bars over a [light] page, and the other way round. */
        fun dress(activity: Activity, light: Boolean) = dress(activity.window.insetsController, light)

        fun dress(bars: WindowInsetsController?, light: Boolean) {
            val both = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            bars?.setSystemBarsAppearance(if (light) both else 0, both)
        }
    }
}

/** Windows' switch, with "On" or "Off" beside it. It can be tapped, or its knob pulled over. */
@SuppressLint("ViewConstructor")
class Toggle(context: Context, private val look: Look, title: Int, on: Boolean, turned: (Boolean) -> Unit) : CompoundButton(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var began = 0f
    private var pulled = false

    /** Where the knob is: 0 at the left, 1 at the right. */
    private var knob = if (on) 1f else 0f
    private var moves: ValueAnimator? = null

    init {
        val like = look.text()
        typeface = like.typeface
        setTextSize(TypedValue.COMPLEX_UNIT_PX, like.textSize)
        setTextColor(look.fore)
        includeFontPadding = false
        buttonDrawable = null
        background = null
        isClickable = true
        isFocusable = true
        gravity = Gravity.CENTER_VERTICAL
        minHeight = look.epx(32)
        setPadding(look.epx(WIDE + 12), 0, look.epx(12), 0)
        contentDescription = context.getString(title)
        isChecked = on
        setOnCheckedChangeListener { _, yes -> turned(yes) }
    }

    override fun getAccessibilityClassName(): CharSequence = android.widget.Switch::class.java.name

    override fun setChecked(yes: Boolean) {
        super.setChecked(yes)
        setText(if (yes) R.string.switch_on else R.string.switch_off)
        moves?.cancel()
        if (!isAttachedToWindow) return // the class above calls this before there is anything of this one
        moves = ValueAnimator.ofFloat(knob, if (yes) 1f else 0f).apply {
            duration = 130
            addUpdateListener {
                knob = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    @SuppressLint("ClickableViewAccessibility") // a tap goes to performClick() as ever
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val way = look.epx(WIDE - 20f)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                began = e.x
                pulled = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!pulled && abs(e.x - began) > slop) {
                    pulled = true
                    parent.requestDisallowInterceptTouchEvent(true)
                }
                if (pulled) {
                    knob = ((if (isChecked) 1f else 0f) + (e.x - began) / way).coerceIn(0f, 1f)
                    invalidate()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (pulled) {
                isPressed = false
                cancelPendingInputEvents()
                isChecked = if (e.actionMasked == MotionEvent.ACTION_UP) knob > 0.5f else isChecked
                val end = MotionEvent.obtain(e).apply { action = MotionEvent.ACTION_CANCEL }
                super.onTouchEvent(end)
                end.recycle()
                return true
            }
        }
        return super.onTouchEvent(e)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val high = look.epx(20f)
        val wide = look.epx(WIDE.toFloat())
        val line = look.epx(2f)
        val top = (height - high) / 2
        paint.style = Paint.Style.FILL
        if (isChecked) {
            paint.color = if (isPressed) look.part(0.4f) else look.colors.accent
            canvas.drawRoundRect(0f, top, wide, top + high, high / 2, high / 2, paint)
        } else {
            if (isPressed) {
                paint.color = look.part(0.4f)
                canvas.drawRoundRect(0f, top, wide, top + high, high / 2, high / 2, paint)
            }
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = line
            paint.color = look.part(0.8f)
            canvas.drawRoundRect(line / 2, top + line / 2, wide - line / 2, top + high - line / 2, high / 2, high / 2, paint)
            paint.style = Paint.Style.FILL
        }
        paint.color = if (isChecked) Color.WHITE else look.part(0.8f)
        canvas.drawCircle(high / 2 + knob * (wide - high), height / 2f, look.epx(5f), paint)
    }

    private companion object {
        const val WIDE = 44
    }
}

/** Windows' line of progress. [done] null: nobody can say how much, and five dots run through. */
@SuppressLint("ViewConstructor")
class Bar(context: Context, private val look: Look) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var drawn = 0f
    private var follow: ValueAnimator? = null

    var done: Float? = null
        set(to) {
            if (field == to) return
            val from = if (field == null) 0f else drawn
            field = to
            follow?.cancel()
            // The numbers come in steps, and it follows.
            if (to != null) follow = ValueAnimator.ofFloat(from, to).apply {
                duration = 350
                addUpdateListener {
                    drawn = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
            invalidate()
        }

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(getDefaultSize(0, w), look.epx(4))

    override fun onDraw(canvas: Canvas) {
        val (w, h) = width.toFloat() to height.toFloat()
        if (done != null) {
            paint.color = look.part(0.2f)
            canvas.drawRect(0f, 0f, w, h, paint)
            paint.color = look.colors.accent
            canvas.drawRect(0f, 0f, w * drawn, h, paint)
            return
        }
        paint.color = look.colors.accent
        val moves = ValueAnimator.areAnimatorsEnabled()
        val now = SystemClock.uptimeMillis() % ROUND
        for (i in 0 until 5) {
            val t = if (moves) (now - i * 167) / 2600f else 0.42f + i * 0.04f
            if (t !in 0f..1f) continue
            val x = 2 * t - 1 // quick at both ends, slow in the middle
            canvas.drawCircle(w * (0.5f + 0.38f * x * x * x + 0.12f * x), h / 2, h / 2, paint)
        }
        if (moves) postInvalidateOnAnimation()
    }

    private companion object {
        const val ROUND = 3800L
    }
}

/** Windows' ring of dots that run round and wait for each other: something goes on, and nobody can say how long. */
@SuppressLint("ViewConstructor")
class Dots(context: Context, private val look: Look) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = look.colors.accent }

    override fun onDraw(canvas: Canvas) {
        val dot = width / 20f
        val r = width / 2f - dot
        val moves = ValueAnimator.areAnimatorsEnabled()
        val now = (SystemClock.uptimeMillis() % ROUND) / 1000f
        for (i in 0 until 6) {
            val t = if (moves) now - i * 0.167f else 0.3f + i * 0.1f
            if (t !in 0f..TIMES.last()) continue
            val k = (1 until TIMES.size).first { t <= TIMES[it] }
            val part = WAYS[k - 1].getInterpolation((t - TIMES[k - 1]) / (TIMES[k] - TIMES[k - 1]))
            val angle = Math.toRadians((ANGLES[k - 1] + (ANGLES[k] - ANGLES[k - 1]) * part - i * 6 - 90).toDouble())
            canvas.drawCircle(width / 2f + r * cos(angle).toFloat(), height / 2f + r * sin(angle).toFloat(), dot, paint)
        }
        if (moves) postInvalidateOnAnimation()
    }

    private companion object {
        const val ROUND = 4400L

        /** Where a dot is after so many seconds, in degrees, and how it gets there. */
        val TIMES = floatArrayOf(0f, 0.433f, 1.2f, 1.617f, 2.017f, 2.783f, 3.217f)
        val ANGLES = floatArrayOf(-110f, 10f, 93f, 205f, 357f, 439f, 585f)
        val WAYS = arrayOf(
            PathInterpolator(0.02f, 0.33f, 0.38f, 0.77f),
            PathInterpolator(0f, 0f, 1f, 1f),
            PathInterpolator(0.57f, 0.17f, 0.95f, 0.75f),
            PathInterpolator(0f, 0.19f, 0.07f, 0.72f),
            PathInterpolator(0f, 0f, 1f, 1f),
            PathInterpolator(0f, 0f, 0.95f, 0.37f),
        )
    }
}
