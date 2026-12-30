package io.github.sama01coreplayops.windroid32

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import java.io.FileDescriptor

/**
 * Plays what Windows has mixed. The library has a thread of its own that opens, feeds and reopens Android's stream.
 * All four are called on Sound's thread only: after close() the number is worthless, and nobody checks that.
 */
internal object Speaker {
    init {
        System.loadLibrary("w10msound")
    }

    /** Takes the descriptor over in any case. 0: it is not the memory it should be; the other three do nothing with 0. */
    @JvmStatic external fun open(fd: Int): Long

    /** Returns when nothing uses the memory any more. It waits for Android to close a stream: never on the main thread. */
    @JvmStatic external fun close(speaker: Long)

    /** 100: as Windows has mixed it. 0: no stream at all; Windows plays on by the clock, unheard. A change is spread over 10 ms. */
    @JvmStatic external fun loudness(speaker: Long, percent: Int)

    /** 0: nothing plays. 1: Android has a stream. Less than 0: Windows plays, and Android gives none (AAUDIO_ERROR_*); it is tried each second. */
    @JvmStatic external fun state(speaker: Long): Int
}

// ==== Sound.kt =============================================================================================================

/**
 * One for each start of Windows, like Device: made with the Link, stopped with it. Its methods can be called from any
 * thread; everything happens on its own.
 */
class Sound(private val context: Context, private val hint: (Hint) -> Boolean) {
    /** Windows plays, and nothing is heard: each is told once, by `hint` on Sound's thread. False: not now, ask again. */
    enum class Hint { ANOTHER_APP_PLAYS, NO_STREAM }

    private val thread = HandlerThread("sound").apply { start() }
    private val handler = Handler(thread.looper)
    private val turn = Any()
    private val watch = Any()
    private val audio = context.getSystemService(AudioManager::class.java)

    // From here on for the thread only.
    private var speaker = 0L
    private var plays = false
    private var allowed = 100       // percent, by the focus
    private var unplugged = false
    private val told = mutableSetOf<Hint>()

    private val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
        .setAcceptsDelayedFocusGain(true) // during a call: Android says AUDIOFOCUS_GAIN when it is over
        .setOnAudioFocusChangeListener({ change ->
            allowed = when (change) {
                AudioManager.AUDIOFOCUS_GAIN -> 100
                // Android lowers other players by itself, but not AAudio ones (PlaybackActivityMonitor, UNDUCKABLE_PLAYER_TYPES).
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> 25
                else -> 0 // a call, or another player. Windows' programs are not stopped by it, they are only not heard.
            }
            apply()
        }, handler)
        .build()

    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            unplugged = true
            apply()
        }
    }

    init {
        // A broadcast of the system's own: it needs no RECEIVER_EXPORTED.
        context.registerReceiver(noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), null, handler)
    }

    /** The first line about sound of a connection brings the memory. Whoever calls this has given the descriptor away. */
    fun memory(d: FileDescriptor) {
        val fd = ParcelFileDescriptor.dup(d).detachFd()
        android.system.Os.close(d)
        if (!handler.post { drop(); speaker = Speaker.open(fd); apply() }) ParcelFileDescriptor.adoptFd(fd).close() // stopped already
    }

    /**
     * Windows begins to play or stops. Its engine stops 210 ms after each sound (measured), so every click brings two lines.
     * Android's focus follows later: only what still plays after 700 ms asks for it, as a click must not stop another app's
     * music, and 3 s after the end it is given back.
     */
    fun plays(now: Boolean) {
        handler.post {
            handler.removeCallbacksAndMessages(turn)
            if (now && !plays) { // something new begins, after 3 s of silence: not the next song of those who unplugged
                unplugged = false
                allowed = if (call()) 0 else 100
            }
            if (now != plays) handler.postDelayed({ settle(now) }, turn, if (now) 700 else 3000)
            apply()
        }
    }

    /** The connection has ended. The memory would say "plays" for ever if Windows was killed while it did. */
    fun gone() {
        handler.post { drop() }
    }

    /** A volume key: the user's hand is on it. After the loss of the focus or of the headphones it is heard again. */
    fun touched() {
        handler.post {
            unplugged = false
            if (plays && allowed == 0) ask()
            apply()
        }
    }

    /** "Volume up" was pressed, and Windows is at its top already: now Android's volume goes up, a step for each press. */
    fun louder() {
        handler.post { audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI) }
    }

    /** Does not wait. The library may need a moment to close the stream; the next Windows has a Sound of its own. */
    fun stop() {
        context.unregisterReceiver(noisy)
        handler.post { drop() }
        thread.quitSafely() // what was posted until now is still done
    }

    private fun drop() {
        handler.removeCallbacksAndMessages(turn)
        if (plays) settle(false)
        if (speaker != 0L) Speaker.close(speaker)
        speaker = 0
    }

    private fun settle(now: Boolean) {
        plays = now
        if (now) ask() else audio.abandonAudioFocusRequest(request)
        handler.removeCallbacksAndMessages(watch)
        look()
    }

    /** Of the phone or of an app. The focus is not asked for yet when a sound begins, but nothing is to be heard in a call. */
    private fun call() = audio.mode.let { it == AudioManager.MODE_IN_CALL || it == AudioManager.MODE_IN_COMMUNICATION }

    /** Refused during a call, and (Android 17) when the app is neither visible nor has its foreground service. */
    private fun ask() { // DELAYED is 0 percent, too
        allowed = if (audio.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) 100 else 0
    }

    private fun look() {
        apply()
        if (plays) handler.postDelayed(::look, watch, 1000) // the state and Android's volume have no event for us
    }

    private fun apply() {
        if (speaker == 0L) return
        Speaker.loudness(speaker, if (unplugged) 0 else allowed)
        val now = when {
            !plays || unplugged -> null
            // The user's own choice, and a volume key shows it: nothing to tell, of the others neither.
            audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0 -> null
            allowed == 0 -> Hint.ANOTHER_APP_PLAYS
            Speaker.state(speaker) < 0 -> Hint.NO_STREAM
            else -> null
        }
        if (now != null && now !in told && hint(now)) told.add(now)
    }
}

