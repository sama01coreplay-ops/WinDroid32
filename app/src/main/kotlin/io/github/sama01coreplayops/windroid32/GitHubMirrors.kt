package io.github.sama01coreplayops.windroid32

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Selects the source for GitHub Release downloads (both Windows images and in-app APK updates) by itself: direct
 * `github.com`, or the fastest reachable public GitHub proxy. The user is not asked: which one is fast changes by the hour.
 *
 * Adapted from the mirror-probing and failover design of WindySha/Ditto (`PackageMirrors` / `UpdateClient`).
 */
class GitHubMirrors(context: Context, val repo: String) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    val official: String = "https://github.com/$repo"
    val proxies: List<String> = GITHUB_PROXIES.map { it + official }

    @Volatile private var activeConnection: HttpURLConnection? = null

    /** Abort any active HTTP connection opened through [open]. */
    fun cancel() {
        activeConnection?.disconnect()
    }

    private fun isKnown(url: String): Boolean = url == official || url in proxies

    /** Returns the first base to try: the one that was the fastest within the last hour, or else the fastest now. */
    fun first(
        probePath: String,
        maxAgeMs: Long = STALE_MS,
        expectBinary: Boolean = true,
        cancelled: () -> Boolean = { false },
    ): String {
        val cachedUrl = prefs.getString(KEY_URL, null)
        val checkedAt = prefs.getLong(KEY_CHECKED_AT, 0L)
        val valid = cachedUrl != null && isKnown(cachedUrl)
        val fresh = valid && (System.currentTimeMillis() - checkedAt) in 0 until maxAgeMs
        if (fresh) return cachedUrl!!
        val chosen = choose(probePath, avoid = emptySet(), expectBinary = expectBinary, cancelled = cancelled)
        if (chosen != null) save(chosen)
        return chosen ?: cachedUrl?.takeIf { valid } ?: official
    }

    /** Probes remaining bases excluding [tried] and returns the fastest working fallback, or null if none works. */
    fun next(
        probePath: String,
        tried: Set<String>,
        expectBinary: Boolean = true,
        cancelled: () -> Boolean = { false },
    ): String? {
        val chosen = choose(probePath, avoid = tried, expectBinary = expectBinary, cancelled = cancelled) ?: return null
        save(chosen)
        return chosen
    }

    private fun save(base: String) {
        prefs.edit().putString(KEY_URL, base).putLong(KEY_CHECKED_AT, System.currentTimeMillis()).apply()
    }

    private sealed interface ProbeResult {
        data class Ok(val ms: Long) : ProbeResult
        data object NotFound : ProbeResult
        data object Failed : ProbeResult
    }

    private fun choose(
        probePath: String,
        avoid: Set<String>,
        expectBinary: Boolean,
        cancelled: () -> Boolean,
    ): String? {
        val pool = Executors.newCachedThreadPool()
        try {
            val officialFuture = if (official !in avoid) {
                pool.submit(Callable { probe(official, probePath, expectBinary, cancelled) })
            } else {
                null
            }

            // Fast path: if official GitHub answers within GOOD_ENOUGH_MS, use it directly without probing proxies.
            if (officialFuture != null) {
                val quick = runCatching { officialFuture.get(GOOD_ENOUGH_MS, TimeUnit.MILLISECONDS) }.getOrNull()
                when (quick) {
                    is ProbeResult.Ok -> {
                        Log.i(TAG, "mirror choice: ${hostOf(official)} ${quick.ms}ms (direct)")
                        return official
                    }
                    ProbeResult.NotFound -> {
                        // Official GitHub itself answered 404 fast: the asset is missing, no need to probe proxies.
                        Log.i(TAG, "mirror choice: ${hostOf(official)} returned 404")
                        return official
                    }
                    else -> Unit
                }
            }

            if (cancelled()) return null

            val candidates = proxies.filter { it !in avoid }
            val proxyFutures = candidates.map { base ->
                base to pool.submit(Callable { probe(base, probePath, expectBinary, cancelled) })
            }

            val deadline = SystemClock.elapsedRealtime() + CHECK_TIMEOUT_MS
            val results = mutableListOf<Pair<String, Long?>>()

            for ((base, future) in proxyFutures) {
                val left = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1L)
                val res = runCatching { future.get(left, TimeUnit.MILLISECONDS) }.getOrNull()
                results += base to (res as? ProbeResult.Ok)?.ms
            }
            if (officialFuture != null) {
                val left = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1L)
                val res = runCatching { officialFuture.get(left, TimeUnit.MILLISECONDS) }.getOrNull()
                if (res is ProbeResult.NotFound && results.none { it.second != null }) return official
                results += official to (res as? ProbeResult.Ok)?.ms
            }

            Log.i(
                TAG,
                "mirror probe: " + results.joinToString { (u, ms) -> "${hostOf(u)} ${ms?.let { "${it}ms" } ?: "failed"}" },
            )
            return results.mapNotNull { (u, ms) -> ms?.let { u to it } }.minByOrNull { it.second }?.first
        } finally {
            pool.shutdownNow()
        }
    }

    private fun probe(
        base: String,
        probePath: String,
        expectBinary: Boolean,
        cancelled: () -> Boolean,
    ): ProbeResult {
        if (cancelled()) return ProbeResult.Failed
        val start = SystemClock.elapsedRealtime()
        var conn: HttpURLConnection? = null
        return try {
            conn = open(
                urlOf(base, probePath),
                rangeHeader = if (expectBinary) "bytes=0-63" else null,
                acceptHeader = if (expectBinary) "application/octet-stream" else "application/json, text/plain, */*",
                connectTimeoutMs = 5_000,
                readTimeoutMs = 5_000,
                trackActive = false,
                cancelled = cancelled,
            )
            val code = conn.responseCode
            val contentType = conn.contentType.orEmpty()
            when {
                code == HttpURLConnection.HTTP_NOT_FOUND && base == official -> ProbeResult.NotFound
                expectBinary && (code == HttpURLConnection.HTTP_PARTIAL || code == HttpURLConnection.HTTP_OK) &&
                    !contentType.startsWith("text/", ignoreCase = true) -> {
                    conn.inputStream.use { it.read(ByteArray(64)) }
                    ProbeResult.Ok(SystemClock.elapsedRealtime() - start)
                }
                !expectBinary && code == HttpURLConnection.HTTP_OK &&
                    !contentType.startsWith("text/html", ignoreCase = true) -> {
                    val sample = conn.inputStream.use { input ->
                        val buf = ByteArray(256)
                        val n = input.read(buf)
                        if (n > 0) String(buf, 0, n, Charsets.UTF_8).trimStart() else ""
                    }
                    if (sample.startsWith("{")) ProbeResult.Ok(SystemClock.elapsedRealtime() - start)
                    else ProbeResult.Failed
                }
                else -> ProbeResult.Failed
            }
        } catch (_: Exception) {
            ProbeResult.Failed
        } finally {
            conn?.disconnect()
        }
    }

    /** Opens an HTTPS connection, manually following up to 8 HTTPS redirects while preserving [rangeHeader]. */
    fun open(
        startUrl: String,
        rangeHeader: String? = null,
        acceptHeader: String = "application/octet-stream",
        connectTimeoutMs: Int = 15_000,
        readTimeoutMs: Int = 30_000,
        trackActive: Boolean = true,
        cancelled: () -> Boolean = { false },
    ): HttpURLConnection {
        var current = startUrl
        for (hop in 0 until MAX_REDIRECTS) {
            if (cancelled()) throw IOException("cancelled")
            val url = URL(current)
            if (!url.protocol.equals("https", ignoreCase = true)) {
                throw IOException("Refusing non-HTTPS URL: $current")
            }
            val conn = (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                setRequestProperty("User-Agent", "WinDroid/${BuildConfig.VERSION_NAME}")
                setRequestProperty("Accept", acceptHeader)
                setRequestProperty("Cache-Control", "no-cache")
                if (rangeHeader != null) setRequestProperty("Range", rangeHeader)
            }
            if (trackActive) activeConnection = conn
            val code = try {
                conn.responseCode
            } catch (e: IOException) {
                if (trackActive && activeConnection === conn) activeConnection = null
                conn.disconnect()
                throw e
            }
            if (code in REDIRECT_CODES) {
                val loc = conn.getHeaderField("Location")
                if (trackActive && activeConnection === conn) activeConnection = null
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IOException("HTTP $code without Location")
                current = URL(url, loc).toString()
                continue
            }
            return conn
        }
        throw IOException("Too many redirects")
    }

    companion object {
        private const val TAG = "GitHubMirrors"
        private const val PREFS = "github_mirrors"
        private const val KEY_URL = "url"
        private const val KEY_CHECKED_AT = "checked_at"

        const val GOOD_ENOUGH_MS = 4_000L
        const val CHECK_TIMEOUT_MS = 10_000L
        const val STALE_MS = 60 * 60_000L

        private const val MAX_REDIRECTS = 8
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

        /**
         * Public GitHub release proxies (from WindySha/Ditto `PackageMirrors`), verified before use.
         * Each accepts the full `https://github.com/...` URL appended directly after its prefix.
         */
        val GITHUB_PROXIES = listOf(
            "https://gh-proxy.com/",
            "https://ghproxy.net/",
            "https://ghfast.top/",
            "https://cdn.gh-proxy.com/",
            "https://hk.gh-proxy.com/",
            "https://cors.isteed.cc/",
            "https://gh.monlor.com/",
            "https://fastgit.cc/",
            "https://github.ednovas.xyz/",
            "https://gh.llkk.cc/",
        )

        fun urlOf(base: String, path: String): String = "${base.trimEnd('/')}/${path.trimStart('/')}"

        fun hostOf(url: String): String = url.substringAfter("://").substringBefore('/')
    }
}
