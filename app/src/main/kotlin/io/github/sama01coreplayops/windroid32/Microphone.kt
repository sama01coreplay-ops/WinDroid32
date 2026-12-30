package io.github.sama01coreplayops.windroid32

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.system.Os
import java.io.FileDescriptor

/**
 * Hears for Windows. The library has a thread of its own that opens and closes Android's stream.
 * All three are called on Microphone's thread only: after close() the number is worthless, and nobody checks that.
 */
internal object Ear {
    init {
        System.loadLibrary("w10msound")
    }

    /** Takes the descriptor over in any case. 0: it is not the memory it should be; the other two do nothing with 0. */
    @JvmStatic external fun open(fd: Int): Long

    /** Returns when nothing uses the memory any more. It waits for Android to close a stream: never on the main thread. */
    @JvmStatic external fun close(ear: Long)

    /** Whether the microphone may be open while a Windows program records. At first it may not. */
    @JvmStatic external fun listen(ear: Long, yes: Boolean)
}

/**
 * The phone's microphone for Windows. It is open only while a Windows program records, the screen of Windows is to be seen
 * and the user allows it; Android shows its sign just as long. Otherwise the program records silence, and goes on: so Camera
 * makes a video even for those who do not want to be heard.
 */
class Microphone(private val context: Context) {
    /** On the main thread: a Windows program records, and the user has not been asked. The activity does that. */
    var onAsk: () -> Unit = {}
    /** Whether that question is still open. */
    @Volatile var asking = false
        private set

    private val main = Handler(context.mainLooper)
    // Everything below happens on this thread.
    private val handler = Handler(HandlerThread("microphone").apply { start() }.looper)
    private var ear = 0L
    private var records = false
    private var seen = false
    /** The user has said no: until the app starts anew they are not asked again, or each video would bring the question. */
    private var refused = false

    /** Whether the screen of Windows is to be seen. */
    fun seen(yes: Boolean) {
        handler.post {
            seen = yes
            settle()
        }
    }

    /** What the user has said to the question. */
    fun answered(yes: Boolean) {
        asking = false
        handler.post {
            refused = !yes
            settle()
        }
    }

    /** "R 1": a program begins to record, "R 0": none does any more. On a thread of the link; with the first comes the memory. */
    fun take(line: String, descriptor: FileDescriptor?) {
        val fd = descriptor?.let { d -> ParcelFileDescriptor.dup(d).detachFd().also { Os.close(d) } }
        handler.post {
            if (fd != null) {
                forget()
                ear = Ear.open(fd)
            }
            records = line == "R 1"
            settle()
        }
    }

    /** The connection to Windows has ended. */
    fun gone() {
        handler.post { forget() }
    }

    private fun forget() {
        Ear.close(ear)
        ear = 0
        records = false
        asking = false
    }

    private fun settle() {
        val allowed = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        Ear.listen(ear, seen && allowed)
        if (!records || allowed || refused || asking) return
        asking = true
        main.post { onAsk() }
    }
}
