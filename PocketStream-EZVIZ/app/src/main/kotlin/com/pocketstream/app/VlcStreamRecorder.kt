package com.pocketstream.app

import android.content.Context
import android.net.Uri
import android.util.Log
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer

/**
 * Route-1 fallback recorder: a headless LibVLC instance that stream-copies the
 * camera RTSP feed into an MP4 without attaching a display. The preview keeps
 * running on Media3 hardware decode, so the two decoders are independent.
 *
 * This opens a second RTSP session on the camera. Use only if the camera
 * accepts it; the default hardware engine records from the preview's own
 * connection and does not touch LibVLC at all.
 */
class VlcStreamRecorder(private val appContext: Context) {

    companion object {
        private const val TAG = "VlcStreamRecorder"
    }

    private var libVLC: LibVLC? = null
    private var player: MediaPlayer? = null
    private var active = false

    fun start(url: String, outputPath: String): Boolean {
        stop()
        return try {
            val options = ArrayList<String>().apply {
                add("--network-caching=150")
                add("--live-caching=150")
                add("--clock-jitter=0")
                add("--clock-synchro=0")
                add("--no-video-title-show")
            }
            val vlc = LibVLC(appContext, options)
            libVLC = vlc
            val media = Media(vlc, Uri.parse(url))
            // Stream copy only (no transcode): MP4 muxer receives the camera's packets.
            media.addOption(":sout=#std{access=file,mux=mp4,dst=$outputPath}")
            media.addOption(":sout-keep")
            media.addOption(":network-caching=150")
            media.addOption(":live-caching=150")
            val p = MediaPlayer(vlc)
            player = p
            p.media = media
            media.release()
            p.play()
            active = true
            Log.i(TAG, "VLC fallback recorder started -> $outputPath")
            true
        } catch (e: Exception) {
            Log.e(TAG, "VLC fallback recorder start failed", e)
            stop()
            false
        }
    }

    fun stop() {
        val p = player
        player = null
        if (p != null) {
            try {
                p.stop()
            } catch (e: Exception) {
                Log.w(TAG, "player stop: ${e.message}")
            }
            try {
                p.release()
            } catch (e: Exception) {
                Log.w(TAG, "player release: ${e.message}")
            }
        }
        val v = libVLC
        libVLC = null
        if (v != null) {
            try {
                v.release()
            } catch (e: Exception) {
                Log.w(TAG, "libvlc release: ${e.message}")
            }
        }
        active = false
    }

    fun isActive(): Boolean = active
}
