package io.github.sama01coreplayops.windroid32

import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecInfo.EncoderCapabilities
import android.media.MediaCodecInfo.VideoCapabilities
import android.media.MediaFormat
import android.os.Bundle
import android.util.Log
import java.io.IOException
import java.nio.ByteBuffer

/**
 * One film that a program in Windows makes, such as a video of Camera: its pictures come from there, the phone encodes them, and the
 * pieces go back. Windows has an encoder of its own, but that one uses the processor and is far too slow for a camera.
 */
internal class Recording(memory: Long, seat: Int, width: Int, height: Int, closes: () -> Boolean) : Work(memory, seat, width, height, closes) {
    /** The parameter sets, as the encoder says them. */
    private var head: ByteArray? = null
    private var bytes = 0L
    private lateinit var format: MediaFormat
    private lateinit var name: String

    override val more get() = ", $bytes bytes"

    /** Whether there has been a piece that a film can begin at. Those before it are worthless. */
    private var begun = false

    override fun work(codec: MediaCodec) {
        val sets = synchronized(lock) { head } ?: throw IOException("no parameter sets")
        epoch = Reel.epoch(memory, seat)
        val data = ByteBuffer.allocateDirect(sets.size).put(sets)
        if (Reel.give(memory, seat, Reel.HEAD, epoch, 0, data, 0, sets.size) != 1) throw IOException("no room for the parameter sets")
        Reel.state(memory, seat, true)
        encode()
    }

    /**
     * Windows wants the parameter sets before it gives the first picture, but an encoder tells them only after it has had one. So one
     * gets a picture that nobody sees, and does nothing else: Android's own goes on behind that picture even after stop().
     */
    private fun learn(codec: MediaCodec) {
        val most = System.nanoTime() + PATIENCE
        var fed = false
        while (synchronized(lock) { head } == null) {
            val turn = Reel.turn(memory, seat)
            check()
            synchronized(lock) { outputs.removeFirstOrNull() }?.let {
                if (it.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                    val data = codec.getOutputBuffer(it.index) ?: throw IOException("no buffer")
                    synchronized(lock) { head = ByteArray(it.bytes).also { to -> data.position(it.at); data.get(to) } }
                }
                codec.releaseOutputBuffer(it.index, false)
            }
            if (!fed) synchronized(lock) { inputs.removeFirstOrNull() }?.let {
                val room = codec.getInputBuffer(it) ?: throw IOException("no buffer")
                codec.queueInputBuffer(it, 0, room.capacity(), 0, 0)
                fed = true
            }
            if (!isWanted()) throw IOException("it is not wanted any more")
            if (System.nanoTime() > most) throw IOException("the encoder does not say its parameter sets")
            if (synchronized(lock) { head } == null) Reel.sleep(memory, seat, turn, 100)
        }
    }

    override fun changed(format: MediaFormat) {
        if (head != null) return
        val sets = listOf("csd-0", "csd-1").mapNotNull(format::getByteBuffer).map { b -> ByteArray(b.remaining()).also { b.duplicate().get(it) } }
        if (sets.isNotEmpty()) head = sets.reduce(ByteArray::plus)
    }

    private fun encode() {
        var ends = false // the last piece is there, and Windows does not know yet
        while (isWanted()) {
            val turn = Reel.turn(memory, seat)
            val now = Reel.epoch(memory, seat)
            if (now != epoch) {
                epoch = now
                ends = false
                drop()
            }
            check()
            var worked = false
            if (ends) {
                if (Reel.give(memory, seat, Reel.END, epoch, 0, null, 0, 0) == 1) {
                    ends = false
                    drop() // after its end an encoder takes nothing more
                    continue
                }
            } else {
                val next = synchronized(lock) { outputs.firstOrNull() }
                if (next != null && give(codec!!, next)) {
                    synchronized(lock) { outputs.removeFirst() }
                    ends = next.last
                    worked = true
                }
            }
            if (feed()) worked = true
            if (!worked) Reel.sleep(memory, seat, turn, 1000)
        }
    }

    /** What comes next is for a new encoder, which begins with a picture that a film can begin at. Mostly nothing comes. */
    private fun drop() {
        codec?.release()
        codec = null
        forget()
        begun = false
    }

    /** A film can begin at the next picture. */
    private fun begin(codec: MediaCodec) = codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })

    /** The next picture to the encoder. false: there is none, or nowhere to put it. */
    private fun feed(): Boolean {
        val what = Reel.shot(memory, seat)
        if (what == Reel.NONE) return false
        if (what == Reel.DAMAGED) throw IOException("a picture of another size")
        if (Reel.shotEpoch(memory, seat) != epoch) {
            // Either from before, or Windows has just begun anew.
            if (Reel.shotEpoch(memory, seat) != Reel.epoch(memory, seat)) Reel.shotDone(memory, seat)
            return true
        }
        if (what == Reel.END && inside == 0) {
            if (Reel.give(memory, seat, Reel.END, epoch, 0, null, 0, 0) != 1) return false
            Reel.shotDone(memory, seat)
            return true
        }
        val codec = codec ?: start(name).also { codec = it }
        val index = synchronized(lock) { inputs.removeFirstOrNull() } ?: return false
        if (what == Reel.END) {
            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            Reel.shotDone(memory, seat)
            return true
        }
        if (what == 1) begin(codec)
        val since = System.nanoTime()
        val room = codec.getInputBuffer(index)?.capacity() ?: throw IOException("no buffer")
        val image = codec.getInputImage(index) ?: throw IOException("the encoder does not show how it wants its pictures")
        val (y, u, v) = image.planes
        if (!Reel.fill(memory, seat, y.buffer, u.buffer, v.buffer, y.rowStride, u.rowStride, u.pixelStride)) throw IOException("an image of ${image.width} x ${image.height}")
        codec.queueInputBuffer(index, 0, room, Reel.shotTime(memory, seat), 0)
        Reel.shotDone(memory, seat)
        ++inside
        ++pictures
        copying += System.nanoTime() - since
        return true
    }

    /** false: Windows has to take something first. */
    private fun give(codec: MediaCodec, o: Output): Boolean {
        val data = codec.getOutputBuffer(o.index) ?: throw IOException("no buffer")
        if (o.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
            val same = head?.let { ByteBuffer.wrap(it) == data.duplicate().apply { position(o.at).limit(o.at + o.bytes) } }
            if (same != true) Log.w(FILMS, "film $film: other parameter sets than before")
        } else if (o.bytes > 0) {
            val key = o.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
            if (key || begun) {
                when (Reel.give(memory, seat, if (key) Reel.KEY else Reel.DATA, epoch, o.time, data, o.at, o.bytes)) {
                    0 -> return false
                    -1 -> throw IOException("a piece of ${o.bytes} bytes")
                }
                begun = true
                bytes += o.bytes
            }
        }
        codec.releaseOutputBuffer(o.index, false)
        return true
    }

    /** The phone's first choice for this size, or the next one that takes it. */
    override fun open(): MediaCodec {
        var why: Exception? = null
        for (info in codecs(true, width, height)) {
            for (exactly in listOf(true, false)) {
                try {
                    format = format(info.getCapabilitiesForType(MIME), exactly)
                    val first = start(info.name)
                    try {
                        learn(first)
                    } finally {
                        first.release()
                        forget()
                    }
                    Log.i(FILMS, "film $film, $width x $height, to be made: ${info.name}, $format")
                    name = info.name
                    return start(name)
                } catch (e: Exception) {
                    if (!isWanted()) throw e
                    Log.w(FILMS, "film $film: not with ${info.name}: $e")
                    why = e
                    renew()
                    head = null
                }
            }
        }
        throw IOException("no encoder", why)
    }

    private fun start(name: String): MediaCodec {
        val codec = MediaCodec.createByCodecName(name)
        try {
            codec.setCallback(Calls(), handler)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            return codec
        } catch (e: Exception) {
            codec.release()
            throw e
        }
    }

    /** `exactly`: with what an encoder need not know. */
    private fun format(can: CodecCapabilities, exactly: Boolean): MediaFormat {
        fun order(which: Int) = Reel.order(memory, seat, which)
        val rate = (order(Reel.RATE).toUInt().toDouble() / order(Reel.PER).toUInt().toDouble()).takeIf { it in 1.0..240.0 } ?: 30.0
        val video: VideoCapabilities? = can.videoCapabilities
        val bits = order(Reel.BITS).takeIf { it > 0 } ?: (width * height * rate / 8).toInt()
        val f = MediaFormat.createVideoFormat(MIME, width, height)
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatYUV420Flexible)
        f.setInteger(MediaFormat.KEY_BIT_RATE, video?.bitrateRange?.clamp(bits) ?: bits)
        f.setInteger(MediaFormat.KEY_FRAME_RATE, Math.round(rate).toInt())
        f.setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, order(Reel.GAP).takeIf { it > 0 }?.let { (it / rate).toFloat() } ?: 1f)
        f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0) // Windows gets the pieces in the order in which they are to be seen
        if (!exactly) return f
        f.setInteger(MediaFormat.KEY_PRIORITY, 0)
        if (can.encoderCapabilities?.isBitrateModeSupported(EncoderCapabilities.BITRATE_MODE_VBR) == true) f.setInteger(MediaFormat.KEY_BITRATE_MODE, EncoderCapabilities.BITRATE_MODE_VBR)
        f.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        f.setInteger(MediaFormat.KEY_COLOR_STANDARD, if (order(Reel.MATRIX) == 1) MediaFormat.COLOR_STANDARD_BT709 else MediaFormat.COLOR_STANDARD_BT601_NTSC)
        f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        val profiles = when (order(Reel.PROFILE)) { // as H.264 counts them
            66 -> listOf(CodecProfileLevel.AVCProfileConstrainedBaseline, CodecProfileLevel.AVCProfileBaseline)
            77 -> listOf(CodecProfileLevel.AVCProfileMain)
            100 -> listOf(CodecProfileLevel.AVCProfileHigh)
            else -> emptyList()
        }
        profiles.firstOrNull { p -> can.profileLevels.any { it.profile == p } }?.let { f.setInteger(MediaFormat.KEY_PROFILE, it) }
        return f
    }

    private companion object {
        const val PATIENCE = 2_000_000_000L // ns
    }
}
