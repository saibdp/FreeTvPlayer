package com.sai.privateiptv

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.LruCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.concurrent.Executors

/**
 * Grabs still frames from a movie for the seek preview.
 *
 * It opens its own connection to the stream (MediaMetadataRetriever), only while
 * the user is seeking; [endSession] closes it again. Many IPTV accounts allow one
 * connection at a time, so a stream that refuses or fails is marked unavailable and
 * is not tried again for the rest of the app session.
 */
class FramePreview(
    private val scope: CoroutineScope,
    private val headers: Map<String, String>,
    private val maxWidth: Int,
    private val maxHeight: Int,
    private val listener: Listener,
) {
    interface Listener {
        fun onFrame(positionMs: Long, frame: Bitmap)
        fun onUnavailable()
    }

    companion object {
        /** Frames are fetched per 10-second slot, so repeated presses reuse them. */
        private const val SLOT_MS = 10_000L
        /** Wait until the user stops on a spot before fetching. */
        private const val SETTLE_MS = 250L
        private const val MAX_FAILURES = 3
    }

    // All retriever work happens on this one thread, in order.
    private val worker = Executors.newSingleThreadExecutor()
    private val dispatcher = worker.asCoroutineDispatcher()

    private var retriever: MediaMetadataRetriever? = null // worker thread only
    @Volatile private var openUrl: String? = null
    private var failures = 0 // worker thread only
    private val unavailable: MutableSet<String> = Collections.synchronizedSet(HashSet())
    private val cache = LruCache<Long, Bitmap>(24)
    private var job: Job? = null // main thread only

    fun isUnavailable(url: String) = url in unavailable

    /** Main thread. Shows a cached frame at once, or fetches one shortly. */
    fun request(url: String, positionMs: Long) {
        if (url in unavailable) {
            listener.onUnavailable()
            return
        }
        val slot = positionMs / SLOT_MS
        if (openUrl == url) {
            cache.get(slot)?.let {
                job?.cancel()
                listener.onFrame(slot * SLOT_MS, it)
                return
            }
        }
        job?.cancel()
        job = scope.launch {
            delay(SETTLE_MS)
            val frame = withContext(dispatcher) { grab(url, slot * SLOT_MS) }
            when {
                frame != null -> listener.onFrame(slot * SLOT_MS, frame)
                url in unavailable -> listener.onUnavailable()
            }
        }
    }

    /** Main thread. Seeking finished: close the extra connection. */
    fun endSession() {
        job?.cancel()
        job = null
        scope.launch(dispatcher) { close() }
    }

    /** Main thread, when the screen is destroyed. */
    fun shutdown() {
        job?.cancel()
        worker.execute { close() }
        worker.shutdown()
    }

    private fun grab(url: String, timeMs: Long): Bitmap? {
        if (url in unavailable) return null
        val slot = timeMs / SLOT_MS
        if (openUrl == url) cache.get(slot)?.let { return it }
        return try {
            val r = retriever?.takeIf { openUrl == url } ?: open(url)
            val us = timeMs * 1000
            val frame = if (Build.VERSION.SDK_INT >= 27) {
                r.getScaledFrameAtTime(
                    us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, maxWidth, maxHeight,
                )
            } else {
                r.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { scaleDown(it) }
            }
            if (frame == null) {
                if (++failures >= MAX_FAILURES) giveUp(url)
            } else {
                failures = 0
                cache.put(slot, frame)
            }
            frame
        } catch (e: Exception) {
            // Refused connection, unsupported container (e.g. HLS), timeout...
            giveUp(url)
            null
        }
    }

    private fun open(url: String): MediaMetadataRetriever {
        close()
        val r = MediaMetadataRetriever()
        r.setDataSource(url, headers)
        retriever = r
        openUrl = url
        failures = 0
        return r
    }

    private fun giveUp(url: String) {
        unavailable.add(url)
        close()
    }

    private fun close() {
        try {
            retriever?.release()
        } catch (_: Exception) {
        }
        retriever = null
        openUrl = null
        cache.evictAll()
    }

    private fun scaleDown(src: Bitmap): Bitmap {
        val scale = minOf(maxWidth.toFloat() / src.width, maxHeight.toFloat() / src.height, 1f)
        if (scale >= 1f) return src
        val out = Bitmap.createScaledBitmap(
            src, (src.width * scale).toInt().coerceAtLeast(1), (src.height * scale).toInt().coerceAtLeast(1), true,
        )
        if (out !== src) src.recycle()
        return out
    }
}
