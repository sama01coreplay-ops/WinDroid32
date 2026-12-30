package io.github.sama01coreplayops.windroid32

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.DataSpace
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.OrientationEventListener
import java.io.FileDescriptor
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * The phone's cameras for Windows. The lines between here and the kernel are in kernel/src/nt/camera.hpp.
 *
 * Windows always knows which cameras there are. One is open only while a Windows program takes its pictures and the
 * screen of Windows is to be seen; Android shows its sign for the camera just as long. Each picture goes into the memory
 * that the kernel shares, and nowhere else.
 */
class Camera(private val context: Context) {
    /** On the main thread: a Windows program wants the camera, and the user has not been asked. The activity does that. */
    var onAsk: () -> Unit = {}
    /** Whether that question is still open. */
    @Volatile var asking = false
        private set

    private class Eye(val id: String, val timed: Boolean, val rates: List<Range<Int>>, val focus: Boolean, val line: String)
    private data class Wish(val stream: Int, val front: Boolean, val width: Int, val height: Int, val rate: Int)
    private enum class State { NONE, ASKED, RUNS, DENIED, LOST }

    private val manager = context.getSystemService(CameraManager::class.java)
    private val main = Handler(context.mainLooper)
    // Everything below happens on this thread.
    private val handler = Handler(HandlerThread("camera").apply { start() }.looper)
    private var tell: (String) -> Unit = {}
    private var eyes = emptyMap<Boolean, Eye>()
    private var memory = 0L
    private var seen = false
    private var wish: Wish? = null
    private var state = State.NONE
    /** Counts the openings and closings: what an earlier one still has to say is not heard. */
    private var round = 0
    private var opening = false
    private var device: CameraDevice? = null
    private var reader: ImageReader? = null
    private var failures = 0
    /** How far the phone is turned clockwise, as Windows knows it. */
    private var turn = 0

    private val available = object : CameraManager.AvailabilityCallback() {
        // Whichever it is: on many phones only one can be open.
        override fun onCameraAvailable(id: String) = open()
        override fun onCameraAccessPrioritiesChanged() = open()
    }

    private val position = object : OrientationEventListener(context) {
        // On the main thread.
        override fun onOrientationChanged(degrees: Int) {
            if (degrees != ORIENTATION_UNKNOWN) handler.post { turned(degrees) } // else it lies flat
        }
    }

    /** Windows starts; `tell` brings it lines. */
    fun begin(tell: (String) -> Unit) {
        handler.post {
            this.tell = tell
            turn = 0
            if (eyes.isEmpty()) eyes = look()
            tell("C ${eyes.size}" + eyes.values.joinToString("") { "; ${it.line}" })
            if (allowed()) tell("Q 1")
            manager.registerAvailabilityCallback(available, handler)
        }
    }

    fun end() {
        handler.post {
            forget()
            manager.unregisterAvailabilityCallback(available)
            tell = {}
        }
    }

    /** Whether the screen of Windows is to be seen. */
    fun seen(yes: Boolean) {
        handler.post {
            seen = yes
            if (yes) open() else if (wish != null) rest()
        }
    }

    /** What the user has said to the question. */
    fun answered(yes: Boolean) {
        asking = false
        handler.post { tell(if (yes) "Q 1" else "Q 2") }
    }

    /** A line that begins with `c`, on a thread of the link; with the first about pictures comes the memory for them. */
    fun take(line: String, descriptor: FileDescriptor?) {
        val fd = descriptor?.let { d -> ParcelFileDescriptor.dup(d).detachFd().also { Os.close(d) } }
        handler.post {
            if (fd != null) {
                forget()
                memory = Pictures.open(fd)
                if (memory == 0L) Log.i(TAG, "no memory for pictures")
            }
            if (line == "c ask") return@post question()
            val n = line.split(" ").drop(1).mapNotNull { it.toIntOrNull() }
            shut()
            failures = 0
            wish = if (n.size == 5) Wish(n[0], n[1] == 1, n[2], n[3], n[4]) else null
            state = State.ASKED
            open()
        }
    }

    /** The connection to Windows has ended. */
    fun gone() {
        handler.post { forget() }
    }

    private fun allowed() = context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun question() {
        if (allowed()) return tell("Q 1")
        asking = true
        main.post { onAsk() }
    }

    private fun forget() {
        wish = null
        shut()
        if (memory != 0L) Pictures.close(memory)
        memory = 0L
        asking = false
    }

    private fun become(s: State) {
        val w = wish ?: return
        if (s == state) return
        state = s
        tell("S ${w.stream} ${s.ordinal}")
    }

    /** The first camera of Android's list on each side, and what the kernel is to know of it. Needs no permission. */
    private fun look(): Map<Boolean, Eye> {
        val found = sortedMapOf<Boolean, Eye>()
        for (id in runCatching { manager.cameraIdList }.getOrDefault(emptyArray())) {
            val c = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: continue
            val front = when (c[CameraCharacteristics.LENS_FACING]) {
                CameraMetadata.LENS_FACING_BACK -> false
                CameraMetadata.LENS_FACING_FRONT -> true
                else -> continue
            }
            val map = c[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
            if (front in found || map == null) continue
            val all = map.getOutputSizes(ImageFormat.YUV_420_888).orEmpty().filter {
                it.width in 320..1920 && it.width * it.height * 3 / 2 <= Pictures.MOST && it.width % 2 == 0 && it.height % 2 == 0 &&
                    map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, it) <= 34_000_000
            }
            val sizes = all.filter { usual(it) }.ifEmpty { all }.sortedByDescending { it.width * it.height }.take(24)
            if (sizes.isEmpty()) continue
            found[front] = Eye(
                id,
                timed = c[CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE] == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME,
                rates = c[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]?.toList().orEmpty(),
                focus = c[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES]?.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true,
                line = "${if (front) 1 else 0} ${c[CameraCharacteristics.SENSOR_ORIENTATION] ?: 90}" + sizes.joinToString("") { " ${it.width}x${it.height}" },
            )
        }
        return found
    }

    private fun usual(s: Size) = s.width * 9 == s.height * 16 || s.width * 3 == s.height * 4

    /** If a camera is wanted, and nothing speaks against it. */
    @SuppressLint("MissingPermission") // looked at with the rest
    private fun open() {
        val w = wish ?: return
        if (!seen || memory == 0L || opening || device != null || state == State.DENIED || state == State.LOST) return
        val eye = eyes[w.front] ?: return become(State.LOST)
        if (!allowed()) return become(State.DENIED)
        val mine = ++round
        opening = true
        try {
            manager.openCamera(eye.id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (round != mine) return camera.close()
                    opening = false
                    device = camera
                    try {
                        stream(camera, eye, w, mine)
                    } catch (e: Exception) { // CameraAccessException, and what drivers have their framework throw
                        again(e)
                    }
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    // Another app has it now; `available` tells when it is free again.
                    if (round == mine) rest()
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (round != mine) return
                    if (error == ERROR_CAMERA_DISABLED) refuse() else again(CameraAccessException(CameraAccessException.CAMERA_ERROR, "error $error"))
                }
            }, handler)
        } catch (e: CameraAccessException) {
            when (e.reason) {
                CameraAccessException.CAMERA_DISABLED -> refuse()
                CameraAccessException.CAMERA_IN_USE, CameraAccessException.MAX_CAMERAS_IN_USE -> rest()
                else -> again(e)
            }
        } catch (_: SecurityException) {
            refuse()
        } catch (e: RuntimeException) { // IllegalArgumentException: Android's camera service is just being restarted and knows no camera
            again(e)
        }
    }

    private fun stream(camera: CameraDevice, eye: Eye, w: Wish, mine: Int) {
        val pictures = ImageReader.newInstance(w.width, w.height, ImageFormat.YUV_420_888, 3)
        reader = pictures
        pictures.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            image.use { if (round == mine && put(it, w, eye)) runs() }
        }, handler)
        val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(pictures.surface)
            // As many pictures a second as are wanted, and in the dark not less than half of them if there is a choice.
            eye.rates.filter { it.upper == w.rate }.minByOrNull { abs(it.lower - w.rate / 2) }?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            if (eye.focus) set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }.build()
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (round != mine) return
                try {
                    session.setRepeatingRequest(request, null, handler)
                } catch (e: Exception) {
                    again(e)
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                if (round == mine) again(CameraAccessException(CameraAccessException.CAMERA_ERROR, "no session"))
            }
        }
        camera.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(OutputConfiguration(pictures.surface)), handler::post, callback))
        position.enable()
    }

    private fun put(image: Image, w: Wish, eye: Eye): Boolean {
        val (y, u, v) = image.planes
        val now = SystemClock.elapsedRealtimeNanos()
        // Android's cameras give the full range if they do not say otherwise.
        val limited = Build.VERSION.SDK_INT >= 33 && DataSpace.getRange(image.dataSpace) == DataSpace.RANGE_LIMITED
        return Pictures.put(
            memory, w.stream, if (eye.timed) minOf(image.timestamp, now) else now, image.width, image.height,
            y.buffer, u.buffer, v.buffer, y.rowStride, u.rowStride, u.pixelStride, !limited,
        )
    }

    private fun turned(degrees: Int) {
        if (abs((degrees - turn + 540) % 360 - 180) < 60) return // not until it is clear
        turn = (degrees + 45) / 90 * 90 % 360
        tell("O $turn")
    }

    private fun runs() {
        failures = 0
        if (state != State.RUNS) Log.i(TAG, "a camera is open for Windows")
        become(State.RUNS)
    }

    private fun refuse() {
        shut()
        become(State.DENIED)
    }

    /** Nobody sees Windows, or another app has the camera: the program that wants pictures waits. */
    private fun rest() {
        shut()
        become(State.ASKED)
    }

    private fun again(e: Exception) {
        Log.i(TAG, "camera", e)
        shut()
        if (++failures > 5) return become(State.LOST)
        become(State.ASKED)
        handler.postDelayed(::open, 1000)
    }

    /** Closes what is open. No picture stays. */
    private fun shut() {
        round++
        opening = false
        position.disable()
        if (device != null) Log.i(TAG, "the camera is closed")
        device?.close()
        device = null
        reader?.close()
        reader = null
        if (memory != 0L) Pictures.clear(memory)
    }

    private companion object {
        const val TAG = "W10M.camera"
    }
}

/** crates/w10m-camera */
internal object Pictures {
    init {
        System.loadLibrary("w10mcamera")
    }

    /** Bytes that a picture may have (kernel/driver/common/camera.hpp). */
    const val MOST = 4 shl 20

    /** Takes the descriptor over, also when it gives 0: the memory is not the one it should be. */
    @JvmStatic external fun open(fd: Int): Long

    @JvmStatic external fun close(memory: Long)

    /** Gives the memory of all pictures back. */
    @JvmStatic external fun clear(memory: Long)

    /** The planes of an Image in YUV_420_888, with the time of the picture on the clock that goes on in sleep. */
    @JvmStatic external fun put(
        memory: Long, stream: Int, ns: Long, width: Int, height: Int, y: ByteBuffer, u: ByteBuffer, v: ByteBuffer,
        yRow: Int, uvRow: Int, uvStep: Int, full: Boolean,
    ): Boolean
}
