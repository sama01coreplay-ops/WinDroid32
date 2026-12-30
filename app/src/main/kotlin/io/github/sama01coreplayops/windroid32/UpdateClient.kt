package io.github.sama01coreplayops.windroid32

import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.security.MessageDigest

/**
 * Fetches [UpdateManifest] and downloads update APKs through [GitHubMirrors], respecting the user's
 * selected mirror first and automatically failing over across mirrors with HTTP Range resume and
 * speed watchdog (adapted from WindySha/Ditto `UpdateClient`).
 */
class UpdateClient(
    private val mirrors: GitHubMirrors,
) {
    /** Fetches the latest published [UpdateManifest], or null if no update release exists yet (404). */
    fun latest(cancelled: () -> Boolean = { false }): UpdateManifest? {
        val tried = mutableSetOf<String>()
        var base: String? = mirrors.first(
            UpdateManifest.LATEST_PATH,
            expectBinary = false,
            cancelled = cancelled,
        )
        var notFoundOnOfficial = false
        var notFoundCount = 0
        var failure: IOException? = null

        while (base != null && tried.size < MAX_MANIFEST_ATTEMPTS) {
            if (cancelled()) throw IOException("cancelled")
            tried += base
            val host = GitHubMirrors.hostOf(base)
            try {
                val (status, text) = getText(GitHubMirrors.urlOf(base, UpdateManifest.LATEST_PATH), cancelled)
                when (status) {
                    HttpURLConnection.HTTP_OK -> {
                        val parsed = UpdateManifest.parseOrNull(text)
                        if (parsed != null) {
                            Log.i(TAG, "Manifest v${parsed.versionName} (${parsed.versionCode}) from $host")
                            return parsed
                        }
                        failure = IOException("$host served invalid ${UpdateManifest.FILE_NAME}")
                    }
                    HttpURLConnection.HTTP_NOT_FOUND -> {
                        notFoundCount++
                        if (base == mirrors.official) {
                            notFoundOnOfficial = true
                            break
                        }
                    }
                    else -> failure = IOException("HTTP $status from $host")
                }
            } catch (e: IOException) {
                if (cancelled()) throw e
                failure = IOException("$host: ${e.message ?: e.javaClass.simpleName}", e)
            }
            Log.i(TAG, "No update manifest from $host (${failure?.message ?: "HTTP 404"})")
            base = mirrors.next(
                UpdateManifest.LATEST_PATH,
                tried,
                expectBinary = false,
                cancelled = cancelled,
            )
        }

        if (notFoundOnOfficial || (notFoundCount > 0 && failure == null)) return null
        throw failure ?: IOException("No update source answered")
    }

    /**
     * Downloads [update]'s APK into [part] (resuming any partial bytes already present) and returns
     * once the whole file is written and its SHA-256 matches [update.sha256].
     */
    fun download(
        update: UpdateManifest,
        part: File,
        cancelled: () -> Boolean = { false },
        progress: (bytes: Long, host: String) -> Unit,
    ) {
        val tried = mutableSetOf<String>()
        val slow = mutableListOf<String>()
        var base = mirrors.first(update.apkPath, expectBinary = true, cancelled = cancelled)
        var patient = false
        var attempt = 0

        while (true) {
            if (cancelled()) throw IOException("cancelled")
            attempt++
            tried += base
            val host = GitHubMirrors.hostOf(base)
            val failure: IOException? = try {
                when (fetch(base, update, part, giveUpIfSlow = !patient, cancelled = cancelled, progress = progress)) {
                    Fetched.WHOLE -> {
                        if (sha256(part, cancelled) == update.sha256) return
                        part.delete()
                        IOException("$host served a file whose SHA-256 doesn't match")
                    }
                    Fetched.TOO_SLOW -> {
                        slow += base
                        null
                    }
                }
            } catch (e: IOException) {
                if (cancelled()) throw e
                IOException("$host: ${e.message ?: e.javaClass.simpleName}", e)
            }

            Log.i(TAG, "APK download from $host stopped at ${part.length()}/${update.size}: ${failure?.message ?: "too slow"}")
            if (attempt >= MAX_DOWNLOAD_ATTEMPTS) {
                throw failure ?: IOException("Every update mirror was too slow")
            }
            val next = mirrors.next(update.apkPath, tried, expectBinary = true, cancelled = cancelled)
                ?: slow.firstOrNull()?.also { patient = true }
            base = next ?: throw failure ?: IOException("No other update mirror works")
        }
    }

    private enum class Fetched { WHOLE, TOO_SLOW }

    private fun fetch(
        base: String,
        update: UpdateManifest,
        part: File,
        giveUpIfSlow: Boolean,
        cancelled: () -> Boolean,
        progress: (bytes: Long, host: String) -> Unit,
    ): Fetched {
        val host = GitHubMirrors.hostOf(base)
        var have = if (part.isFile) part.length() else 0L
        if (have > update.size) {
            part.delete()
            have = 0L
        }
        if (have == update.size) return Fetched.WHOLE

        val conn = mirrors.open(
            GitHubMirrors.urlOf(base, update.apkPath),
            rangeHeader = if (have > 0L) "bytes=$have-" else null,
            acceptHeader = "application/vnd.android.package-archive, application/octet-stream",
            connectTimeoutMs = 12_000,
            readTimeoutMs = 30_000,
            trackActive = true,
            cancelled = cancelled,
        )
        try {
            val code = conn.responseCode
            val contentType = conn.contentType.orEmpty()
            if (contentType.startsWith("text/", ignoreCase = true)) {
                throw IOException("$host served a text/HTML page instead of the APK")
            }
            val append = when (code) {
                HttpURLConnection.HTTP_PARTIAL -> {
                    val rangeStart = parseRangeStart(conn.getHeaderField("Content-Range"))
                    if (rangeStart != have) throw IOException("$host sent unexpected Content-Range (${conn.getHeaderField("Content-Range")})")
                    true
                }
                HttpURLConnection.HTTP_OK -> false
                416 -> {
                    if (have == update.size) return Fetched.WHOLE
                    part.delete()
                    throw IOException("HTTP 416")
                }
                else -> throw IOException("HTTP $code")
            }
            if (!append) have = 0L
            val expectedRemaining = conn.contentLengthLong
            if (expectedRemaining >= 0L && expectedRemaining != update.size - have) {
                throw IOException("$host would send $expectedRemaining bytes, expected ${update.size - have}")
            }

            progress(have, host)
            FileOutputStream(part, append).use { out ->
                val buf = ByteArray(BUFFER_BYTES)
                var windowStart = SystemClock.elapsedRealtime()
                var windowBytes = 0L
                conn.inputStream.use { input ->
                    while (true) {
                        if (cancelled()) throw IOException("cancelled")
                        val n = input.read(buf)
                        if (n < 0) break
                        if (have + n > update.size) throw IOException("$host sent more than ${update.size} bytes")
                        out.write(buf, 0, n)
                        have += n
                        windowBytes += n
                        progress(have, host)
                        val elapsed = SystemClock.elapsedRealtime() - windowStart
                        if (elapsed >= SPEED_WINDOW_MS) {
                            if (giveUpIfSlow && windowBytes * 1_000L / elapsed < MIN_BYTES_PER_SECOND) {
                                out.fd.sync()
                                return Fetched.TOO_SLOW
                            }
                            windowStart += elapsed
                            windowBytes = 0L
                        }
                    }
                }
                out.fd.sync()
            }
            if (have != update.size) throw IOException("ended at $have of ${update.size} bytes")
            return Fetched.WHOLE
        } finally {
            conn.disconnect()
        }
    }

    private fun getText(url: String, cancelled: () -> Boolean): Pair<Int, String> {
        val conn = mirrors.open(
            url,
            acceptHeader = "application/json, text/plain, */*",
            connectTimeoutMs = 10_000,
            readTimeoutMs = 15_000,
            trackActive = true,
            cancelled = cancelled,
        )
        try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) return code to ""
            val contentType = conn.contentType.orEmpty()
            if (contentType.startsWith("text/html", ignoreCase = true)) {
                throw IOException("served HTML page")
            }
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            conn.inputStream.use { input ->
                while (true) {
                    if (cancelled()) throw IOException("cancelled")
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > UpdateManifest.MAX_BYTES) {
                        throw IOException("${UpdateManifest.FILE_NAME} is too large")
                    }
                    out.write(buf, 0, n)
                }
            }
            return code to out.toString(Charsets.UTF_8.name())
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val TAG = "UpdateClient"
        private const val MIN_BYTES_PER_SECOND = 48L * 1024
        private const val SPEED_WINDOW_MS = 20_000L
        private const val MAX_MANIFEST_ATTEMPTS = 8
        private const val MAX_DOWNLOAD_ATTEMPTS = 10
        private const val BUFFER_BYTES = 64 * 1024

        private fun parseRangeStart(header: String?): Long? =
            header?.trim()?.removePrefix("bytes")?.trim()?.substringBefore('-')?.toLongOrNull()

        fun sha256(file: File, cancelled: () -> Boolean = { false }): String {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(BUFFER_BYTES)
            FileInputStream(file).use { input ->
                while (true) {
                    if (cancelled()) throw IOException("cancelled")
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
