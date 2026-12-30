package io.github.sama01coreplayops.windroid32

import android.net.Network
import android.os.Handler
import android.os.SystemClock
import java.net.HttpURLConnection
import java.net.URL

/**
 * Whether the internet is behind a network in which Android does not find it. Android asks a server of its maker's, and where
 * that one cannot be reached it says "no internet" of a network that has it; Windows would then say the same to its programs.
 * So this asks what Windows itself would ask, http://www.msftconnecttest.com/connecttest.txt, and believes only the exact
 * answer, which no page to sign in gives. `onNews` is called when `found` changes.
 *
 * It asks only while Windows is to be seen, and only when Android has had some time: on most phones it never does.
 * For the main thread.
 */
class Internet(private val main: Handler, private val onNews: () -> Unit) {
    var found = false
        private set

    private var network: Network? = null
    private var seen = false
    /** Asked and heard, until the network changes. */
    private var settled = false
    private var asking = false
    private var failed = 0
    /** When to ask next, by the clock of the handler. */
    private var due = 0L
    /** Counts networks: an answer about an earlier one is not heard. */
    private var round = 0
    private val next = Runnable { ask() }

    /** The network that Android is in doubt about; null: there is none. */
    fun doubt(which: Network?) {
        if (which == network) return
        network = which
        found = false
        again()
    }

    /** Something about the network has changed: ask anew. What was found holds until then. */
    fun again() {
        round++
        settled = false
        asking = false
        failed = 0
        due = SystemClock.uptimeMillis() + FIRST
        plan()
    }

    /** Whether the screen of Windows is to be seen. */
    fun seen(yes: Boolean) {
        seen = yes
        plan()
    }

    private fun plan() {
        main.removeCallbacks(next)
        if (seen && network != null && !settled && !asking) main.postAtTime(next, due)
    }

    private fun ask() {
        val on = network ?: return
        val mine = round
        asking = true
        Thread({
            // Whatever goes wrong here is a no: Windows runs in this app, and must not end over a question.
            val yes = runCatching { answers(on) }.getOrDefault(false)
            main.post { if (round == mine) heard(yes) }
        }, "internet").start()
    }

    private fun heard(yes: Boolean) {
        asking = false
        settled = yes
        if (!yes) {
            due = SystemClock.uptimeMillis() + AGAIN[minOf(failed, AGAIN.size - 1)]
            failed++
        }
        plan()
        if (yes == found) return
        found = yes
        onNews()
    }

    private fun answers(on: Network): Boolean {
        val c = on.openConnection(URL("http://$HOST/connecttest.txt")) as HttpURLConnection
        try {
            c.connectTimeout = 5000
            c.readTimeout = 5000
            c.instanceFollowRedirects = false
            c.useCaches = false
            // As Windows calls itself in this request. Android's own name would say which phone it is.
            c.setRequestProperty("User-Agent", "Microsoft NCSI")
            c.setRequestProperty("Connection", "close")
            if (c.responseCode != 200) return false
            // One byte more than the answer has, to see that there is none.
            val got = ByteArray(ANSWER.length + 1)
            var n = 0
            c.inputStream.use {
                while (n < got.size) {
                    val more = it.read(got, n, got.size - n)
                    if (more < 0) break
                    n += more
                }
            }
            return String(got, 0, n, Charsets.US_ASCII) == ANSWER
        } finally {
            c.disconnect()
        }
    }

    private companion object {
        /** The only host that this app may talk to without encryption: res/xml/network_security.xml. */
        const val HOST = "www.msftconnecttest.com"
        const val ANSWER = "Microsoft Connect Test"

        /** Android's own answer takes a second or two. In milliseconds, as the times after that. */
        const val FIRST = 5_000L
        val AGAIN = longArrayOf(30_000, 120_000, 600_000)
    }
}
