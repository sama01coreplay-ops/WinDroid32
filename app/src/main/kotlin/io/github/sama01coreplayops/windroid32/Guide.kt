package io.github.sama01coreplayops.windroid32

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.provider.Settings
import android.view.WindowInsets
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** How to lift Android's limit of child processes, step by step. Goes on by itself when it sees that it is lifted. */
@SuppressLint("ViewConstructor")
class Guide(private val activity: Activity, private val look: Look, private val limit: ChildLimit, private val start: () -> Unit, private val despite: () -> Unit) : ScrollView(activity) {
    private val page = look.column()
    private var computer = false

    init {
        setBackgroundColor(look.back)
        isFillViewport = true
        visibility = GONE
        page.setPadding(look.epx(24), look.epx(88), look.epx(24), look.epx(24))
        addView(page)
        // It ends above Android's keys: a link under them could not be tapped.
        setOnApplyWindowInsetsListener { v, insets ->
            v.setPadding(0, 0, 0, insets.getInsets(WindowInsets.Type.systemBars()).bottom)
            insets
        }
    }

    fun show(yes: Boolean) {
        visibility = if (yes) VISIBLE else GONE
        if (yes) draw()
    }

    /** The user may have been in Android's settings. */
    fun look() {
        if (visibility != VISIBLE) return
        if (limit.lifted()) start() else draw()
    }

    private fun draw() {
        page.removeAllViews()
        add(look.text(24f, face = Look.Face.LIGHT), R.string.limit_title, 0)
        add(look.text(), R.string.limit_why, 14)
        if (!limit.computerOnly) {
            val seen = limit.developer()
            add(look.heading(), if (seen) R.string.limit_step1_done else R.string.limit_step1, 32)
            if (!seen) {
                add(look.text(color = look.soft), R.string.limit_step1_how, 8)
                button(R.string.limit_about) { open(Settings.ACTION_DEVICE_INFO_SETTINGS, "build_number") }
            }
            add(look.heading(), R.string.limit_step2, 32)
            add(look.text(color = look.soft), R.string.limit_step2_how, 8)
            button(R.string.limit_developer) { open(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, "disable_phantom_process_monitor") }
        }
        if (limit.computerOnly || computer) commands() else page.addView(look.link(R.string.limit_computer) {
            computer = true
            draw()
        }, look.own(24))
        page.addView(look.link(R.string.limit_despite, despite), look.own(if (limit.computerOnly || computer) 24 else 8))
        add(look.text(13f, look.soft), R.string.limit_despite_how, 0)
    }

    private fun commands() {
        add(look.text(color = look.soft), if (limit.computerOnly) R.string.limit_computer_only else R.string.limit_computer, 24)
        if (listOf("xiaomi", "redmi", "poco").any { it in Build.MANUFACTURER.lowercase() }) add(look.text(color = look.soft), R.string.limit_xiaomi, 4)
        page.addView(look.text(12f).apply {
            setBackgroundColor(look.chrome)
            val p = look.epx(12)
            setPadding(p, p, p, p)
            text = ChildLimit.COMMANDS
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }, look.full(8))
        val copy = look.button(R.string.copy) {
            activity.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("adb", ChildLimit.COMMANDS))
            if (Build.VERSION.SDK_INT < 33) Toast.makeText(activity, R.string.copied, Toast.LENGTH_SHORT).show()
        }
        if (limit.computerOnly) page.addView(look.pair(look.button(R.string.limit_told) {
            limit.told = true
            start()
        }, copy), look.full(14)) else page.addView(copy, look.own(14))
    }

    /** `entry`: what Android's own Settings scrolls to and marks. Others do not know it and show the page from its top. */
    private fun open(page: String, entry: String) {
        if (activity.settingsBarred()) return
        runCatching { activity.startActivity(Intent(page).putExtra(":settings:fragment_args_key", entry)) }
            .onFailure { runCatching { activity.startActivity(Intent(Settings.ACTION_SETTINGS)) } }
    }

    private fun add(view: TextView, what: Int, above: Int) {
        view.setText(what)
        page.addView(view, look.full(above))
    }

    private fun button(what: Int, tap: () -> Unit) = page.addView(look.button(what, tap), look.own(14))
}
