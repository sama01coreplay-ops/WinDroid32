package io.github.sama01coreplayops.windroid32

import android.annotation.SuppressLint
import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.text.LineBreaker
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * What is seen while Windows is not there: how far it is, what went wrong, or that it is off. As Windows shows itself when a
 * phone starts: its sign in the middle, the running dots or a line of progress below, and what there is to decide at the foot.
 */
@SuppressLint("ViewConstructor")
class Panel(activity: Activity, private val look: Look, private val session: Session, private val import: () -> Unit, private val logs: () -> Unit) : ScrollView(activity) {
    private val above = View(activity)
    private val logo = look.icon(R.drawable.ic_tiles, look.colors.accent)
    private val title = look.text(24f, face = Look.Face.LIGHT).centred()
    private val compileCount = look.text(13f, look.soft).apply {
        isSingleLine = true
        maxLines = 1
        gravity = Gravity.START
    }
    private val compilePct = look.text(13f, look.soft).apply {
        isSingleLine = true
        maxLines = 1
        gravity = Gravity.END
    }
    private val compileHeader = look.row().apply {
        visibility = GONE
        addView(compileCount, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        addView(compilePct, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }
    private val bar = Bar(activity, look)
    private val compileFile = look.text(13f, look.soft).apply {
        isSingleLine = true
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.MIDDLE
        gravity = Gravity.CENTER
        visibility = GONE
    }
    private val percent = look.text().centred()
    private val amount = look.text(13f, look.soft).centred()
    private val pace = look.text(13f, look.soft).centred()
    private val dots = Dots(activity, look)
    private val hint = look.text(15f, look.soft).centred()
    private val detail = look.text(11f, look.soft).apply {
        typeface = Typeface.MONOSPACE
        setBackgroundColor(look.chrome)
        val p = look.epx(12)
        setPadding(p, p, p, p)
        setTextIsSelectable(true)
    }
    private val first = look.button()
    private val second = look.button()
    private val third = look.link(R.string.skip_update) {}

    private fun TextView.centred() = apply {
        gravity = Gravity.CENTER
        breakStrategy = LineBreaker.BREAK_STRATEGY_BALANCED
    }

    init {
        setBackgroundColor(look.back)
        isFillViewport = true
        val body = look.column().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(look.epx(24), look.epx(88), look.epx(24), look.epx(24))
            addView(above, LinearLayout.LayoutParams(1, 0))
            addView(logo, LinearLayout.LayoutParams(look.epx(80), look.epx(80)))
            addView(title, look.full(32))
            addView(compileHeader, look.full(20).apply {
                marginStart = look.epx(12)
                marginEnd = look.epx(12)
            })
            addView(bar, look.full(10).apply {
                marginStart = look.epx(12)
                marginEnd = look.epx(12)
            })
            addView(compileFile, look.full(10).apply {
                marginStart = look.epx(12)
                marginEnd = look.epx(12)
            })
            addView(percent, look.full(12))
            addView(amount, look.full(6))
            addView(pace, look.full(4))
            addView(hint, look.full(12))
            addView(dots, LinearLayout.LayoutParams(look.epx(40), look.epx(40)).apply { topMargin = look.epx(32) })
            addView(detail, look.full(16))
            addView(View(activity), LinearLayout.LayoutParams(1, look.epx(24), 1f))
            addView(look.pair(first, second), look.full(0))
            addView(third, look.own(8))
        }
        addView(body)
        setOnApplyWindowInsetsListener { _, insets ->
            val bottom = insets.getInsets(WindowInsets.Type.systemBars()).bottom
            body.setPadding(body.paddingLeft, body.paddingTop, body.paddingRight, look.epx(24) + bottom)
            insets
        }
    }

    /** The sign stays where it is, whatever comes below it: in the upper third. */
    override fun onMeasure(w: Int, h: Int) {
        above.layoutParams.height = MeasureSpec.getSize(h) * 16 / 100
        super.onMeasure(w, h)
    }

    private fun write(view: TextView, text: CharSequence?) {
        view.visibility = if (text.isNullOrEmpty()) GONE else VISIBLE
        if (view.text.toString() != text.toString()) view.text = text
    }

    private fun button(button: TextView, text: Int?, tap: () -> Unit = {}) {
        button.visibility = if (text == null) GONE else VISIBLE
        if (text != null) button.setText(text)
        button.setOnClickListener { tap() }
    }

    fun show(s: Session.State) {
        val c = context
        val work = s as? Session.State.Unpacking
        val busy = work != null || s == Session.State.Starting || s == Session.State.Closing
        logo.imageTintList = ColorStateList.valueOf(if (busy) look.colors.accent else look.part(0.4f))
        val compiling = work?.work == Windows.Work.COMPILE
        // Nobody can say yet how much it is: the dots run through the line, which is there already.
        val line = work != null && (work.done != null || work.work == Windows.Work.DOWNLOAD || compiling)
        bar.visibility = if (line) VISIBLE else GONE
        bar.done = work?.done
        dots.visibility = if (busy && !line) VISIBLE else GONE
        if (compiling) {
            compileHeader.visibility = VISIBLE
            compileCount.text = work!!.counter.orEmpty()
            compilePct.text = work.done?.let { "${(it * 100).toInt()}%" }.orEmpty()
            compileFile.visibility = VISIBLE
            compileFile.text = work.amount.orEmpty()
            write(percent, null)
            write(amount, null)
            write(pace, null)
        } else {
            compileHeader.visibility = GONE
            compileFile.visibility = GONE
            write(percent, work?.done?.let { "${(it * 100).toInt()}%" })
            write(amount, work?.amount)
            write(pace, work?.pace)
        }
        // Their lines are kept free until they are known, or everything would move then.
        if (work?.work == Windows.Work.DOWNLOAD) for (v in listOf(percent, pace)) if (v.visibility == GONE) v.visibility = INVISIBLE
        write(detail, null)
        button(first, null)
        button(second, null)
        button(third, null)
        when (s) {
            is Session.State.Unpacking -> {
                write(title, c.getString(s.work.title))
                write(hint, c.getString(s.work.hint))
                if (s.work == Windows.Work.DOWNLOAD) {
                    button(first, R.string.pick, import)
                    button(second, R.string.cancel_download, session::cancelDownload)
                }
            }
            Session.State.Starting -> {
                write(title, c.getString(if (session.settingUp) R.string.setting_up else R.string.starting))
                write(hint, if (session.settingUp) c.getString(R.string.setting_up_hint) else null)
            }
            Session.State.Closing -> {
                write(title, c.getString(R.string.closing))
                write(hint, c.getString(if (session.goesOn) R.string.closing_then else R.string.closing_hint))
            }
            is Session.State.Choose -> {
                write(title, c.getString(if (s.wrong != null) R.string.ask_wrong else s.ask.title))
                write(hint, s.wrong ?: c.getString(s.ask.text, session.windows.imageTag))
                val what = when {
                    session.windows.downloaded() > 0 -> R.string.download_go_on
                    s.wrong != null -> R.string.retry
                    s.ask == Windows.Ask.UPDATE -> R.string.download_update
                    else -> R.string.download_image
                }
                button(first, what, session::download)
                button(second, R.string.pick, import)
                if (!session.windows.lacksPack()) button(third, R.string.skip_update, session::skipImageUpdate)
            }
            is Session.State.Failed -> {
                write(title, c.getString(R.string.failed))
                // The end of the log may follow what is said about it.
                write(hint, s.why.substringBefore("\n\n"))
                write(detail, s.why.substringAfter("\n\n", "").trim())
                button(first, R.string.retry) { session.start() }
                button(second, R.string.view_log, logs)
            }
            Session.State.Off -> {
                write(title, c.getString(R.string.off))
                write(hint, c.getString(R.string.off_hint))
                button(first, R.string.turn_on) { session.start() }
            }
            // The page of the limit, and Windows itself, are over it or in its place.
            Session.State.Limited, Session.State.Running -> {
                write(title, null)
                write(hint, null)
            }
        }
    }
}
