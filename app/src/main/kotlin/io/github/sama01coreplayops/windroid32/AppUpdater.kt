package io.github.sama01coreplayops.windroid32

import android.app.Activity
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.format.Formatter
import android.util.Log
import android.widget.Toast
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicInteger

/**
 * WinDroid's in-app self-updater, adapted from WindySha/Ditto (`AppUpdater` + `UpdatePrompt`).
 *
 * On each cold start, if [autoUpdateEnabled] is on and at least [CHECK_INTERVAL_MS] (12 hours) has
 * elapsed since the last check (or an unfinished download is pending), checks GitHub Releases
 * (`app-latest/update.json`) via [GitHubMirrors] (which finds the fastest mirror), downloads
 * and verifies the APK (SHA-256 + package name + version + signing certificate/lineage), and
 * prompts the user to install it with its release notes.
 *
 * Main thread, except background network/verification work which posts state transitions back to main.
 */
class AppUpdater private constructor(private val app: Context) {
    sealed interface State {
        data object Idle : State
        data object Checking : State
        data object UpToDate : State
        data class Downloading(val update: UpdateManifest, val bytes: Long, val host: String?) : State
        data class Ready(val update: UpdateManifest, val apk: File) : State
        data class Installing(val update: UpdateManifest) : State
        data class Failed(val reason: Reason, val detail: String) : State
    }

    enum class Reason { NETWORK, VERIFY, STORAGE }

    private class Failure(val reason: Reason, message: String) : Exception(message)

    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val dir = File(app.cacheDir, UPDATES_DIR)
    private val listeners = CopyOnWriteArraySet<(State) -> Unit>()
    private val mirrors = GitHubMirrors(app, BuildConfig.UPDATE_REPO)
    private val runId = AtomicInteger(0)

    @Volatile var state: State = State.Idle
        private set

    private var coldStarted = false
    private var asked = false
    private var awaitingInstallPermission = false
    private var updatedTo: String? = null
    private var foreground: Activity? = null
    private var dialog: Dialog? = null
    private var dialogOwner: Activity? = null

    /** True while SettingsActivity is in front (shows status & Install button directly). */
    var settingsInFront = false

    val installedVersionName: String get() = packageInfo(0).versionName.orEmpty()
    val installedVersionCode: Long get() = packageInfo(0).longVersionCode

    var autoUpdateEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_UPDATE, true)
        set(on) = prefs.edit().putBoolean(KEY_AUTO_UPDATE, on).apply()

    val lastCheckedAt: Long get() = prefs.getLong(KEY_CHECKED_AT, 0L)

    val pendingUpdate: UpdateManifest? get() = saved()?.takeIf { it.versionCode > installedVersionCode }

    fun addListener(listener: (State) -> Unit) {
        listeners += listener
        listener(state)
    }

    fun removeListener(listener: (State) -> Unit) {
        listeners -= listener
    }

    private fun setState(next: State) {
        state = next
        main.post {
            for (l in listeners) l(next)
        }
    }

    /** Called on Activity creation; runs cold-start restore and 12-hour interval check once per process. */
    fun onAppStart() {
        if (coldStarted) return
        coldStarted = true
        restore()
        checkIfDue()
    }

    /** Runs the automatic cold-start check when enabled and 12 hours have elapsed (or a download was unfinished). */
    fun checkIfDue() {
        if (!autoUpdateEnabled || state is State.Installing || state is State.Checking || state is State.Downloading) return
        val saved = saved()
        val unfinished = saved != null && saved.versionCode > installedVersionCode && state !is State.Ready
        if (unfinished || isDue(lastCheckedAt, System.currentTimeMillis())) {
            startCheck()
        }
    }

    /** User tapped "Check for updates" in Settings: checks immediately regardless of interval or snooze. */
    fun checkNow() {
        asked = true
        when (state) {
            is State.Checking, is State.Downloading -> toast(app.getString(R.string.update_toast_busy))
            is State.Installing -> Unit
            else -> startCheck()
        }
    }

    fun onActivityResumed(activity: Activity) {
        foreground = activity
        updatedTo?.let { ver ->
            updatedTo = null
            toast(app.getString(R.string.update_toast_updated, ver))
        }
        if (awaitingInstallPermission) {
            awaitingInstallPermission = false
            val ready = state as? State.Ready ?: return
            if (app.packageManager.canRequestPackageInstalls()) {
                openInstaller(activity, ready)
            } else {
                snooze(ready.update)
            }
            return
        }
        offer(activity)
    }

    fun onActivityPaused(activity: Activity) {
        if (foreground === activity) foreground = null
    }

    fun onActivityDestroyed(activity: Activity) {
        if (foreground === activity) foreground = null
        if (dialogOwner === activity) dismissDialog()
    }

    /** "Later": suppresses automatic pop-up for this version for 12 hours. */
    fun snooze(update: UpdateManifest) {
        prefs.edit().putString(KEY_SNOOZED, "${update.versionCode}@${System.currentTimeMillis()}").apply()
    }

    /** Verifies the downloaded APK once more and launches Android's package installer. */
    fun install(activity: Activity) {
        val ready = state as? State.Ready ?: return
        setState(State.Installing(ready.update))
        Thread({
            val problem = verify(ready)
            main.post {
                if (problem != null) {
                    Log.w(TAG, "Downloaded ${ready.apk.name} failed verification: $problem")
                    discard()
                    fail(Reason.VERIFY, problem, tell = true)
                    return@post
                }
                setState(ready)
                val host = foreground?.takeUnless { it.isFinishing || it.isDestroyed } ?: activity
                if (!host.isFinishing && !host.isDestroyed) {
                    openInstaller(host, ready)
                }
            }
        }, "update-verify").start()
    }

    private fun openInstaller(activity: Activity, ready: State.Ready) {
        try {
            if (!app.packageManager.canRequestPackageInstalls()) {
                if (activity.settingsBarred()) return
                awaitingInstallPermission = true
                toast(app.getString(R.string.update_toast_allow_installs))
                activity.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}")),
                )
                return
            }
            prefs.edit().putString(KEY_INSTALLING, ready.update.versionName).apply()
            activity.startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(UpdateFileProvider.uriFor(app, ready.apk), UpdateFileProvider.APK_MIME)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
            )
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "No package installer found", e)
            prefs.edit().remove(KEY_INSTALLING).apply()
            toast(app.getString(R.string.update_toast_no_installer))
        }
    }

    private fun startCheck() {
        val mine = runId.incrementAndGet()
        val before = state
        dismissDialog()
        setState(State.Checking)
        Thread({
            val cancelled = { runId.get() != mine }
            try {
                val client = UpdateClient(mirrors)
                val latest = client.latest(cancelled)
                if (cancelled()) return@Thread
                prefs.edit().putLong(KEY_CHECKED_AT, System.currentTimeMillis()).apply()

                // A proxy might serve an older manifest briefly: keep an already-downloaded newer APK.
                if (before is State.Ready && latest != null && latest.versionCode < before.update.versionCode && before.apk.isFile) {
                    setState(before)
                    main.post { offer() }
                    return@Thread
                }

                if (latest == null || latest.versionCode <= installedVersionCode) {
                    Log.i(TAG, "Up to date (installed $installedVersionName/$installedVersionCode, latest=${latest?.versionName})")
                    discard()
                    setState(State.UpToDate)
                    main.post {
                        if (asked) {
                            asked = false
                            if (!settingsInFront) {
                                toast(app.getString(R.string.update_toast_up_to_date, installedVersionName))
                            }
                        }
                    }
                    return@Thread
                }

                Log.i(TAG, "Update found: v${latest.versionName} (${latest.versionCode}), imageTag=${latest.imageTag}")
                val ready = downloadAndVerify(client, latest, cancelled)
                if (cancelled()) return@Thread
                setState(ready)
                main.post { offer() }
            } catch (e: Exception) {
                if (cancelled()) return@Thread
                val reason = (e as? Failure)?.reason ?: Reason.NETWORK
                Log.w(TAG, "Update check/download failed ($reason): ${e.message}")
                if (reason == Reason.VERIFY) discard()
                main.post {
                    val tell = asked && !settingsInFront
                    asked = false
                    if (before is State.Ready && reason == Reason.NETWORK && before.apk.isFile) {
                        setState(before)
                        if (tell) toast(app.getString(R.string.update_toast_failed, describe(app, reason)))
                    } else {
                        fail(reason, e.message.orEmpty(), tell = tell)
                    }
                }
            }
        }, "app-update").start()
    }

    private fun downloadAndVerify(
        client: UpdateClient,
        update: UpdateManifest,
        cancelled: () -> Boolean,
    ): State.Ready {
        if (saved() != update) {
            discard()
            prefs.edit().putString(KEY_MANIFEST, update.toJson()).apply()
        }
        val apk = apkFile(update)
        if (apk.length() != update.size) {
            val part = File(dir, apk.name + PART_SUFFIX)
            dir.mkdirs()
            val need = (update.size - (if (part.isFile) part.length() else 0L)).coerceAtLeast(0L) + SPARE_BYTES
            if (dir.usableSpace < need) {
                throw Failure(Reason.STORAGE, "${dir.usableSpace} bytes free")
            }
            var shownAt = 0L
            setState(State.Downloading(update, if (part.isFile) part.length() else 0L, null))
            client.download(update, part, cancelled) { bytes, host ->
                val now = SystemClock.elapsedRealtime()
                if (now - shownAt >= PROGRESS_INTERVAL_MS || bytes >= update.size) {
                    shownAt = now
                    setState(State.Downloading(update, bytes, host))
                }
            }
            verifyArchive(part, update)?.let { problem ->
                part.delete()
                throw Failure(Reason.VERIFY, problem)
            }
            apk.delete()
            if (!part.renameTo(apk)) throw Failure(Reason.STORAGE, "couldn't rename ${part.name}")
            Log.i(TAG, "Downloaded and verified ${apk.name}")
        } else {
            verifyArchive(apk, update)?.let { problem ->
                discard()
                throw Failure(Reason.VERIFY, problem)
            }
        }
        return State.Ready(update, apk)
    }

    private fun offer(activity: Activity? = foreground) {
        val ready = state as? State.Ready ?: return
        if (settingsInFront) {
            asked = false
            return
        }
        val host = activity ?: return
        if (host.isFinishing || host.isDestroyed || dialog?.isShowing == true) return
        if (!asked) {
            if (!autoUpdateEnabled || isSnoozed(ready.update)) return
        }
        asked = false
        showPrompt(host, ready.update)
    }

    private fun showPrompt(activity: Activity, update: UpdateManifest) {
        dismissDialog()
        val message = buildString {
            val notes = update.brief
            if (notes.isNotEmpty()) {
                append(notes)
                append("\n\n")
            }
            val windows = Session.get(app).windows
            val installedImg = windows.installedImageTag()?.removePrefix("local:")
            if (!windows.packed && update.imageTag.isNotEmpty() && installedImg != null && installedImg != update.imageTag) {
                append(activity.getString(R.string.update_prompt_image_note, update.imageTag))
                append("\n\n")
            }
            append(
                activity.getString(
                    R.string.update_prompt_size,
                    Formatter.formatShortFileSize(activity, update.size),
                ),
            )
        }
        dialogOwner = activity
        val shown = Ask(
            activity, activity.getString(R.string.update_prompt_title, update.versionName), message,
            R.string.update_action_install, R.string.update_action_later, refused = { snooze(update) },
        ) { install(activity) }
        shown.setOnDismissListener { closed: DialogInterface ->
            if (dialog === closed) {
                dialog = null
                dialogOwner = null
            }
        }
        dialog = shown
        shown.show()
    }

    private fun dismissDialog() {
        val open = dialog
        dialog = null
        dialogOwner = null
        open?.dismiss()
    }

    private fun isSnoozed(update: UpdateManifest): Boolean {
        val raw = prefs.getString(KEY_SNOOZED, null) ?: return false
        val parts = raw.split('@', limit = 2)
        if (parts.size != 2) return false
        val code = parts[0].toLongOrNull() ?: return false
        val at = parts[1].toLongOrNull() ?: return false
        if (code != update.versionCode) return false
        val now = System.currentTimeMillis()
        return now >= at && now - at < CHECK_INTERVAL_MS
    }

    private fun restore() {
        val installing = prefs.getString(KEY_INSTALLING, null)
        prefs.edit().remove(KEY_INSTALLING).apply()
        if (installing != null && installing == installedVersionName) {
            updatedTo = installing
        }
        val update = saved()
        if (update == null || update.versionCode <= installedVersionCode) {
            discard()
            return
        }
        val apk = apkFile(update)
        if (apk.isFile && apk.length() == update.size) {
            setState(State.Ready(update, apk))
        }
    }

    private fun verify(ready: State.Ready): String? = when {
        !ready.apk.isFile || ready.apk.length() != ready.update.size -> "${ready.apk.name} is missing or changed"
        UpdateClient.sha256(ready.apk) != ready.update.sha256 -> "${ready.apk.name} checksum mismatch"
        else -> verifyArchive(ready.apk, ready.update)
    }

    /** Verifies package name, version, and APK v3 signing certificate / rotation lineage. */
    @Suppress("DEPRECATION")
    private fun verifyArchive(file: File, update: UpdateManifest): String? {
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val archive = app.packageManager.getPackageArchiveInfo(file.path, flags)
            ?: return "not a readable APK"
        if (archive.packageName != app.packageName) return "APK package is ${archive.packageName}"
        if (archive.longVersionCode != update.versionCode || archive.versionName != update.versionName) {
            return "APK version ${archive.versionName} (${archive.longVersionCode}) != ${update.versionName} (${update.versionCode})"
        }
        val ourSigners = packageInfo(flags).signingInfo?.apkContentsSigners?.toSet().orEmpty()
        val itsInfo = archive.signingInfo
        val itsSigners = itsInfo?.apkContentsSigners?.toSet().orEmpty()
        val itsHistory = itsInfo?.signingCertificateHistory?.toSet().orEmpty()
        val trusted = ourSigners.isNotEmpty() && (ourSigners == itsSigners || ourSigners.any { it in itsHistory })
        return if (trusted) null else "signed with another key"
    }

    private fun fail(reason: Reason, detail: String, tell: Boolean) {
        setState(State.Failed(reason, detail))
        if (tell) toast(app.getString(R.string.update_toast_failed, describe(app, reason)))
    }

    private fun saved(): UpdateManifest? = prefs.getString(KEY_MANIFEST, null)?.let(UpdateManifest::parseOrNull)

    private fun discard() {
        prefs.edit().remove(KEY_MANIFEST).apply()
        dir.deleteRecursively()
    }

    private fun apkFile(update: UpdateManifest) = File(dir, update.apkName)

    @Suppress("DEPRECATION")
    private fun packageInfo(flags: Int): PackageInfo =
        app.packageManager.getPackageInfo(app.packageName, flags)

    private fun toast(text: String) = main.post {
        Toast.makeText(app, text, Toast.LENGTH_LONG).show()
    }

    companion object {
        private const val TAG = "AppUpdater"
        private const val PREFS = "app_update"
        private const val KEY_MANIFEST = "manifest"
        private const val KEY_CHECKED_AT = "checked_at"
        private const val KEY_SNOOZED = "snoozed"
        private const val KEY_INSTALLING = "installing"
        private const val KEY_AUTO_UPDATE = "auto_update"
        const val UPDATES_DIR = "updates"
        private const val PART_SUFFIX = ".part"

        /** Cold-start check interval: 12 hours. */
        const val CHECK_INTERVAL_MS = 12 * 60 * 60 * 1000L

        private const val SPARE_BYTES = 64L shl 20
        private const val PROGRESS_INTERVAL_MS = 250L

        @Volatile private var instance: AppUpdater? = null

        fun get(context: Context): AppUpdater =
            instance ?: synchronized(this) {
                instance ?: AppUpdater(context.applicationContext).also { instance = it }
            }

        /** Due when never checked, clock moved backwards, or at least 12 hours have elapsed. */
        fun isDue(lastCheckAt: Long, now: Long): Boolean =
            lastCheckAt <= 0L || now < lastCheckAt || now - lastCheckAt >= CHECK_INTERVAL_MS

        fun describe(context: Context, reason: Reason): String = context.getString(
            when (reason) {
                Reason.NETWORK -> R.string.update_reason_network
                Reason.VERIFY -> R.string.update_reason_verify
                Reason.STORAGE -> R.string.update_reason_storage
            },
        )
    }
}
