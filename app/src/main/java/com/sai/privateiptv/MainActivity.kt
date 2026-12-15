package com.sai.privateiptv

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

@OptIn(UnstableApi::class)
class MainActivity : AppCompatActivity() {

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 12; Google TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
        /** Some IPTV servers only answer media-player user agents. */
        private const val PLAYER_USER_AGENT = "VLC/3.0.20 LibVLC/3.0.20"
        private const val PREFS = "settings"
        private const val KEY_PLAYLIST_URL = "playlist_url"
    }

    private data class LoadResult(
        val channels: List<Channel>,
        val fromCache: Boolean,
        val error: String?,
    )

    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }

    /**
     * The user's playlist link. It is entered in the app and saved only in this
     * device's private app storage; it is never part of the source code or APK.
     */
    private val playlistUrl: String?
        get() = prefs.getString(KEY_PLAYLIST_URL, null)?.takeIf { it.isNotBlank() }

    /** Shows only the site name on screen, never the full link (it contains a login). */
    private fun labelFor(url: String): String =
        Uri.parse(url).host ?: getString(R.string.custom_playlist)

    private lateinit var playlistButton: TextView

    private lateinit var browseView: View
    private lateinit var groupList: RecyclerView
    private lateinit var channelList: RecyclerView
    private lateinit var statusText: TextView
    private lateinit var playerView: PlayerView
    private lateinit var overlay: TextView
    private lateinit var loading: ProgressBar

    private var player: ExoPlayer? = null
    private var groups: List<Group> = emptyList()
    private var playingList: List<Channel> = emptyList()
    private var playingIndex = -1
    private var retriedAsHls = false

    private val groupAdapter = GroupAdapter(onSelected = ::showGroup)
    private val channelAdapter = ChannelAdapter(onClick = ::onChannelClicked)
    private val hideOverlay = Runnable { overlay.visibility = View.GONE }

    private val isPlaying get() = playerView.visibility == View.VISIBLE

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        browseView = findViewById(R.id.browse)
        groupList = findViewById(R.id.groupList)
        channelList = findViewById(R.id.channelList)
        statusText = findViewById(R.id.status)
        playerView = findViewById(R.id.playerView)
        overlay = findViewById(R.id.overlay)
        loading = findViewById(R.id.loading)
        playlistButton = findViewById(R.id.playlistButton)
        playlistButton.setOnClickListener { showPlaylistDialog() }

        playerView.useController = false
        playerView.setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)

        setUpList(groupList, groupAdapter)
        setUpList(channelList, channelAdapter)

        loadPlaylist()
    }

    private fun setUpList(list: RecyclerView, adapter: RecyclerView.Adapter<*>) {
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        // Change animations swap the row view and would steal D-pad focus
        (list.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
    }

    // ---------------------------------------------------------------- playlist

    private fun loadPlaylist() {
        val url = playlistUrl
        if (url == null) {
            // First launch (or link cleared): nothing to load until the user adds a link
            groups = emptyList()
            groupAdapter.items = emptyList()
            channelAdapter.items = emptyList()
            statusText.text = getString(R.string.no_playlist)
            playlistButton.text = getString(R.string.playlist_add)
            playlistButton.requestFocus()
            showPlaylistDialog()
            return
        }
        val label = labelFor(url)
        loading.visibility = View.VISIBLE
        statusText.text = getString(R.string.loading_from, label)
        playlistButton.text = getString(R.string.playlist_button, label)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { fetchChannels(url) }
            loading.visibility = View.GONE
            val channels = result.channels
            if (channels.isEmpty()) {
                groups = emptyList()
                groupAdapter.items = emptyList()
                channelAdapter.items = emptyList()
                statusText.text = getString(
                    R.string.load_failed_from, label,
                    result.error ?: getString(R.string.error_unknown),
                )
                playlistButton.requestFocus()
                return@launch
            }
            val byGroup = channels.groupBy { it.group } // keeps playlist order
            groups = listOf(Group(getString(R.string.all_channels), channels)) +
                byGroup.map { (name, list) -> Group(name, list) }
            groupAdapter.items = groups
            showGroup(0)
            statusText.text = getString(
                if (result.fromCache) R.string.status_cached else R.string.status_live,
                label, channels.size, byGroup.size,
            )
            groupList.post { groupList.getChildAt(0)?.requestFocus() }
        }
    }

    /**
     * Downloads the playlist (trying a browser, then a media-player user agent);
     * falls back to the last good copy of the same playlist if that fails.
     */
    private fun fetchChannels(url: String): LoadResult {
        val cache = File(filesDir, "playlist_${Integer.toHexString(url.hashCode())}.m3u")
        var error: String? = null
        for (agent in listOf(USER_AGENT, PLAYER_USER_AGENT)) {
            try {
                val text = download(url, agent)
                val parsed = M3uParser.parse(text)
                if (parsed.isNotEmpty()) {
                    cache.writeText(text)
                    return LoadResult(parsed, fromCache = false, error = null)
                }
                error = getString(R.string.error_not_playlist)
            } catch (e: HttpError) {
                error = "HTTP ${e.code}"
            } catch (e: Exception) {
                error = e.javaClass.simpleName
            }
        }
        if (cache.exists()) {
            val cached = M3uParser.parse(cache.readText())
            if (cached.isNotEmpty()) return LoadResult(cached, fromCache = true, error = error)
        }
        return LoadResult(emptyList(), fromCache = false, error = error)
    }

    private class HttpError(val code: Int) : Exception()

    /** GET with manual redirects, so http <-> https hops are followed too. */
    private fun download(startUrl: String, agent: String): String {
        var url = startUrl
        repeat(6) {
            val conn = URL(url).openConnection() as HttpURLConnection
            try {
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 15_000
                conn.readTimeout = 60_000
                conn.setRequestProperty("User-Agent", agent)
                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location") ?: throw HttpError(code)
                    url = URL(URL(url), location).toString()
                    return@repeat
                }
                if (code !in 200..299) throw HttpError(code)
                return conn.inputStream.bufferedReader().use { it.readText() }
            } finally {
                conn.disconnect()
            }
        }
        throw HttpError(310) // too many redirects
    }

    private fun showPlaylistDialog() {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_DONE
            hint = getString(R.string.playlist_hint)
            setText(prefs.getString(KEY_PLAYLIST_URL, null).orEmpty())
        }
        val box = FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.playlist_title)
            .setMessage(R.string.playlist_message)
            .setView(box)
            .setPositiveButton(R.string.playlist_load) { _, _ ->
                val url = input.text.toString().trim()
                if (url.startsWith("http://", ignoreCase = true) ||
                    url.startsWith("https://", ignoreCase = true)
                ) {
                    prefs.edit().putString(KEY_PLAYLIST_URL, url).apply()
                    loadPlaylist()
                } else {
                    Toast.makeText(this, R.string.playlist_invalid, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        input.requestFocus()
    }

    private fun showGroup(index: Int) {
        val group = groups.getOrNull(index) ?: return
        channelAdapter.items = group.channels
        channelList.scrollToPosition(0)
    }

    // ---------------------------------------------------------------- playback

    private fun onChannelClicked(position: Int) {
        playingList = channelAdapter.items
        play(position)
    }

    private fun play(index: Int) {
        val ch = playingList.getOrNull(index) ?: return
        if (ch.isExternal) {
            openExternally(ch)
            return
        }
        playingIndex = index
        retriedAsHls = false
        val p = player ?: buildPlayer().also {
            player = it
            playerView.player = it
        }
        p.setMediaItem(mediaItemFor(ch, forceHls = false))
        p.prepare()
        p.playWhenReady = true

        browseView.visibility = View.GONE
        playerView.visibility = View.VISIBLE
        playerView.requestFocus()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        showOverlay("${index + 1}  ${ch.name}\n${ch.group}")
    }

    private fun buildPlayer(): ExoPlayer {
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(USER_AGENT)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(15_000)
        val mediaSourceFactory = DefaultMediaSourceFactory(DefaultDataSource.Factory(this, http))
        return ExoPlayer.Builder(this)
            .setMediaSourceFactory(mediaSourceFactory)
            .build()
            .also { it.addListener(playerListener) }
    }

    private fun mediaItemFor(ch: Channel, forceHls: Boolean): MediaItem {
        val path = Uri.parse(ch.url).path.orEmpty().lowercase()
        val mime = when {
            forceHls || path.endsWith(".m3u8") || path.endsWith(".m3u") -> MimeTypes.APPLICATION_M3U8
            path.endsWith(".mpd") -> MimeTypes.APPLICATION_MPD
            else -> null // let ExoPlayer detect (.ts, .mp4, rtsp://, ...)
        }
        return MediaItem.Builder().setUri(ch.url).apply { mime?.let { setMimeType(it) } }.build()
    }

    private val playerListener = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            val p = player ?: return
            val ch = playingList.getOrNull(playingIndex) ?: return
            when {
                // Live stream fell too far behind: jump back to the live edge
                error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> {
                    p.seekToDefaultPosition()
                    p.prepare()
                }
                // Many IPTV URLs are HLS without a .m3u8 extension: try once as HLS
                !retriedAsHls && p.currentMediaItem?.localConfiguration?.mimeType == null -> {
                    retriedAsHls = true
                    p.setMediaItem(mediaItemFor(ch, forceHls = true))
                    p.prepare()
                }
                else -> showOverlay(
                    getString(R.string.cannot_play, ch.name, error.errorCodeName),
                    sticky = true,
                )
            }
        }
    }

    /** Channel up / down while watching; skips YouTube/Twitch entries. */
    private fun zap(step: Int) {
        if (playingList.isEmpty()) return
        var i = playingIndex
        repeat(playingList.size) {
            i = (i + step + playingList.size) % playingList.size
            if (!playingList[i].isExternal) {
                play(i)
                return
            }
        }
    }

    private fun stopPlayback() {
        player?.stop()
        playerView.visibility = View.GONE
        overlay.visibility = View.GONE
        browseView.visibility = View.VISIBLE
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        focusChannelRow()
    }

    private fun focusChannelRow() {
        if (playingList !== channelAdapter.items) return
        val i = playingIndex.coerceAtLeast(0)
        channelList.scrollToPosition(i)
        channelList.post {
            channelList.findViewHolderForAdapterPosition(i)?.itemView?.requestFocus()
        }
    }

    private fun openExternally(ch: Channel) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(ch.url)))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, getString(R.string.no_app_for, ch.name), Toast.LENGTH_LONG).show()
        }
    }

    private fun showOverlay(text: String, sticky: Boolean = false) {
        overlay.removeCallbacks(hideOverlay)
        overlay.text = text
        overlay.visibility = View.VISIBLE
        if (!sticky) overlay.postDelayed(hideOverlay, 4_000)
    }

    // ---------------------------------------------------------------- remote keys

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        if (isPlaying) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_BACK -> {
                    if (event.action == KeyEvent.ACTION_UP) stopPlayback()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                    if (down) zap(-1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                    if (down) zap(+1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    if (down && event.repeatCount == 0) {
                        player?.let { it.playWhenReady = !it.playWhenReady }
                        val ch = playingList.getOrNull(playingIndex)
                        val state = if (player?.playWhenReady == true) "▶" else "❚❚"
                        showOverlay("$state  ${playingIndex + 1}  ${ch?.name.orEmpty()}")
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> return true
            }
        } else if (down && event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
            // From the channel column, always go back to the *selected* group,
            // not whichever group row happens to be beside the focused channel.
            val focused = currentFocus
            if (focused != null && channelList.findContainingItemView(focused) != null) {
                groupList.findViewHolderForAdapterPosition(groupAdapter.selected)
                    ?.itemView?.requestFocus()
                    ?: groupList.scrollToPosition(groupAdapter.selected)
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onStop() {
        super.onStop()
        if (isPlaying) stopPlayback()
        player?.release()
        player = null
        playerView.player = null
    }
}
