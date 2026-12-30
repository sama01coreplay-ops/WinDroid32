package io.github.sama01coreplayops.windroid32

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.system.OsConstants
import android.text.format.Formatter
import android.util.Log
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Toast
import kotlin.math.ceil

/** The one Windows of this app: unpacks it, runs it, and tells the activity how it is. For the main thread. */
class Session private constructor(private val context: Context) : Link.Listener {
    sealed interface State {
        data object Off : State
        /** Android would end Windows once it has many processes; the user is asked to change that first. */
        data object Limited : State
        /** The app has no files of Windows in it, or a newer image is available. [wrong]: what became of the last try. */
        data class Choose(val ask: Windows.Ask, val wrong: String?) : State
        /** [amount] and [pace], of a download; [counter] and [amount] (filename) for AOT compilation. */
        data class Unpacking(
            val work: Windows.Work,
            val done: Float?,
            val amount: String? = null,
            val pace: String? = null,
            val counter: String? = null,
        ) : State
        data object Starting : State
        data object Running : State
        /** Windows ends its programs and services and saves; it has been asked to. */
        data object Closing : State
        data class Failed(val why: String) : State
    }

    val windows = Windows(context)
    /** Highest refresh rate reported by the active Android display, updated by MainActivity. */
    @Volatile var displayMaxRefreshRate: Int = 60
    /** Resolution locked in for the current (or last started) Windows session. */
    @Volatile var sessionWidth: Int = WIDTH
        private set
    @Volatile var sessionHeight: Int = HEIGHT
        private set
    /** Whether that session's Windows is as high as what is below Android's bar and the camera, and is shown there. */
    var belowBars = false
        private set
    fun targetRefreshRate(): Int = windows.effectiveRefreshRate(displayMaxRefreshRate)

    /** The size of Windows' screen from the next start on. The display is asked each time: one that folds has two sizes. */
    fun targetResolution(): Pair<Int, Int> {
        if (!windows.nativeResolution) return WIDTH to HEIGHT
        val display = context.getSystemService(WindowManager::class.java).maximumWindowMetrics
        return resolveResolution(
            extendCutout = windows.extendIntoCutout,
            physW = display.bounds.width(),
            physH = display.bounds.height(),
            topInset = display.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()).top,
        )
    }
    var state: State = State.Off
        private set
    /** The page that has set what is called here. */
    var page: Any? = null
    var onState: (State) -> Unit = {}
    /** The user has chosen others in Windows. */
    var onNewColors: () -> Unit = {}
    /** Others who want to know of it: the settings, while they are to be seen. */
    private val watchers = LinkedHashSet<(State) -> Unit>()
    /** On a thread of the link. */
    @Volatile var onNewFrame: (Frame, Rect?) -> Unit = { _, _ -> }
    @Volatile var frame: Frame? = null
        private set
    var link: Link? = null
        private set

    private val main = Handler(Looper.getMainLooper())
    private var device: Device? = null
    private var sound: Sound? = null
    /** On Sound's thread. */
    @Volatile var onSoundHint: (Sound.Hint) -> Unit = {}
    @Volatile private var visible = false
    val camera = Camera(context)
    val microphone = Microphone(context)
    private val films = Films()
    val wifi = Wifi(context)
    private val motor = Motor(context)
    internal val sensors = PhoneSensors(context, main) { link?.sample(it) }
    private var process: Process? = null
    @Volatile private var bgAotProcess: Process? = null
    private var lastAppInstallStamp: String? = null
    private var appInstallPendingSince: Long = 0L
    @Volatile private var forceAotRebuild = false
    /** Ends the processes of the last Windows. The next one waits for it, or its own would be ended as well. */
    private var ending: Thread? = null
    /** When Windows restarted by itself. */
    private val restarts = ArrayDeque<Long>()
    /** While the drive is unpacked, and while Windows does what it does only once. */
    private val awake = context.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "w10m:setup").apply { setReferenceCounted(false) }
    /** Whether Windows is still setting itself up, as far as is known. */
    var settingUp = false
        private set
    /** Counts starts and stops: what an earlier one still has to say is not heard. */
    private var round = 0

    private fun become(s: State) {
        val other = s::class != state::class
        if (other) Log.i(TAG, "$s")
        state = s
        // In the other states the service is there.
        if (s != State.Off && s != State.Limited && s !is State.Choose && s !is State.Failed) {
            if (other) SessionService.update(context) else if (s is State.Unpacking) SessionService.updateThrottled(context)
        }
        onState(s)
        watchers.toList().forEach { it(s) }
    }

    fun watch(watcher: (State) -> Unit) {
        watchers += watcher
        watcher(state)
    }

    fun unwatch(watcher: (State) -> Unit) {
        watchers -= watcher
    }

    /** The user was in the settings and Windows is off: coming back from there is not a wish to start it. */
    var stayOff = false

    /** Whether there is a view that shows the screen. Windows starts with the first one. */
    fun seen(yes: Boolean) {
        if (yes) link?.size(sessionWidth, sessionHeight) else link?.size(0, 0)
        camera.seen(yes)
        microphone.seen(yes)
        wifi.seen(yes)
        visible = yes
        device?.seen(yes)
        if (!yes) return
        val stay = stayOff
        stayOff = false
        when (state) {
            State.Off -> if (!stay) start()
            State.Limited, is State.Choose, is State.Failed -> {}
            // If the user had left while it was started, Android refused it. Without it Android ends all of Windows in the
            // background, for the processor time that its processes take (02-kernel.md, section 5).
            else -> SessionService.start(context)
        }
    }

    /** Until the app ends, or Android has ended Windows: the user wants it with few processes rather than change Android. */
    private var despite = false

    /** Only trigger automatic first-boot GitHub Release download once per app process so failures do not loop. */
    private var autoDownloadAttempted = false

    fun startDespite() {
        despite = true
        start()
    }

    /** What is done once Windows has shut down, if it is not just to be off. */
    private var next: (() -> Unit)? = null
    val goesOn get() = next != null

    /** Whether a new image can be put in place now: not while the drive is worked on or Windows shuts down. */
    val canChangeImage get() = when (val s = state) {
        is State.Unpacking -> s.work == Windows.Work.DOWNLOAD
        else -> s != State.Closing
    }

    /** Whether Windows has to shut down for that first. */
    val on get() = state == State.Running || state == State.Starting

    /** Until its processes are waited for, the next Windows would cut this one off while it saves, or run beside it. */
    private val stillCloses get() = state == State.Closing && process != null

    private fun whenOff(what: () -> Unit) {
        if (stillCloses) {
            next = what
            return
        }
        if (!on) return what()
        next = what
        turnOff()
    }

    private fun choose(wrong: String?) {
        end()
        SessionService.stop(context)
        become(State.Choose(windows.ask(), wrong))
    }

    /** Skip the pending GitHub Release image update for this APK's [Windows.imageTag] and boot immediately. */
    fun skipImageUpdate() {
        windows.skipImageUpdate()
        start()
    }

    /** Works on the file of the download. The next one waits for it, or both would write to it. */
    private var fetching: Thread? = null

    /**
     * Download [Windows.imageAsset] from GitHub Release [Windows.imageTag], then unpack and start Windows. One that runs is
     * shut down first.
     */
    fun download() {
        if (canChangeImage) whenOff(::fetch)
    }

    private fun fetch() {
        val mine = ++round
        autoDownloadAttempted = true
        windows.cancelDownload()
        SessionService.start(context)
        val looking = State.Unpacking(Windows.Work.DOWNLOAD, null, context.getString(R.string.downloading_probing))
        become(looking)
        awake.acquire(60 * 60 * 1000L)
        fun later(what: () -> Unit) = main.post { if (round == mine) what() }
        val last = fetching
        fetching = Thread({
            try {
                last?.join()
                var pace = 0.0
                windows.download({ round != mine }) { p ->
                    if (p.bytesPerSec != null) pace = if (pace == 0.0) p.bytesPerSec.toDouble() else pace * 0.9 + p.bytesPerSec * 0.1
                    val now = when {
                        p.host == null -> looking
                        // What follows takes some seconds and says nothing of itself.
                        p.totalBytes != null && p.doneBytes >= p.totalBytes -> State.Unpacking(Windows.Work.DOWNLOAD, 1f, context.getString(R.string.downloading_checking))
                        else -> State.Unpacking(Windows.Work.DOWNLOAD, p.fraction, amount(p), pace(p, pace))
                    }
                    later { become(now) }
                }
                later {
                    awake.release()
                    start()
                }
            } catch (e: Exception) {
                if (round != mine) return@Thread
                Log.i(TAG, "download", e)
                later {
                    awake.release()
                    choose(e.message ?: "$e")
                }
            }
        }, "download").apply { start() }
    }

    private fun amount(p: Windows.DownloadProgress): String {
        val done = Formatter.formatFileSize(context, p.doneBytes)
        return if (p.totalBytes == null) done else "$done / ${Formatter.formatFileSize(context, p.totalBytes)}"
    }

    /** [speed]: bytes a second, evened out, or the time that is left would jump about. */
    private fun pace(p: Windows.DownloadProgress, speed: Double): String? {
        if (speed < 1) return null
        val fast = "${Formatter.formatFileSize(context, speed.toLong())}/s"
        val left = ((p.totalBytes ?: return fast) - p.doneBytes) / speed
        val time = if (left < 60) context.getString(R.string.left_seconds) else context.getString(R.string.left_minutes, ceil(left / 60).toInt())
        return "$fast · $time"
    }

    /**
     * The user stops the download. What is there of it stays, and the next one goes on from it. Windows, if there is one, can
     * be started as it is, and does not ask for the same image again; the settings have it.
     */
    fun cancelDownload() {
        if ((state as? State.Unpacking)?.work != Windows.Work.DOWNLOAD) return
        if (windows.lacksPack()) return choose(null)
        windows.skipImageUpdate()
        stop()
    }

    /** Looks at a file that the user has chosen, before a download or a running Windows is given up for it. */
    fun check(pack: Uri, wrong: (why: String) -> Unit, good: (name: String) -> Unit) {
        Thread({
            val name = runCatching { windows.check(pack) }.onFailure { Log.i(TAG, "check", it) }
            main.post { name.fold(good) { wrong(it.message ?: "$it") } }
        }, "check").start()
    }

    /**
     * The user has chosen a local pack file. Cancels any in-flight download, copies it, and starts Windows. One that runs is
     * shut down first.
     */
    fun take(pack: Uri) {
        if (!canChangeImage) return
        // The page that has asked for the file may be gone before Windows has shut down, and the right to read it with it.
        runCatching { context.contentResolver.takePersistableUriPermission(pack, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        whenOff { copy(pack) }
    }

    private fun copy(pack: Uri) {
        val mine = ++round
        windows.cancelDownload()
        SessionService.start(context)
        become(State.Unpacking(Windows.Work.COPY, null))
        awake.acquire(60 * 60 * 1000L)
        fun later(what: () -> Unit) = main.post { if (round == mine) what() }
        Thread({
            try {
                windows.take(pack) { done -> later { become(State.Unpacking(Windows.Work.COPY, done)) } }
                later {
                    awake.release()
                    start()
                }
            } catch (e: Exception) { // that of another app, too, which has the file
                Log.i(TAG, "copy", e)
                later {
                    awake.release()
                    choose(e.message ?: "$e")
                }
            } finally {
                runCatching { context.contentResolver.releasePersistableUriPermission(pack, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            }
        }, "copy").start()
    }

    fun start() {
        if (stillCloses) {
            // Whatever waits already starts Windows as well.
            if (next == null) next = ::start
            return
        }
        val mine = ++round
        windows.unfit()?.let { return become(State.Failed(it)) }
        if (!windows.packed) {
            val cutOff = windows.copyCutOff()
            if (cutOff) return choose(context.getString(R.string.pack_cut_off))
            if (windows.lacksPack()) {
                if (!autoDownloadAttempted) return fetch()
                return choose(null)
            }
            if (windows.hasImageUpdate()) return choose(null)
        }
        if (!despite && !windows.limit.lifted()) {
            SessionService.stop(context)
            return become(State.Limited)
        }
        settingUp = windows.settingUp()
        SessionService.start(context)
        become(State.Starting)
        awake.acquire(60 * 60 * 1000L)
        val began = SystemClock.elapsedRealtime()
        fun later(what: () -> Unit) = main.post { if (round == mine) what() }
        val last = ending
        Thread({
            try {
                last?.join()
                windows.endStrays()
                windows.unpack({ p -> main.post { if (round == mine) process = p else p.destroy() } }) { work, done ->
                    later { become(State.Unpacking(work, done)) }
                }
                if (round != mine) return@Thread
                val forceFullAot = forceAotRebuild
                forceAotRebuild = false
                windows.precompileAot(
                    force = forceFullAot,
                    started = { p -> main.post { if (round == mine) process = p else p.destroy() } },
                ) { done, detail, counter ->
                    later { become(State.Unpacking(Windows.Work.COMPILE, done, amount = detail, counter = counter)) }
                }
                if (round != mine) return@Thread
                windows.enableWp7FastAppSwitching()
                later {
                    // The time this took does not count between restarts, or a Windows that never comes up would be
                    // started for ever when the drive is put back each time.
                    val took = SystemClock.elapsedRealtime() - began
                    restarts.indices.forEach { restarts[it] += took }
                    startKernel()
                }
            } catch (e: Exception) {
                Log.i(TAG, "unpack", e)
                // The pack was damaged, and nothing but another one helps.
                later { if (windows.lacksPack()) choose(e.message) else fail(e.message ?: "$e") }
            }
        }, "unpack").start()
    }

    private fun startKernel() {
        val mine = round
        val (w, h) = targetResolution()
        sessionWidth = w
        sessionHeight = h
        belowBars = windows.nativeResolution && !windows.extendIntoCutout
        become(State.Starting)
        val socket = "windroid32.${android.os.Process.myPid()}.${System.nanoTime()}"
        val p = try {
            windows.startKernel(socket, w, h, targetRefreshRate())
        } catch (e: java.io.IOException) {
            return fail("$e")
        }
        process = p
        val sound = Sound(context) { h -> visible.also { if (it) onSoundHint(h) } }.also { this.sound = it }
        link = Link(socket, w, h, this, sound).also { l ->
            device = Device(context, main, l::tell).apply { seen(visible); start() }
            camera.begin(l::tell)
            wifi.begin(l::tell, l::sendLine)
            if (windows.shareSensors && !settingUp) sensors.begin(l::tell)
        }
        windows.checkRemoteImageUpdateInBackground()
        watchSetup(mine)
        Thread({
            val code = p.waitFor()
            // Later, so that a last word of the kernel on the link, that it ends or restarts, comes first.
            main.postDelayed({
                if (round != mine) return@postDelayed
                if (state == State.Closing) return@postDelayed stop()
                if (code == 128 + OsConstants.SIGKILL) {
                    // Most likely the limit: "Try again" leads to what can be done about it.
                    despite = false
                    windows.limit.told = false
                }
                fail(windows.why(code))
            }, 500)
        }, "kernel").start()
    }

    /** Android must not end Windows, nor put it to sleep, while it sets itself up. Looked at again and again. */
    private fun watchSetup(mine: Int) {
        if (round != mine || state == State.Closing) return
        val busy = windows.settingUp()
        if (busy != settingUp) {
            Log.i(TAG, if (busy) "Windows sets itself up" else "Windows has set itself up")
            settingUp = busy
            onState(state)
            watchers.toList().forEach { it(state) }
            SessionService.update(context)
            if (!busy && visible && windows.soundComesLater()) Toast.makeText(context, R.string.sound_later, Toast.LENGTH_LONG).show()
        }
        windows.tidy()
        if (state == State.Running && !busy) checkBackgroundAppCompile(mine)
        if (busy) awake.acquire(60 * 60 * 1000L) else awake.release()
        main.postDelayed({ watchSetup(mine) }, 5000)
    }

    private fun checkBackgroundAppCompile(mine: Int) {
        if (!windows.autoCompileAot) return
        val current = windows.appInstallStamp()
        val prev = lastAppInstallStamp
        if (prev == null) {
            lastAppInstallStamp = current
            return
        }
        val now = SystemClock.uptimeMillis()
        if (current != prev) {
            lastAppInstallStamp = current
            appInstallPendingSince = now
            return
        }
        if (appInstallPendingSince == 0L || now - appInstallPendingSince < 12_000L) return
        if (bgAotProcess?.isAlive == true) return
        appInstallPendingSince = 0L
        Thread({
            if (round != mine) return@Thread
            val p = windows.startBackgroundAot() ?: return@Thread
            bgAotProcess = p
            val code = runCatching { p.waitFor() }.getOrDefault(-1)
            Log.i(TAG, "background AOT pass finished with code $code")
        }, "aot-bg").start()
    }

    /** A volume key. False: Android is to have it. */
    fun volume(code: Int, down: Boolean): Boolean {
        val link = link ?: return false
        // With Android's volume at 0 Windows' keys change nothing that can be heard: Android has them until it is 1.
        if (code != 0xAD && context.getSystemService(android.media.AudioManager::class.java).getStreamVolume(android.media.AudioManager.STREAM_MUSIC) == 0) return false
        if (down) sound?.touched()
        link.key(code, down)
        return true
    }

    private fun fail(why: String) {
        stop()
        become(State.Failed(why))
    }

    /**
     * The user turns Windows off. It does that in order, as a phone does: services write what they still have in memory.
     * About 20 s of it are one service that waits for a modem (UserDataSvc, 02-kernel.md).
     */
    fun turnOff() {
        if (state == State.Closing) return
        val link = link
        if (state != State.Running || link == null) return stop()
        val mine = round
        become(State.Closing)
        sensors.end()
        awake.acquire(CLOSING + 10_000)
        link.turnOff()
        main.postDelayed({
            if (round != mine) return@postDelayed
            Log.w(TAG, "Windows did not end by itself")
            stop()
        }, CLOSING)
    }

    // Only a power action from Settings should uncover Windows. Image changes and AOT work
    // have their own progress pages. A confirmation must still refer to the same session.
    var showFarewell = false
        private set

    fun confirmPower(current: Link, restart: Boolean): Boolean {
        if (link !== current || state != State.Running || goesOn || restart && settingUp) return false
        showFarewell = !settingUp && frame != null
        if (restart) whenOff(::start) else turnOff()
        return showFarewell
    }

    fun stop() = stop(false)

    /** Stops Windows (if running), clears the AOT cache, and restarts to recompile all 32-bit files from scratch. */
    fun rebuildAot() {
        whenOff {
            windows.clearAotCache()
            forceAotRebuild = true
            start()
        }
    }

    private fun stop(byItself: Boolean) {
        end(byItself)
        next?.let { what ->
            next = null
            return what()
        }
        SessionService.stop(context)
        become(State.Off)
    }

    /** [byItself]: Windows is just ending, and only has to be waited for. */
    private fun end(byItself: Boolean = false) {
        round++
        windows.cancelDownload()
        device?.stop()
        device = null
        camera.end()
        wifi.end()
        sensors.end()
        link?.close()
        link = null
        sound?.stop()
        sound = null
        frame = null
        showFarewell = false
        settingUp = false
        awake.release()
        process?.let { ending = Thread { windows.end(it, byItself) }.apply { start() } }
        process = null
        bgAotProcess?.let { runCatching { it.destroy() } }
        bgAotProcess = null
        lastAppInstallStamp = null
        appInstallPendingSince = 0L
    }

    /** Triggers `setup.exe install-queue` inside the running Windows session to process queued app installs. */
    fun triggerInstallQueue(): Boolean {
        val l = link ?: return false
        if (state != State.Running) return false
        l.start("--no-console\t--system\tC:\\Programs\\W10M\\setup.exe\tinstall-queue")
        return true
    }

    override fun onFrame(frame: Frame, part: Rect?) {
        val first = this.frame == null
        this.frame = frame
        onNewFrame(frame, part)
        if (first) main.post {
            if (state != State.Starting) return@post
            become(State.Running)
            windows.toStart().forEach { link?.start(it) }
            if (AppInstaller.hasPendingJobs(context)) triggerInstallQueue()
        }
    }

    override fun onCamera(line: String, memory: java.io.FileDescriptor?) = camera.take(line, memory)

    override fun onMicrophone(line: String, memory: java.io.FileDescriptor?) = microphone.take(line, memory)

    override fun onFilms(memory: java.io.FileDescriptor?) = films.take(memory)

    override fun onWifi(line: String) = wifi.take(line)

    override fun onMotor(line: String) = motor.take(line)

    override fun onColors(light: Boolean, accent: Int) {
        main.post {
            val now = Colors(light, accent)
            if (now == Colors.of(context)) return@post
            Colors.keep(context, now)
            onNewColors()
        }
    }

    override fun onSensors(from: Link, intervals: String) {
        main.post { if (from === link) sensors.demand(intervals) }
    }

    override fun onGone(from: Link) {
        camera.gone()
        microphone.gone()
        films.gone()
        motor.stop()
        main.post { if (from === link) sensors.disconnected() }
    }

    override fun onEnded(restart: Boolean) {
        val mine = round
        main.post {
            if (round != mine) return@post
            // Whatever the reason: who turns it off does not want it again.
            if (!restart || state == State.Closing) return@post stop(true)
            // As a phone does when a process ends that Windows cannot do without. The service stays: while the app is
            // not in front, it could not be started again.
            val now = SystemClock.elapsedRealtime()
            restarts.addLast(now)
            while (now - restarts.first() > RESTARTS_WITHIN) restarts.removeFirst()
            // An app that was being installed when Android ended Windows can cost the next start, and so can each of several:
            // two in a row have been seen, and then all went well (02-kernel.md, section 5).
            if (restarts.size > if (windows.settingUp()) RESTARTS_SETTING_UP else RESTARTS) {
                restarts.clear()
                return@post fail(context.getString(R.string.restarts_often) + "\n\n" + Windows.tail(windows.kernelLog, 600))
            }
            Log.i(TAG, "Windows restarts")
            end(true)
            // A page of ours would be gone before it can be read: the first picture of Windows comes at once.
            Toast.makeText(context, R.string.starting_again, Toast.LENGTH_LONG).show()
            start()
        }
    }

    companion object {
        const val TAG = "W10M"

        /** The phone's screen, whatever the device's is: the system has its pictures and layouts for this one only. */
        const val WIDTH = 1440
        const val HEIGHT = 2560

        /** Upper bound matching `kScreenMost` in `kernel/src/win32k/host.hpp`. */
        private const val MAX_DIMENSION = 3840
        private const val MIN_DIMENSION = 640

        /** The size of Windows' screen on a display of that size, upright and aligned to 4 px. */
        fun resolveResolution(
            extendCutout: Boolean,
            physW: Int,
            physH: Int,
            topInset: Int,
        ): Pair<Int, Int> {
            if (physW <= 0 || physH <= 0) return WIDTH to HEIGHT
            val portraitW = minOf(physW, physH)
            val fullH = maxOf(physW, physH)
            val usableH = if (extendCutout) fullH else (fullH - topInset.coerceAtLeast(0))
            val w = (portraitW and 3.inv()).coerceIn(MIN_DIMENSION, MAX_DIMENSION)
            val h = (usableH and 3.inv()).coerceIn(MIN_DIMENSION, MAX_DIMENSION)
            return w to h
        }

        /** As long as Windows may take to end, in milliseconds; 21 s were measured. */
        private const val CLOSING = 40_000L

        /** More restarts than this within the time, in milliseconds, and Windows is not started again by itself. */
        private const val RESTARTS = 5
        private const val RESTARTS_SETTING_UP = 8
        private const val RESTARTS_WITHIN = 3 * 60 * 1000L
        private var one: Session? = null

        fun get(context: Context) = one ?: Session(context.applicationContext).also { one = it }
    }
}
