package com.sai.privateiptv

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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
        private const val RESUME_PREFS = "resume_positions"
        private const val KEY_PLAYLIST_URL = "playlist_url"
        private const val SEEK_STEP_MS = 10_000L
        private const val SEARCH_DEBOUNCE_MS = 150L
    }

    private data class LoadResult(
        val channels: List<Channel>,
        val fromCache: Boolean,
        val error: String?,
    )

    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }
    private val resumePrefs by lazy { getSharedPreferences(RESUME_PREFS, MODE_PRIVATE) }

    /**
     * The user's playlist link. It is entered in the app and saved only in this
     * device's private app storage; it is never part of the source code or APK.
     */
    private val playlistUrl: String?
        get() = prefs.getString(KEY_PLAYLIST_URL, null)?.takeIf { it.isNotBlank() }

    /** Shows only the site name on screen, never the full link (it contains a login). */
    private fun labelFor(url: String): String =
        Uri.parse(url).host ?: getString(R.string.custom_playlist)

    private lateinit var browseView: View
    private lateinit var playlistButton: TextView
    private lateinit var tabLive: TextView
    private lateinit var tabVod: TextView
    private lateinit var searchBox: EditText
    private lateinit var groupList: RecyclerView
    private lateinit var channelList: RecyclerView
    private lateinit var statusText: TextView
    private lateinit var playerView: PlayerView
    private lateinit var overlay: TextView
    private lateinit var loading: ProgressBar

    // Playlist content
    private var allChannels: List<Channel> = emptyList()
    private var sections: Map<Kind, List<Group>> = emptyMap()
    private var currentKind = Kind.LIVE
    private var groups: List<Group> = emptyList()
    private var baseStatus: CharSequence = ""

    // Search
    private var searchJob: Job? = null
    private var suppressSearch = false

    // Playback
    private var player: ExoPlayer? = null
    private var playingList: List<Channel> = emptyList()
    private var playingIndex = -1
    private var current: Channel? = null
    private var retriedAsHls = false

    private val groupAdapter = GroupAdapter(onSelected = ::onGroupSelected)
    private val channelAdapter = ChannelAdapter(onClick = ::onChannelClicked)
    private val hideOverlay = Runnable { overlay.visibility = View.GONE }

    private val isPlaying get() = playerView.visibility == View.VISIBLE
    private val currentIsVod get() = current?.kind == Kind.VOD

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        browseView = findViewById(R.id.browse)
        playlistButton = findViewById(R.id.playlistButton)
        tabLive = findViewById(R.id.tabLive)
        tabVod = findViewById(R.id.tabVod)
        searchBox = findViewById(R.id.searchBox)
        groupList = findViewById(R.id.groupList)
        channelList = findViewById(R.id.channelList)
        statusText = findViewById(R.id.status)
        playerView = findViewById(R.id.playerView)
        overlay = findViewById(R.id.overlay)
        loading = findViewById(R.id.loading)

        playlistButton.setOnClickListener { showPlaylistDialog() }
        setUpTab(tabLive, Kind.LIVE)
        setUpTab(tabVod, Kind.VOD)
        setUpSearch()

        playerView.useController = false
        playerView.setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
        playerView.controllerShowTimeoutMs = 4_000
        playerView.setShowNextButton(false)
        playerView.setShowPreviousButton(false)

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
            showContent(emptyList())
            setBaseStatus(getString(R.string.no_playlist))
            playlistButton.text = getString(R.string.playlist_add)
            playlistButton.requestFocus()
            showPlaylistDialog()
            return
        }
        val label = labelFor(url)
        loading.visibility = View.VISIBLE
        setBaseStatus(getString(R.string.loading_from, label))
        playlistButton.text = getString(R.string.playlist_button, label)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { fetchChannels(url) }
            loading.visibility = View.GONE
            val channels = result.channels
            showContent(channels)
            if (channels.isEmpty()) {
                setBaseStatus(
                    getString(
                        R.string.load_failed_from, label,
                        result.error ?: getString(R.string.error_unknown),
                    ),
                )
                playlistButton.requestFocus()
                return@launch
            }
            val live = sections[Kind.LIVE]?.firstOrNull()?.channels?.size ?: 0
            val vod = sections[Kind.VOD]?.firstOrNull()?.channels?.size ?: 0
            setBaseStatus(
                getString(
                    if (result.fromCache) R.string.status_cached else R.string.status_live,
                    label, live, vod,
                ),
            )
            groupList.post { groupList.getChildAt(0)?.requestFocus() }
        }
    }

    /** Splits the playlist into Live TV and VOD, each with its own groups. */
    private fun showContent(channels: List<Channel>) {
        clearSearch()
        allChannels = channels
        val (vod, live) = channels.partition { it.kind == Kind.VOD }
        sections = mapOf(
            Kind.LIVE to buildGroups(live, getString(R.string.all_live)),
            Kind.VOD to buildGroups(vod, getString(R.string.all_vod)),
        )
        tabLive.text = getString(R.string.tab_live_count, live.size)
        tabVod.text = getString(R.string.tab_vod_count, vod.size)
        selectSection(if (live.isEmpty() && vod.isNotEmpty()) Kind.VOD else Kind.LIVE)
    }

    private fun buildGroups(list: List<Channel>, allLabel: String): List<Group> {
        if (list.isEmpty()) return emptyList()
        val byGroup = list.groupBy { it.group } // keeps playlist order
        return listOf(Group(allLabel, list)) + byGroup.map { (name, items) -> Group(name, items) }
    }

    private fun setUpTab(tab: TextView, kind: Kind) {
        tab.setOnClickListener { selectSection(kind) }
        // TV remote: moving onto a tab switches to it, like the group rows
        tab.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus && currentKind != kind) selectSection(kind)
        }
    }

    private fun selectSection(kind: Kind) {
        clearSearch()
        currentKind = kind
        tabLive.isActivated = kind == Kind.LIVE
        tabVod.isActivated = kind == Kind.VOD
        groups = sections[kind].orEmpty()
        groupAdapter.items = groups
        displayGroup(0)
    }

    private fun onGroupSelected(index: Int) {
        clearSearch()
        displayGroup(index)
    }

    private fun displayGroup(index: Int) {
        channelAdapter.submit(groups.getOrNull(index)?.channels.orEmpty())
        channelList.scrollToPosition(0)
    }

    private fun setBaseStatus(text: CharSequence) {
        baseStatus = text
        statusText.text = text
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

    // ---------------------------------------------------------------- search

    private fun setUpSearch() {
        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!suppressSearch) onQueryChanged(s?.toString().orEmpty())
            }
        })
        searchBox.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                hideKeyboard()
                if (channelAdapter.itemCount > 0) {
                    channelList.scrollToPosition(0)
                    channelList.post {
                        channelList.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                    }
                }
                true
            } else {
                false
            }
        }
    }

    /** Runs on every keystroke: debounced, off the UI thread, and cancelled when a newer key arrives. */
    private fun onQueryChanged(query: String) {
        searchJob?.cancel()
        if (query.isBlank()) {
            statusText.text = baseStatus
            displayGroup(groupAdapter.selected)
            return
        }
        searchJob = lifecycleScope.launch {
            delay(SEARCH_DEBOUNCE_MS)
            val all = allChannels
            val results = withContext(Dispatchers.Default) {
                SearchIndex.search(all, query) { ensureActive() }
            }
            channelAdapter.submit(results, showKind = true)
            channelList.scrollToPosition(0)
            statusText.text = getString(R.string.search_results, results.size, query.trim())
        }
    }

    /** Leaves search mode without triggering another search. */
    private fun clearSearch() {
        searchJob?.cancel()
        if (searchBox.text.isNullOrEmpty()) return
        suppressSearch = true
        searchBox.text.clear()
        suppressSearch = false
        statusText.text = baseStatus
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(searchBox.windowToken, 0)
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
        saveResumePosition() // when switching away from a movie
        playingIndex = index
        current = ch
        retriedAsHls = false
        val p = player ?: buildPlayer().also {
            player = it
            playerView.player = it
        }
        val item = mediaItemFor(ch, forceHls = false)
        val isVod = ch.kind == Kind.VOD
        val resumeAt = if (isVod) resumePrefs.getLong(resumeKey(ch), 0L) else 0L
        if (resumeAt > 0) p.setMediaItem(item, resumeAt) else p.setMediaItem(item)
        p.prepare()
        p.playWhenReady = true

        // VOD gets the full on-screen controls (seek bar, rewind, forward, pause);
        // live TV stays clean so ▲ ▼ can change channel.
        playerView.useController = isVod
        browseView.visibility = View.GONE
        playerView.visibility = View.VISIBLE
        playerView.requestFocus()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (isVod) {
            playerView.showController()
            showOverlay(
                if (resumeAt > 0) getString(R.string.resuming, ch.name, formatTime(resumeAt))
                else ch.name,
            )
        } else {
            showOverlay("${index + 1}  ${ch.name}\n${ch.group}")
        }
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
            .setSeekBackIncrementMs(SEEK_STEP_MS)
            .setSeekForwardIncrementMs(SEEK_STEP_MS)
            .build()
            .also { it.addListener(playerListener) }
    }

    private fun mediaItemFor(ch: Channel, forceHls: Boolean): MediaItem {
        val path = Uri.parse(ch.url).path.orEmpty().lowercase()
        val mime = when {
            forceHls || path.endsWith(".m3u8") || path.endsWith(".m3u") -> MimeTypes.APPLICATION_M3U8
            path.endsWith(".mpd") -> MimeTypes.APPLICATION_MPD
            else -> null // let ExoPlayer detect (.ts, .mp4, .mkv, rtsp://, ...)
        }
        return MediaItem.Builder().setUri(ch.url).apply { mime?.let { setMimeType(it) } }.build()
    }

    private val playerListener = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            val p = player ?: return
            val ch = current ?: return
            when {
                // Live stream fell too far behind: jump back to the live edge
                error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> {
                    p.seekToDefaultPosition()
                    p.prepare()
                }
                // Many live IPTV URLs are HLS without a .m3u8 extension: try once as HLS
                ch.kind == Kind.LIVE && !retriedAsHls &&
                    p.currentMediaItem?.localConfiguration?.mimeType == null -> {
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

    /** Channel up / down while watching live TV; skips VOD and YouTube/Twitch entries. */
    private fun zap(step: Int) {
        if (playingList.isEmpty()) return
        var i = playingIndex
        repeat(playingList.size) {
            i = (i + step + playingList.size) % playingList.size
            val c = playingList[i]
            if (!c.isExternal && c.kind == Kind.LIVE) {
                play(i)
                return
            }
        }
    }

    private fun stopPlayback() {
        saveResumePosition()
        player?.stop()
        current = null
        playerView.hideController()
        playerView.useController = false
        playerView.visibility = View.GONE
        overlay.visibility = View.GONE
        browseView.visibility = View.VISIBLE
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        focusChannelRow()
    }

    // ---------------------------------------------------------------- resume (VOD)

    private fun resumeKey(ch: Channel) = Integer.toHexString(ch.url.hashCode())

    /** Remembers where a movie was stopped; forgets it once (nearly) finished. */
    private fun saveResumePosition() {
        val ch = current ?: return
        val p = player ?: return
        if (ch.kind != Kind.VOD) return
        val duration = p.duration
        if (duration == C.TIME_UNSET || duration <= 0) return
        val position = p.currentPosition
        val edit = resumePrefs.edit()
        if (position > 30_000 && position < duration - 60_000) {
            edit.putLong(resumeKey(ch), position)
        } else {
            edit.remove(resumeKey(ch))
        }
        edit.apply()
    }

    private fun formatTime(ms: Long): String {
        val total = ms / 1000
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    // ---------------------------------------------------------------- misc UI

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
        if (isPlaying) {
            val handled = if (currentIsVod) handleVodKey(event) else handleLiveKey(event)
            return handled || super.dispatchKeyEvent(event)
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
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

    /** Live TV: ▲ ▼ change channel, OK pauses, Back returns to the list. */
    private fun handleLiveKey(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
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
                    val state = if (player?.playWhenReady == true) "▶" else "❚❚"
                    showOverlay("$state  ${playingIndex + 1}  ${current?.name.orEmpty()}")
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> return true
        }
        return false
    }

    /**
     * VOD, YouTube-style: ◀ ▶ jump back / forward 10 s (hold to keep seeking),
     * OK pauses / plays, ▲ ▼ move into the on-screen controls (seek bar, buttons),
     * Back hides the controls first, then returns to the list.
     */
    private fun handleVodKey(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        val controlsVisible = playerView.isControllerFullyVisible
        // Focus sits on the video itself rather than on a button inside the controls
        val onVideo = !controlsVisible || !isInsideControls(currentFocus)
        when (event.keyCode) {
            KeyEvent.KEYCODE_BACK -> {
                if (event.action == KeyEvent.ACTION_UP) {
                    if (controlsVisible) {
                        playerView.hideController()
                        playerView.requestFocus()
                    } else {
                        stopPlayback()
                    }
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (!onVideo) return false // let the seek bar / buttons handle it
                if (down) {
                    val p = player
                    if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) p?.seekBack() else p?.seekForward()
                    playerView.showController()
                    playerView.requestFocus()
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (!onVideo) return false // press the focused on-screen button
                if (down && event.repeatCount == 0) {
                    player?.let { it.playWhenReady = !it.playWhenReady }
                    playerView.showController()
                    playerView.requestFocus()
                }
                return true
            }
        }
        // ▲ ▼, media keys (play/pause, rewind, fast-forward): handled by the player controls
        return false
    }

    private fun isInsideControls(view: View?): Boolean {
        var v: View? = view ?: return false
        if (v === playerView) return false
        while (v != null) {
            if (v === playerView) return true
            v = v.parent as? ViewGroup
        }
        return false
    }

    override fun onStop() {
        super.onStop()
        if (isPlaying) stopPlayback()
        player?.release()
        player = null
        playerView.player = null
    }
}
