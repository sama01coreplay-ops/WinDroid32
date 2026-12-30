package io.github.sama01coreplayops.windroid32

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.VibratorManager
import android.util.Log

/**
 * The phone's vibration motor for Windows: `V <strength>` turns it on, 1 to 100 percent strong, and `V 0` off
 * (kernel/src/nt/haptics.hpp). Windows keeps the time itself, and has its own switches for what may vibrate.
 */
class Motor(context: Context) {
    private val vibrator = vibrator(context)
    private val main = Handler(context.mainLooper)
    /** Unless the motor was started anew while this waited for its turn. */
    private val off = Runnable { synchronized(this) { if (SystemClock.uptimeMillis() >= since + SHORTEST) stop() } }
    private var runs = false
    private var since = 0L

    /** On any thread; on the link's, so that a busy main thread does not make a vibration longer. */
    @Synchronized
    fun take(line: String) {
        val strength = line.substringAfter(' ').toIntOrNull() ?: return
        if (strength > 0) return start(strength.coerceAtMost(100))
        val left = since + SHORTEST - SystemClock.uptimeMillis()
        if (runs && left > 0) main.postDelayed(off, left) else stop()
    }

    /** Windows has ended, or the connection to it. */
    @Synchronized
    fun stop() {
        main.removeCallbacks(off)
        if (runs) attempt { vibrator.cancel() }
        runs = false
    }

    private fun start(strength: Int) {
        main.removeCallbacks(off)
        runs = true
        since = SystemClock.uptimeMillis()
        // Without control over the strength Android runs the motor at the only one it has.
        val effect = VibrationEffect.createOneShot(LONGEST, (strength * 255 / 100).coerceAtLeast(1))
        attempt {
            // As media, like all of Windows' sound: with Android's "touch feedback" off, a program's vibration would be lost too.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) vibrator.vibrate(effect)
            else vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_MEDIA))
        }
    }

    /** A phone whose service fails does not vibrate; the link's thread has more to do than that. */
    private fun attempt(what: () -> Unit) {
        runCatching(what).onFailure { Log.w(TAG, "the motor", it) }
    }

    companion object {
        private const val TAG = "W10M"
        /** In ms. A motor needs some time before it is felt at all; Windows also asks for a few ms. */
        private const val SHORTEST = 30L
        /** Should the end never be heard. Windows' programs vibrate for 5 s at most. */
        private const val LONGEST = 10_000L

        private fun vibrator(context: Context) = context.getSystemService(VibratorManager::class.java).defaultVibrator

        /** Tablets have none: then Windows gets none either, and shows no switches for it. */
        fun exists(context: Context) = vibrator(context).hasVibrator()
    }
}
