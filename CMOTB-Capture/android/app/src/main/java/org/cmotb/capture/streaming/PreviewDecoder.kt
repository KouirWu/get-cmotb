package org.cmotb.capture.streaming

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import org.cmotb.capture.core.EventLog
import org.cmotb.capture.protocol.AccessUnit
import org.cmotb.capture.protocol.AnnexB
import org.cmotb.capture.protocol.ParameterSets
import org.cmotb.capture.protocol.VideoCodec
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class PreviewStats(
    val decoderConfigured: Boolean = false,
    val decoderAvailable: Boolean = true,
    val width: Int? = null,
    val height: Int? = null,
    val renderedFrames: Long = 0,
    val droppedPreviewFrames: Long = 0,
    val decodeErrors: Int = 0,
    val unrecoverableErrors: Int = 0,
    val lastError: String? = null,
    val surfaceAttached: Boolean = false,
)

data class PreviewStreamConfig(
    val codec: VideoCodec,
    val sets: ParameterSets?,
    val width: Int?,
    val height: Int?,
)

/**
 * Best-effort H.264/H.265 preview decoder feeding a SurfaceView surface.
 *
 * It runs on its own thread with a tiny bounded queue (drops OLD preview frames, never blocks the
 * recorder). A decoder failure is strictly a preview problem: recording continues untouched and
 * the UI shows a warning. `decode_errors` in quality_report is the count of media codec errors
 * that required a decoder reset (only reported when preview actually ran, otherwise null).
 */
class PreviewDecoder(private val log: EventLog) {
    private val queue = LinkedBlockingQueue<AccessUnit>(3)
    private val lock = Any()

    @Volatile private var running = false
    @Volatile private var thread: Thread? = null
    @Volatile private var surface: Surface? = null
    @Volatile private var config: PreviewStreamConfig? = null
    @Volatile private var configDirty = false

    @Volatile private var configured = false
    @Volatile private var everConfigured = false
    @Volatile private var available = true
    @Volatile private var width: Int? = null
    @Volatile private var height: Int? = null
    @Volatile private var lastError: String? = null

    private val rendered = AtomicLong(0)
    private val dropped = AtomicLong(0)
    private val decodeErrors = AtomicInteger(0)
    private val unrecoverable = AtomicInteger(0)

    fun start() {
        synchronized(lock) {
            if (running) return
            running = true
            val t = Thread({ runLoop() }, "cmotb-preview")
            t.isDaemon = true
            thread = t
            t.start()
        }
    }

    fun release() {
        running = false
        val t = thread
        thread = null
        if (t != null && t !== Thread.currentThread()) runCatching { t.join(800) }
        queue.clear()
    }

    /** Called from the SurfaceHolder callback (UI thread). */
    fun setSurface(surface: Surface?) {
        this.surface = surface
        if (surface != null) {
            available = true
            unrecoverable.set(0)
            lastError = null
        }
    }

    /** Updates codec/parameter-set info from SDP or in-band NALs; triggers a reconfigure if changed. */
    fun updateStreamInfo(codec: VideoCodec, sets: ParameterSets?, width: Int?, height: Int?) {
        val next = PreviewStreamConfig(codec, sets?.copyDeep(), width, height)
        val cur = config
        val same = cur != null && cur.codec == next.codec &&
            ((cur.sets == null && next.sets == null) || (cur.sets != null && next.sets != null && cur.sets.sameAs(next.sets))) &&
            cur.width == next.width && cur.height == next.height
        if (!same) {
            config = next
            configDirty = true
        }
    }

    /** Clears queued preview frames between connections; keeps the decoder thread and surface. */
    fun resetStream() {
        queue.clear()
        configDirty = true
    }

    /** Non-blocking: drops the oldest preview frames when the decoder is behind. Never touches recording. */
    fun onAccessUnit(au: AccessUnit) {
        if (!running) return
        if (!queue.offer(au)) {
            queue.poll()
            dropped.incrementAndGet()
            queue.offer(au)
        }
    }

    fun stats(): PreviewStats = PreviewStats(
        decoderConfigured = configured || everConfigured,
        decoderAvailable = available,
        width = width,
        height = height,
        renderedFrames = rendered.get(),
        droppedPreviewFrames = dropped.get(),
        decodeErrors = decodeErrors.get(),
        unrecoverableErrors = unrecoverable.get(),
        lastError = lastError,
        surfaceAttached = surface != null,
    )

    /** Value for quality_report.decode_errors: null when the preview decoder never ran. */
    fun decodeErrorsForReport(): Int? = if (everConfigured) unrecoverable.get() else null

    fun resetCounters() {
        rendered.set(0)
        dropped.set(0)
        decodeErrors.set(0)
        unrecoverable.set(0)
        lastError = null
        available = true
    }

    private fun runLoop() {
        var codec: MediaCodec? = null
        var usedSurface: Surface? = null
        var needKeyframe = true
        var consecutiveErrors = 0
        var retryAtMs = 0L
        var formatCounted = false

        fun releaseCodec() {
            val c = codec
            codec = null
            configured = false
            usedSurface = null
            if (c != null) {
                runCatching { c.stop() }
                runCatching { c.release() }
            }
        }

        while (running) {
            try {
                val s = surface
                if (s !== usedSurface) {
                    releaseCodec()
                    needKeyframe = true
                    consecutiveErrors = 0
                }
                val dirty = configDirty
                if (dirty) {
                    configDirty = false
                    releaseCodec()
                    needKeyframe = true
                }
                val au = queue.poll(30, TimeUnit.MILLISECONDS) ?: continue
                if (s == null) {
                    dropped.incrementAndGet()
                    continue
                }
                if (codec == null) {
                    if (!available || System.currentTimeMillis() < retryAtMs) {
                        dropped.incrementAndGet()
                        continue
                    }
                    val cfg = config
                    if (cfg == null || cfg.sets == null || !cfg.sets.isCompleteFor(cfg.codec)) {
                        dropped.incrementAndGet()
                        continue
                    }
                    val w = cfg.width ?: 1920
                    val h = cfg.height ?: 1080
                    val format = buildDecoderFormat(cfg, w, h)
                    val c = MediaCodec.createDecoderByType(cfg.codec.mime)
                    c.configure(format, s, null, 0)
                    c.start()
                    codec = c
                    usedSurface = s
                    configured = true
                    everConfigured = true
                    needKeyframe = true
                    formatCounted = false
                    log.info("preview", "MediaCodec configured for ${cfg.codec.label} (${w}x${h}), surface attached")
                }
                if (needKeyframe && !au.keyframe) {
                    dropped.incrementAndGet()
                    continue
                }
                val c = codec!!
                if (c === null) continue
                if (needKeyframe) needKeyframe = false
                feedAndDrain(c, au)
                consecutiveErrors = 0
                // Read output format dimensions when available.
                if (!formatCounted) {
                    runCatching {
                        val fmt = c.outputFormat
                        val ow = fmt.getInteger(MediaFormat.KEY_WIDTH)
                        val oh = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                        if (ow > 0 && oh > 0) {
                            width = ow
                            height = oh
                            formatCounted = true
                            log.info("preview", "decoder output ${ow}x${oh}")
                        }
                    }
                }
            } catch (t: Throwable) {
                consecutiveErrors++
                decodeErrors.incrementAndGet()
                lastError = "${t.javaClass.simpleName}: ${t.message}"
                log.warn("preview", "decode error #$consecutiveErrors: ${t.javaClass.simpleName}: ${t.message} (recording continues)")
                releaseCodec()
                needKeyframe = true
                if (consecutiveErrors >= 3) {
                    available = false
                    unrecoverable.incrementAndGet()
                    retryAtMs = System.currentTimeMillis() + 3000L
                    log.error("preview", "decoder unavailable after $consecutiveErrors consecutive errors; recording continues without preview")
                    // allow a later retry after backoff
                    consecutiveErrors = 0
                    available = true
                }
            }
        }
        releaseCodec()
    }

    private fun buildDecoderFormat(cfg: PreviewStreamConfig, width: Int, height: Int): MediaFormat {
        val sets = cfg.sets!!
        val format = MediaFormat.createVideoFormat(cfg.codec.mime, width, height)
        when (cfg.codec) {
            VideoCodec.H264 -> {
                format.setByteBuffer("csd-0", ByteBuffer.wrap(AnnexB.join(sets.sps)))
                format.setByteBuffer("csd-1", ByteBuffer.wrap(AnnexB.join(sets.pps)))
            }
            VideoCodec.H265 -> {
                format.setByteBuffer("csd-0", ByteBuffer.wrap(AnnexB.join(sets.vps)))
                format.setByteBuffer("csd-1", ByteBuffer.wrap(AnnexB.join(sets.sps)))
                format.setByteBuffer("csd-2", ByteBuffer.wrap(AnnexB.join(sets.pps)))
            }
        }
        return format
    }

    private fun feedAndDrain(codec: MediaCodec, au: AccessUnit) {
        val inIdx = codec.dequeueInputBuffer(4_000L)
        if (inIdx < 0) {
            dropped.incrementAndGet()
            return
        }
        val input = codec.getInputBuffer(inIdx)
        if (input == null) {
            dropped.incrementAndGet()
            return
        }
        input.clear()
        input.put(au.annexb)
        val ptsUs = (au.pts90k * 1_000_000L) / 90_000L
        codec.queueInputBuffer(inIdx, 0, au.annexb.size, ptsUs, 0)

        val info = MediaCodec.BufferInfo()
        var drained = 0
        while (drained < 8) {
            val outIdx = codec.dequeueOutputBuffer(info, 0)
            if (outIdx >= 0) {
                val render = info.size > 0 || (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) == 0
                // Render even zero-size config buffers harmlessly; always release the buffer.
                codec.releaseOutputBuffer(outIdx, render && info.size > 0)
                rendered.incrementAndGet()
                drained++
            } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                runCatching {
                    val fmt = codec.outputFormat
                    val ow = fmt.getInteger(MediaFormat.KEY_WIDTH)
                    val oh = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                    if (ow > 0 && oh > 0) {
                        width = ow
                        height = oh
                    }
                }
            } else {
                break
            }
        }
    }
}
