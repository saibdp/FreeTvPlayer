package com.sai.privateiptv

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory

/**
 * A second, silent, small player that draws the seek preview box.
 *
 * Unlike grabbing single frames, it keeps the stream open and only jumps to the nearest
 * keyframe on each seek, downloading about 2 seconds at a time, so new frames appear quickly
 * while seeking. It stays ready for 30 seconds after seeking stops, then closes its
 * connection. If the stream fails here (e.g. the provider allows only one connection), the
 * movie is marked as failed and the caller falls back to moving the main picture.
 */
@OptIn(UnstableApi::class)
class PreviewPlayer(
    private val context: Context,
    private val surface: TextureView,
    private val userAgent: String,
    private val listener: Listener,
) {
    interface Listener {
        fun onPreviewFrame()
        fun onPreviewFailed()
    }

    companion object {
        private const val IDLE_RELEASE_MS = 30_000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private val releaseWhenIdle = Runnable { release() }
    private var player: ExoPlayer? = null
    private var url: String? = null
    private val failed = HashSet<String>()

    /** True once a picture has been drawn for the movie that is open. */
    var hasFrame = false
        private set

    fun isFailed(url: String) = url in failed

    fun isReady(url: String) = player != null && this.url == url && hasFrame

    fun seekTo(url: String, item: MediaItem, positionMs: Long) {
        if (url in failed) return
        handler.removeCallbacks(releaseWhenIdle)
        val p = player?.takeIf { this.url == url } ?: open(url, item)
        p.seekTo(positionMs)
    }

    /** Seeking stopped for now: keep the stream ready a little longer, then close it. */
    fun idle() {
        handler.removeCallbacks(releaseWhenIdle)
        handler.postDelayed(releaseWhenIdle, IDLE_RELEASE_MS)
    }

    fun release() {
        handler.removeCallbacks(releaseWhenIdle)
        player?.release()
        player = null
        url = null
        hasFrame = false
    }

    private fun open(url: String, item: MediaItem): ExoPlayer {
        release()
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(userAgent)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(10_000)
        // Tiny buffer: only what is needed to draw the frame at the seek point
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(1_000, 2_000, 250, 500)
            .build()
        val p = ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(context, http)))
            .setLoadControl(loadControl)
            .build()
        p.setSeekParameters(SeekParameters.CLOSEST_SYNC) // nearest keyframe: fastest to show
        p.volume = 0f
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .setMaxVideoSize(640, 360)
            .build()
        p.setVideoTextureView(surface)
        p.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                hasFrame = true
                listener.onPreviewFrame()
            }

            override fun onPlayerError(error: PlaybackException) {
                failed.add(url)
                release()
                listener.onPreviewFailed()
            }
        })
        p.setMediaItem(item)
        p.playWhenReady = false
        p.prepare()
        player = p
        this.url = url
        hasFrame = false
        return p
    }
}
