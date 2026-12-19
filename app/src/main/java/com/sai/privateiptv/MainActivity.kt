package com.sai.privateiptv

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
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
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import androidx.media3.ui.TimeBar
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import coil.load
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
        private const val USER_AGENT = App.BROWSER_USER_AGENT
        /** Some IPTV servers only answer media-player user agents. */
        private const val PLAYER_USER_AGENT = "VLC/3.0.20 LibVLC/3.0.20"
        private const val PREFS = "settings"
        private const val KEY_PLAYLIST_URL = "playlist_url"
        private const val SEEK_STEP_MS = 10_000L
        private const val SEARCH_DEBOUNCE_MS = 150L
        private const val PREVIEW_SEEK_INTERVAL_MS = 400L
        private const val RECENT_LIMIT = 40
        /** The saved copy is refreshed in the background once it is older than this. */
        private const val REFRESH_AFTER_MS = 24L * 60 * 60 * 1000
    }

    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }
    private val history by lazy { WatchHistory(this) }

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
    private lateinit var statusText: TextView
    private lateinit var hintText: TextView
    private lateinit var emptyText: TextView
    private lateinit var liveContainer: View
    private lateinit var groupList: RecyclerView
    private lateinit var channelList: RecyclerView
    private lateinit var vodContainer: View
    private lateinit var heroPoster: ImageView
    private lateinit var heroTitle: TextView
    private lateinit var heroMeta: TextView
    private lateinit var heroHint: TextView
    private lateinit var railList: RecyclerView
    private lateinit var resultsList: RecyclerView
    private lateinit var playerView: PlayerView

    // Series page
    private lateinit var seriesContainer: View
    private lateinit var seriesPoster: ImageView
    private lateinit var seriesTitle: TextView
    private lateinit var seriesMeta: TextView
    private lateinit var seriesPlay: TextView
    private lateinit var seriesPlayDetail: TextView
    private lateinit var seasonList: RecyclerView
    private lateinit var episodeList: RecyclerView
    private var openSeries: VodItem.Series? = null
    private var openEpisodes: List<Episode> = emptyList()
    private var openSeasons: List<Int> = emptyList()
    private var seriesReturnFocus: View? = null
    private var watchedFromSeriesPage = false
    private lateinit var overlay: TextView
    private lateinit var loading: ProgressBar

    // Seek preview (VOD)
    private lateinit var seekOverlay: View
    private lateinit var seekBadge: TextView
    private lateinit var seekTitle: TextView
    private lateinit var seekBar: ProgressBar
    private lateinit var seekTime: TextView
    private lateinit var seekDuration: TextView
    private lateinit var seekTimes: View
    private lateinit var previewTrack: View
    private lateinit var previewColumn: View
    private lateinit var previewBox: View
    private lateinit var previewVideo: TextureView
    private lateinit var previewStatus: TextView
    private lateinit var previewTime: TextView
    private lateinit var previewPlayer: PreviewPlayer
    /** Touch / mouse seeking: only a small badge top-left; the player's own controls stay up. */
    private var touchSeek = false
    private var scrubbing = false
    private var scrubBase = 0L
    private var scrubTarget = 0L
    private var scrubWasPlaying = false
    private var dragging = false // finger / mouse on the player's progress bar
    private val commitScrub = Runnable { finishScrub(commit = true) }
    private val previewSeek = Runnable { doPreviewSeek() }
    private var previewShownAt = -1L
    private var lastPreviewSeekAt = 0L

    // Playlist content
    private var allChannels: List<Channel> = emptyList()
    private var liveChannels: List<Channel> = emptyList()
    private var liveByKey: Map<String, Channel> = emptyMap()
    private var catalog: VodLibrary.Catalog? = null
    private var currentKind = Kind.LIVE
    private var groups: List<Group> = emptyList()
    private var baseStatus: CharSequence = ""

    // Background playlist update
    private var refreshJob: Job? = null
    private var refreshNote: String? = null

    // Search
    private var searchJob: Job? = null
    private var suppressSearch = false

    // Playback
    private var player: ExoPlayer? = null
    private var playingList: List<Channel> = emptyList()
    private var playingIndex = -1
    private var current: Channel? = null
    private var autoNext = false
    private var retriedAsHls = false
    private var retriedVod = false

    private val groupAdapter = GroupAdapter(onSelected = ::onGroupSelected)
    private val channelAdapter: ChannelAdapter = ChannelAdapter(onClick = { playFrom(channelListItems(), it) })
    private val resultsAdapter = ChannelAdapter(
        onClick = ::onResultClicked,
        // A series appears once in search, under its own name
        titleOf = { ch -> seriesNameOf(ch) ?: ch.name },
        tagOf = { ch -> if (seriesNameOf(ch) != null) getString(R.string.tag_series) else null },
    )
    private val railAdapter = RailAdapter(
        progressOf = ::progressOf,
        subtitleOf = ::subtitleOf,
        onFocused = ::showHero,
        onClick = ::onVodItemClicked,
    )
    private val seasonAdapter = SeasonAdapter(onSelected = ::showSeason)
    private val episodeAdapter = EpisodeAdapter(describe = ::describeEpisode, onClick = ::onEpisodeClicked)
    private val hideOverlay = Runnable { overlay.visibility = View.GONE }

    private val isPlaying get() = playerView.visibility == View.VISIBLE
    private val currentIsVod get() = current?.kind == Kind.VOD
    private val isSearching get() = !searchBox.text.isNullOrBlank()

    private fun channelListItems(): List<Channel> = channelAdapter.items

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        CrashLog.takeReport(this)?.let { report ->
            AlertDialog.Builder(this)
                .setTitle(R.string.crash_title)
                .setMessage(getString(R.string.crash_message, report))
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }

        browseView = findViewById(R.id.browse)
        playlistButton = findViewById(R.id.playlistButton)
        tabLive = findViewById(R.id.tabLive)
        tabVod = findViewById(R.id.tabVod)
        searchBox = findViewById(R.id.searchBox)
        statusText = findViewById(R.id.status)
        hintText = findViewById(R.id.hint)
        emptyText = findViewById(R.id.emptyText)
        liveContainer = findViewById(R.id.liveContainer)
        groupList = findViewById(R.id.groupList)
        channelList = findViewById(R.id.channelList)
        vodContainer = findViewById(R.id.vodContainer)
        heroPoster = findViewById(R.id.heroPoster)
        heroTitle = findViewById(R.id.heroTitle)
        heroMeta = findViewById(R.id.heroMeta)
        heroHint = findViewById(R.id.heroHint)
        railList = findViewById(R.id.railList)
        resultsList = findViewById(R.id.resultsList)
        playerView = findViewById(R.id.playerView)
        seriesContainer = findViewById(R.id.seriesContainer)
        seriesPoster = findViewById(R.id.seriesPoster)
        seriesTitle = findViewById(R.id.seriesTitle)
        seriesMeta = findViewById(R.id.seriesMeta)
        seriesPlay = findViewById(R.id.seriesPlay)
        seriesPlayDetail = findViewById(R.id.seriesPlayDetail)
        seasonList = findViewById(R.id.seasonList)
        episodeList = findViewById(R.id.episodeList)
        seriesPlay.setOnClickListener { playSeriesEpisode(nextIndex(openEpisodes)) }
        overlay = findViewById(R.id.overlay)
        loading = findViewById(R.id.loading)
        seekOverlay = findViewById(R.id.seekOverlay)
        seekBadge = findViewById(R.id.seekBadge)
        seekTitle = findViewById(R.id.seekTitle)
        seekBar = findViewById(R.id.seekBar)
        seekTime = findViewById(R.id.seekTime)
        seekDuration = findViewById(R.id.seekDuration)
        seekTimes = findViewById(R.id.seekTimes)
        previewTrack = findViewById(R.id.previewTrack)
        previewColumn = findViewById(R.id.previewColumn)
        previewBox = findViewById(R.id.previewBox)
        previewVideo = findViewById(R.id.previewVideo)
        previewStatus = findViewById(R.id.previewStatus)
        previewTime = findViewById(R.id.previewTime)
        previewPlayer = PreviewPlayer(
            context = this,
            surface = previewVideo,
            userAgent = USER_AGENT,
            listener = object : PreviewPlayer.Listener {
                override fun onPreviewFrame() = this@MainActivity.onPreviewFrame()
                override fun onPreviewFailed() = this@MainActivity.onPreviewFailed()
            },
        )


        playlistButton.setOnClickListener { showPlaylistDialog() }
        tabLive.setOnClickListener { selectSection(Kind.LIVE) }
        tabVod.setOnClickListener { selectSection(Kind.VOD) }
        setUpSearch()

        playerView.useController = false
        playerView.setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
        playerView.controllerShowTimeoutMs = 4_000
        playerView.setShowNextButton(false)
        playerView.setShowPreviousButton(false)
        hookControllerSeeking()

        setUpList(groupList, groupAdapter)
        setUpList(channelList, channelAdapter)
        setUpList(resultsList, resultsAdapter)
        setUpList(railList, railAdapter)
        setUpList(episodeList, episodeAdapter)
        seasonList.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        seasonList.adapter = seasonAdapter
        (seasonList.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        railList.setItemViewCacheSize(4)

        loadPlaylist()
    }

    private fun setUpList(list: RecyclerView, adapter: RecyclerView.Adapter<*>) {
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        // Change animations swap the row view and would steal D-pad focus
        (list.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
    }

    // ---------------------------------------------------------------- playlist

    /**
     * Opens the playlist as fast as possible:
     *  1. still in memory (the app was only in the background): instant;
     *  2. the ready-to-use copy saved on this device: a few seconds, no download;
     *  3. otherwise (first time, Refresh now, or the copy is damaged): download and save.
     * A copy older than a day is refreshed in the background; the update is used the
     * next time the app opens, so the screen never resets while browsing.
     */
    private fun loadPlaylist(forceRefresh: Boolean = false) {
        val url = playlistUrl
        if (url == null) {
            // First launch (or link cleared): nothing to load until the user adds a link
            showContent(emptyList(), null)
            setBaseStatus(getString(R.string.no_playlist))
            playlistButton.text = getString(R.string.playlist_add)
            playlistButton.requestFocus()
            showPlaylistDialog()
            return
        }
        val label = labelFor(url)
        playlistButton.text = getString(R.string.playlist_button, label)
        refreshJob?.cancel()
        refreshNote = null
        lifecycleScope.launch {
            val inMemory = PlaylistStore.data?.takeIf { it.url == url && !forceRefresh }
            if (inMemory != null) {
                present(inMemory, label)
                refreshInBackgroundIfOld(url, label, inMemory.savedAt)
                return@launch
            }
            if (forceRefresh) releaseContent() // free memory before reading the new list
            loading.visibility = View.VISIBLE
            setBaseStatus(getString(R.string.loading_from, label))
            var snap = if (forceRefresh) null else withContext(Dispatchers.IO) { readSnapshot(url) }
            var error: String? = null
            if (snap == null) {
                error = withContext(Dispatchers.IO) { downloadAndSave(url, label, quiet = false) }
                // After a failed download an older saved copy (if any) is still better than nothing
                snap = withContext(Dispatchers.IO) { readSnapshot(url) }
            }
            if (snap == null) {
                loading.visibility = View.GONE
                showContent(emptyList(), null)
                setBaseStatus(
                    getString(R.string.load_failed_from, label, error ?: getString(R.string.error_unknown)),
                )
                playlistButton.requestFocus()
                return@launch
            }
            if (error != null) refreshNote = getString(R.string.update_failed, error)
            val data = PlaylistData(url, snap.channels, null, snap.savedAt)
            PlaylistStore.data = data
            present(data, label)
            if (error == null) refreshInBackgroundIfOld(url, label, snap.savedAt)
        }
    }

    /** Shows the lists right away; the VOD screen follows once it has been prepared. */
    private suspend fun present(data: PlaylistData, label: String) {
        loading.visibility = View.GONE
        showContent(data.channels, data.catalog)
        updateLoadedStatus(label, data)
        focusSectionContent()
        if (data.catalog != null) return
        val latestTitle = getString(R.string.rail_latest)
        val latestSeriesTitle = getString(R.string.rail_latest_series)
        val cat = withContext(Dispatchers.Default) {
            try {
                VodLibrary.buildCatalog(data.channels.filter { it.kind == Kind.VOD }, latestTitle, latestSeriesTitle)
            } catch (e: OutOfMemoryError) {
                null // Live TV and search keep working even if the VOD screen can't be built
            }
        }
        data.catalog = cat
        if (cat == null || allChannels !== data.channels) return
        catalog = cat
        tabVod.text = getString(R.string.tab_vod_count, cat.movieCount + cat.seriesCount)
        if (currentKind == Kind.VOD) refreshVodHome()
        updateVisibility()
        updateLoadedStatus(label, data)
    }

    private fun updateLoadedStatus(label: String, data: PlaylistData) {
        val cat = data.catalog
        val counts = if (cat != null) {
            getString(R.string.status_live, label, liveChannels.size, cat.movieCount, cat.seriesCount)
        } else {
            getString(R.string.status_live_only, label, liveChannels.size)
        }
        val age = getString(R.string.updated_ago, formatAge(System.currentTimeMillis() - data.savedAt))
        setBaseStatus(listOfNotNull(counts, age, refreshNote).joinToString("  ·  "))
    }

    private fun formatAge(ms: Long): String {
        val min = ms / 60_000
        return when {
            min < 1 -> getString(R.string.age_now)
            min < 60 -> getString(R.string.age_min, min.toInt())
            min < 48 * 60 -> getString(R.string.age_hours, (min / 60).toInt())
            else -> getString(R.string.age_days, (min / (24 * 60)).toInt())
        }
    }

    /** Daily update in the background, without touching what is on screen. */
    private fun refreshInBackgroundIfOld(url: String, label: String, savedAt: Long) {
        if (System.currentTimeMillis() - savedAt < REFRESH_AFTER_MS) return
        if (refreshJob?.isActive == true) return
        refreshJob = lifecycleScope.launch {
            refreshNote = getString(R.string.updating_background)
            PlaylistStore.data?.let { updateLoadedStatus(label, it) }
            val error = withContext(Dispatchers.IO) { downloadAndSave(url, label, quiet = true) }
            refreshNote = if (error == null) {
                // The new copy is used on the next launch; this session keeps its lists
                PlaylistStore.data = null
                getString(R.string.update_ready)
            } else {
                getString(R.string.update_failed, error)
            }
            val shown = allChannels
            if (shown.isNotEmpty()) {
                updateLoadedStatus(label, PlaylistData(url, shown, catalog, savedAt))
            }
        }
    }

    /** Drops the current lists (before reading a new playlist), so two never sit in memory. */
    private fun releaseContent() {
        PlaylistStore.data = null
        playingList = emptyList()
        resultsAdapter.submit(emptyList())
        showContent(emptyList(), null)
        System.gc()
    }

    private fun snapshotFile(url: String) = File(filesDir, "playlist_${watchKey(url)}.snapshot")

    /** v0.11 kept the raw playlist text; it is converted once and then removed. */
    private fun legacyCopy(url: String) = File(filesDir, "playlist_${watchKey(url)}.m3u")

    private fun readSnapshot(url: String): PlaylistSnapshot.Contents? =
        try {
            PlaylistSnapshot.read(snapshotFile(url)) { n ->
                showProgress(getString(R.string.progress_open, n))
            }
        } catch (e: OutOfMemoryError) {
            null
        }

    private fun showContent(channels: List<Channel>, cat: VodLibrary.Catalog?) {
        clearSearch()
        allChannels = channels
        liveChannels = channels.filter { it.kind == Kind.LIVE }
        liveByKey = liveChannels.associateBy { watchKey(it.url) }
        catalog = cat
        val vodTitles = (cat?.movieCount ?: 0) + (cat?.seriesCount ?: 0)
        tabLive.text = getString(R.string.tab_live_count, liveChannels.size)
        tabVod.text = getString(R.string.tab_vod_count, vodTitles)
        selectSection(if (liveChannels.isEmpty() && vodTitles > 0) Kind.VOD else Kind.LIVE)
    }

    private fun selectSection(kind: Kind) {
        clearSearch()
        currentKind = kind
        tabLive.isActivated = kind == Kind.LIVE
        tabVod.isActivated = kind == Kind.VOD
        if (kind == Kind.LIVE) {
            groups = buildLiveGroups()
            groupAdapter.items = groups
            displayGroup(0)
        } else {
            refreshVodHome()
        }
        updateVisibility()
    }

    /** "Recently watched" (if any), "All live channels", then the playlist's own groups. */
    private fun buildLiveGroups(): List<Group> {
        if (liveChannels.isEmpty()) return emptyList()
        val recent = history.entries().mapNotNull { liveByKey[it.key] }.take(RECENT_LIMIT)
        val result = ArrayList<Group>()
        if (recent.isNotEmpty()) result.add(Group(getString(R.string.recently_watched), recent))
        result.add(Group(getString(R.string.all_live), liveChannels))
        liveChannels.groupBy { it.group }.forEach { (name, items) -> result.add(Group(name, items)) }
        return result
    }

    private fun onGroupSelected(index: Int) {
        clearSearch()
        displayGroup(index)
    }

    private fun displayGroup(index: Int) {
        channelAdapter.submit(groups.getOrNull(index)?.channels.orEmpty())
        channelList.scrollToPosition(0)
    }

    /** Shows the live lists, the VOD home or search results, whichever is current. */
    private fun updateVisibility() {
        val searching = isSearching
        val live = !searching && currentKind == Kind.LIVE
        val vod = !searching && currentKind == Kind.VOD
        resultsList.visibility = if (searching) View.VISIBLE else View.GONE
        liveContainer.visibility = if (live) View.VISIBLE else View.GONE
        vodContainer.visibility = if (vod) View.VISIBLE else View.GONE
        val empty = when {
            searching -> null
            live && liveChannels.isEmpty() && allChannels.isNotEmpty() -> getString(R.string.empty_live)
            vod && railAdapter.rails.isEmpty() && allChannels.isNotEmpty() -> getString(R.string.empty_vod)
            else -> null
        }
        emptyText.text = empty
        emptyText.visibility = if (empty != null) View.VISIBLE else View.GONE
        hintText.text = getString(if (currentKind == Kind.VOD) R.string.hint_vod else R.string.hint)
    }

    private fun focusSectionContent() {
        if (currentKind == Kind.VOD) focusFirstCard()
        else groupList.post { groupList.getChildAt(0)?.requestFocus() }
    }

    /** e.g. "v0.8-prototype", shown on the status line so it's clear which build is installed. */
    private val versionLabel: String by lazy {
        val name = try {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (_: Exception) {
            null
        }
        if (name != null) getString(R.string.version_label, name) else ""
    }

    private fun setBaseStatus(text: CharSequence) {
        baseStatus = if (versionLabel.isEmpty()) text else "$text  ·  $versionLabel"
        if (!isSearching) statusText.text = baseStatus
    }

    /**
     * Downloads the playlist to a file (trying a browser, then a media-player user agent)
     * and turns it, entry by entry, into the saved copy; the whole list is never in memory
     * here. The previous copy is replaced only when this succeeds.
     * Returns null on success, or a short reason.
     */
    private fun downloadAndSave(url: String, label: String, quiet: Boolean): String? {
        val fresh = File(filesDir, "playlist_${watchKey(url)}.download")
        var error: String? = null
        for (agent in listOf(USER_AGENT, PLAYER_USER_AGENT)) {
            try {
                download(url, agent, fresh) { bytes ->
                    if (!quiet) showProgress(getString(R.string.progress_download, label, bytes / (1024 * 1024)))
                }
                if (saveFromM3u(fresh, url, quiet) > 0) {
                    legacyCopy(url).delete()
                    return null
                }
                error = getString(R.string.error_not_playlist)
            } catch (e: HttpError) {
                error = "HTTP ${e.code}"
            } catch (e: OutOfMemoryError) {
                error = getString(R.string.error_memory)
                break
            } catch (e: Exception) {
                error = e.javaClass.simpleName
            } finally {
                fresh.delete()
            }
        }
        // Offline on the first run of this version: reuse the playlist text v0.11 kept
        val legacy = legacyCopy(url)
        if (legacy.exists() && !snapshotFile(url).exists()) {
            try {
                if (saveFromM3u(legacy, url, quiet) > 0) legacy.delete()
            } catch (_: Exception) {
            }
        }
        return error
    }

    /** M3U text file -> saved copy, streaming. Returns the number of entries saved. */
    private fun saveFromM3u(m3u: File, url: String, quiet: Boolean): Int {
        PlaylistSnapshot.Writer(snapshotFile(url)).use { writer ->
            m3u.bufferedReader().useLines { lines ->
                M3uParser.forEachEntry(lines) { c ->
                    writer.add(c)
                    if (!quiet && writer.count % 5_000 == 0) {
                        showProgress(getString(R.string.progress_parse, writer.count))
                    }
                }
            }
            if (writer.count > 0) writer.commit()
            return writer.count
        }
    }

    /** Loading status from a background thread. */
    private fun showProgress(text: String) {
        runOnUiThread { if (!isSearching) statusText.text = text }
    }

    private class HttpError(val code: Int) : Exception()

    /** GET to a file, with manual redirects so http <-> https hops are followed too. */
    private fun download(startUrl: String, agent: String, dest: File, onProgress: (Long) -> Unit) {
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
                conn.inputStream.use { input ->
                    dest.outputStream().buffered().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var total = 0L
                        var reported = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            total += n
                            if (total - reported >= 2L * 1024 * 1024) {
                                reported = total
                                onProgress(total)
                            }
                        }
                    }
                }
                return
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
                    loadPlaylist(forceRefresh = true)
                } else {
                    Toast.makeText(this, R.string.playlist_invalid, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .apply {
                if (playlistUrl != null) {
                    setNeutralButton(R.string.playlist_refresh) { _, _ -> loadPlaylist(forceRefresh = true) }
                }
            }
            .show()
        input.requestFocus()
    }

    // ---------------------------------------------------------------- VOD home

    /** Rebuilds the rows; "Continue watching" and "Recently watched" come from watch history. */
    private fun refreshVodHome() {
        val cat = catalog
        if (cat == null) {
            railAdapter.submit(emptyList())
            return
        }
        val entries = history.entries()
        // Continue watching: a movie stopped partway, or a series with an episode in progress
        // or a next episode after the last one finished (one card per series).
        // Watched: the rest. A title is never in both.
        val continueItems = ArrayList<VodItem>()
        val watchedItems = ArrayList<VodItem>()
        val seen = HashSet<String>()
        for (e in entries) {
            if (continueItems.size >= RECENT_LIMIT && watchedItems.size >= RECENT_LIMIT) break
            val ch = cat.byKey[e.key] ?: continue
            val info = VodLibrary.episodeInfo(ch.name)
            if (info != null) {
                val key = VodLibrary.seriesKey(info.series)
                if (!seen.add("s:$key")) continue
                val series = cat.seriesByKey[key] ?: continue
                val eps = episodesOf(series)
                val (i, last) = lastWatched(eps) ?: continue
                val goesOn = !last.finished || i < eps.lastIndex
                (if (goesOn) continueItems else watchedItems).let { if (it.size < RECENT_LIMIT) it.add(series) }
            } else {
                if (!seen.add("m:${ch.nameKey}")) continue
                (if (e.inProgress) continueItems else watchedItems)
                    .let { if (it.size < RECENT_LIMIT) it.add(VodItem.Movie(ch)) }
            }
        }
        val rails = ArrayList<Rail>()
        if (continueItems.isNotEmpty()) rails.add(Rail(getString(R.string.rail_continue), continueItems))
        if (watchedItems.isNotEmpty()) rails.add(Rail(getString(R.string.rail_watched), watchedItems))
        cat.latest?.let { rails.add(it) }
        cat.latestSeries?.let { rails.add(it) }
        railAdapter.submit(rails)
        railList.scrollToPosition(0)
        showHero(rails.firstOrNull()?.items?.firstOrNull())
    }

    private fun focusFirstCard() {
        railList.post {
            val row = railList.findViewHolderForAdapterPosition(0) as? RailAdapter.VH ?: return@post
            row.list.post { row.list.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus() }
        }
    }

    /** Progress bar on a card: only for something partly watched. */
    private fun progressOf(item: VodItem): Float? = when (item) {
        is VodItem.Movie -> history.get(item.channel.url)?.takeIf { it.inProgress }?.progress
        is VodItem.Series -> lastWatched(episodesOf(item))?.second?.takeIf { it.inProgress }?.progress
    }

    /** The line under a card's title. */
    private fun subtitleOf(item: VodItem): String = when (item) {
        is VodItem.Movie -> {
            val e = history.get(item.channel.url)
            if (e?.inProgress == true) minutesLeft(e) else item.year?.toString() ?: genres(item.group)
        }
        is VodItem.Series -> {
            val eps = episodesOf(item)
            val last = lastWatched(eps)
            when {
                last == null -> getString(R.string.card_series_eps, eps.size)
                !last.second.finished ->
                    listOf(VodLibrary.episodeLabel(eps[last.first]), minutesLeft(last.second)).joinToString(" · ")
                last.first < eps.lastIndex -> getString(R.string.card_next, VodLibrary.episodeLabel(eps[last.first + 1]))
                else -> getString(R.string.ep_watched)
            }
        }
    }

    private fun minutesLeft(e: WatchHistory.Entry): String =
        getString(R.string.min_left, ((e.duration - e.position) / 60_000).coerceAtLeast(1).toInt())

    /** "Action, Drama" from "Action;Drama;TV Drama;Latest Movies". */
    private fun genres(group: String): String =
        group.split(';').map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("TV ") && !it.contains("latest", ignoreCase = true) }
            .distinct().joinToString(", ")

    /** The playlist lists each episode once per genre: keep one, preferring a copy that was watched. */
    private fun episodesOf(series: VodItem.Series): List<Episode> {
        val byNumber = LinkedHashMap<Long, Episode>()
        for (ep in series.episodes) {
            val k = ep.season.toLong() * 100_000 + ep.number
            val kept = byNumber[k]
            if (kept == null || (history.get(kept.channel.url) == null && history.get(ep.channel.url) != null)) {
                byNumber[k] = ep
            }
        }
        return ArrayList(byNumber.values)
    }

    /** Position (in [eps]) and history of the most recently watched episode. */
    private fun lastWatched(eps: List<Episode>): Pair<Int, WatchHistory.Entry>? {
        var best: Pair<Int, WatchHistory.Entry>? = null
        eps.forEachIndexed { i, ep ->
            val e = history.get(ep.channel.url) ?: return@forEachIndexed
            val b = best
            if (b == null || e.watchedAt > b.second.watchedAt) best = i to e
        }
        return best
    }

    /** Episode to offer: the one in progress, else the one after the last finished, else the first. */
    private fun nextIndex(eps: List<Episode>): Int {
        val (i, e) = lastWatched(eps) ?: return 0
        return when {
            !e.finished -> i
            i < eps.lastIndex -> i + 1
            else -> 0
        }
    }

    private fun seriesOf(ch: Channel): VodItem.Series? =
        VodLibrary.episodeInfo(ch.name)?.let { catalog?.seriesByKey?.get(VodLibrary.seriesKey(it.series)) }

    private fun seriesNameOf(ch: Channel): String? =
        if (ch.kind == Kind.VOD) VodLibrary.episodeInfo(ch.name)?.series else null

    private fun seasonLabel(season: Int): String =
        if (season >= 1900) season.toString() else getString(R.string.season_n, season)

    /** The info panel at the top of the VOD home, for the focused card. */
    private fun showHero(item: VodItem?) {
        if (item == null) {
            heroTitle.text = ""
            heroMeta.text = ""
            heroHint.text = ""
            heroPoster.setImageDrawable(null)
            return
        }
        heroTitle.text = item.title
        heroPoster.load(item.poster) { crossfade(true) }
        val parts = ArrayList<String>()
        when (item) {
            is VodItem.Movie -> {
                item.year?.let { parts.add(it.toString()) }
                genres(item.group).takeIf { it.isNotEmpty() }?.let { parts.add(it) }
                val e = history.get(item.channel.url)
                when {
                    e?.inProgress == true -> parts.add(
                        getString(R.string.hero_resume, formatTime(e.position), formatTime(e.duration)),
                    )
                    e?.finished == true -> parts.add(getString(R.string.hero_watched))
                }
                heroHint.text = getString(
                    if (e?.inProgress == true) R.string.hero_hint_resume else R.string.hero_hint_play,
                )
            }
            is VodItem.Series -> {
                val eps = episodesOf(item)
                item.year?.let { parts.add(it.toString()) }
                parts.add(seasonsText(eps.map { it.season }.distinct().size))
                parts.add(getString(R.string.series_episodes_n, eps.size))
                genres(item.group).takeIf { it.isNotEmpty() }?.let { parts.add(it) }
                heroHint.text = if (lastWatched(eps) != null) {
                    getString(R.string.hero_hint_next, VodLibrary.episodeLabel(eps[nextIndex(eps)]))
                } else {
                    getString(R.string.hero_hint_episodes)
                }
            }
        }
        heroMeta.text = parts.joinToString("  ·  ")
    }

    private fun seasonsText(n: Int): String =
        if (n == 1) getString(R.string.series_one_season) else getString(R.string.series_seasons, n)

    private fun onVodItemClicked(item: VodItem) {
        when (item) {
            is VodItem.Series -> openSeriesPage(item)
            is VodItem.Movie -> {
                // An episode (from history or search) opens its series page
                val series = seriesOf(item.channel)
                if (series != null) openSeriesPage(series) else playFrom(listOf(item.channel), 0)
            }
        }
    }

    // ---------------------------------------------------------------- series page

    private val isSeriesOpen get() = seriesContainer.visibility == View.VISIBLE

    private fun openSeriesPage(series: VodItem.Series) {
        if (!isSeriesOpen) {
            seriesReturnFocus = currentFocus
            watchedFromSeriesPage = false
        }
        openSeries = series
        hideKeyboard()
        seriesContainer.visibility = View.VISIBLE
        browseView.visibility = View.GONE
        bindSeriesPage(focusEpisode = null)
        seriesPlay.requestFocus()
    }

    /** Fills the page from watch history; [focusEpisode] opens that episode's season and focuses its row. */
    private fun bindSeriesPage(focusEpisode: Episode?) {
        val series = openSeries ?: return
        val eps = episodesOf(series)
        openEpisodes = eps
        openSeasons = eps.map { it.season }.distinct().sorted()
        seriesTitle.text = series.title
        seriesPoster.load(series.poster) { crossfade(true) }
        seriesMeta.text = listOfNotNull(
            series.year?.toString(),
            seasonsText(openSeasons.size),
            getString(R.string.series_episodes_n, eps.size),
            genres(series.group).ifEmpty { null },
        ).joinToString("  ·  ")

        val next = eps.getOrNull(nextIndex(eps))
        val last = lastWatched(eps)
        if (next != null) {
            val label = VodLibrary.episodeLabel(next)
            val e = history.get(next.channel.url)
            seriesPlay.text = when {
                e?.inProgress == true -> getString(R.string.play_resume, label)
                last != null && last.second.finished && last.first == eps.lastIndex ->
                    getString(R.string.play_again, label)
                else -> getString(R.string.play_episode, label)
            }
            seriesPlayDetail.text = if (e?.inProgress == true) minutesLeft(e) else ""
        }
        val seasonOf = (focusEpisode ?: next)?.season
        val seasonIndex = openSeasons.indexOf(seasonOf).coerceAtLeast(0)
        seasonAdapter.submit(openSeasons.map { seasonLabel(it) }, seasonIndex)
        seasonList.scrollToPosition(seasonIndex)
        showSeason(seasonIndex)
        if (focusEpisode != null) {
            val row = episodeAdapter.items.indexOfFirst {
                it.season == focusEpisode.season && it.number == focusEpisode.number
            }
            if (row >= 0) focusRow(episodeList, row)
        }
    }

    private fun showSeason(index: Int) {
        val season = openSeasons.getOrNull(index) ?: return
        episodeAdapter.submit(openEpisodes.filter { it.season == season })
        episodeList.scrollToPosition(0)
    }

    private fun describeEpisode(ep: Episode): EpisodeAdapter.Row {
        val e = history.get(ep.channel.url)
        val runtime = ep.channel.durationSec.takeIf { it > 0 }
            ?.let { getString(R.string.minutes, (it / 60).coerceAtLeast(1)) }
        val number = ep.label?.substringBeforeLast(' ') ?: ep.number.toString() // "14 Dec" / "3"
        val title = ep.label ?: VodLibrary.episodeTitleText(ep) ?: getString(R.string.episode_n, ep.number)
        val detail = when {
            e?.inProgress == true -> minutesLeft(e)
            e?.finished == true -> listOfNotNull(getString(R.string.ep_watched), runtime).joinToString("  ·  ")
            else -> runtime.orEmpty()
        }
        val progress = when {
            e?.inProgress == true -> e.progress
            e?.finished == true -> 1f
            else -> null
        }
        return EpisodeAdapter.Row(number, title, detail, progress, e?.finished == true)
    }

    private fun onEpisodeClicked(position: Int) {
        val ep = episodeAdapter.items.getOrNull(position) ?: return
        playSeriesEpisode(openEpisodes.indexOf(ep))
    }

    /** Plays within the series, rolling on to the next episode when one ends. */
    private fun playSeriesEpisode(index: Int) {
        if (index !in openEpisodes.indices) return
        watchedFromSeriesPage = true
        playFrom(openEpisodes.map { it.channel }, index, autoNext = true)
    }

    private fun closeSeriesPage() {
        seriesContainer.visibility = View.GONE
        browseView.visibility = View.VISIBLE
        openSeries = null
        val back = seriesReturnFocus
        seriesReturnFocus = null
        if (watchedFromSeriesPage && currentKind == Kind.VOD && !isSearching) {
            refreshVodHome() // the series now leads Continue watching
            focusFirstCard()
        } else if (back != null && back.isAttachedToWindow) {
            back.requestFocus()
        } else {
            focusSectionContent()
        }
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
                if (resultsAdapter.itemCount > 0) focusRow(resultsList, 0)
                true
            } else {
                false
            }
        }
    }

    /** Runs on every keystroke: debounced, off the UI thread, and cancelled when a newer key arrives. */
    private fun onQueryChanged(query: String) {
        searchJob?.cancel()
        updateVisibility()
        if (query.isBlank()) {
            statusText.text = baseStatus
            return
        }
        searchJob = lifecycleScope.launch {
            delay(SEARCH_DEBOUNCE_MS)
            val all = allChannels
            val results = withContext(Dispatchers.Default) {
                collapseResults(SearchIndex.search(all, query) { ensureActive() })
            }
            resultsAdapter.submit(results, showKind = true)
            resultsList.scrollToPosition(0)
            statusText.text = getString(R.string.search_results, results.size, query.trim())
        }
    }

    private fun onResultClicked(position: Int) {
        val ch = resultsAdapter.items.getOrNull(position) ?: return
        if (ch.kind == Kind.VOD) {
            // Play a movie on its own, or an episode within its series
            onVodItemClicked(VodItem.Movie(ch))
        } else {
            playFrom(resultsAdapter.items, position)
        }
    }

    /** One row per series and per movie title (the playlist repeats them once per genre). */
    private fun collapseResults(list: List<Channel>): List<Channel> {
        val seen = HashSet<String>()
        val out = ArrayList<Channel>(list.size)
        for (c in list) {
            if (c.kind == Kind.VOD) {
                val info = VodLibrary.episodeInfo(c.name)
                val key = if (info != null) "s:" + VodLibrary.seriesKey(info.series) else "m:" + c.nameKey
                if (!seen.add(key)) continue
            }
            out.add(c)
        }
        return out
    }

    /** Leaves search mode without triggering another search. */
    private fun clearSearch() {
        searchJob?.cancel()
        if (searchBox.text.isNullOrEmpty()) return
        suppressSearch = true
        searchBox.text.clear()
        suppressSearch = false
        statusText.text = baseStatus
        updateVisibility()
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(searchBox.windowToken, 0)
    }

    // ---------------------------------------------------------------- playback

    private fun playFrom(list: List<Channel>, index: Int, autoNext: Boolean = false) {
        playingList = list
        this.autoNext = autoNext
        play(index)
    }

    private fun play(index: Int) {
        val ch = playingList.getOrNull(index) ?: return
        if (ch.isExternal) {
            openExternally(ch)
            return
        }
        cancelScrub()
        saveProgress() // when switching away from something else
        playingIndex = index
        current = ch
        retriedAsHls = false
        retriedVod = false
        val p = player ?: buildPlayer().also {
            player = it
            playerView.player = it
        }
        val item = mediaItemFor(ch, forceHls = false)
        val isVod = ch.kind == Kind.VOD
        val previous = history.get(ch.url)
        val resumeAt = if (isVod && previous?.inProgress == true) previous.position else 0L
        // Mark as watched now, so it shows in "Recently watched" right away
        history.record(ch.url, previous?.position ?: 0L, previous?.duration ?: 0L)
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
        val title = if (isVod) VodLibrary.cardTitle(ch) else ch.name
        if (isVod) {
            playerView.showController()
            showOverlay(
                if (resumeAt > 0) getString(R.string.resuming, title, formatTime(resumeAt)) else title,
            )
        } else {
            showOverlay("${index + 1}  $title\n${ch.group}")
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
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState != Player.STATE_ENDED || !currentIsVod) return
            saveProgress()
            // Series: roll on to the next episode; movies: back to the home screen
            val next = playingIndex + 1
            if (autoNext && next < playingList.size) play(next) else stopPlayback()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) retriedVod = false // playing fine again: allow another retry later
        }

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
                // VOD dropped (e.g. provider closed the connection): retry once from the same spot
                ch.kind == Kind.VOD && !retriedVod -> {
                    retriedVod = true
                    p.prepare()
                    p.playWhenReady = true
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
        val wasVod = currentIsVod
        cancelScrub()
        previewPlayer.release()
        saveProgress()
        player?.stop()
        current = null
        playerView.hideController()
        playerView.useController = false
        playerView.visibility = View.GONE
        overlay.visibility = View.GONE
        browseView.visibility = if (isSeriesOpen) View.GONE else View.VISIBLE
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        restoreFocus(wasVod)
    }

    /** Back on the browse screen: refresh progress / history and land somewhere sensible. */
    private fun restoreFocus(wasVod: Boolean) {
        when {
            isSeriesOpen -> {
                // Back on the series page: updated progress, focus on the episode just watched
                val played = openEpisodes.getOrNull(playingIndex)
                bindSeriesPage(focusEpisode = played)
                if (played == null) seriesPlay.requestFocus()
            }
            isSearching && resultsAdapter.items === playingList -> focusRow(resultsList, playingIndex)
            isSearching -> focusRow(resultsList, 0)
            currentKind == Kind.VOD -> {
                refreshVodHome() // the title just watched is now first in Continue / Recently watched
                focusFirstCard()
            }
            !wasVod && channelAdapter.items === playingList -> focusRow(channelList, playingIndex)
        }
    }

    private fun focusRow(list: RecyclerView, index: Int) {
        val i = index.coerceAtLeast(0)
        list.scrollToPosition(i)
        list.post { list.findViewHolderForAdapterPosition(i)?.itemView?.requestFocus() }
    }

    /** Remembers how far a movie / episode got (for Continue watching and resume). */
    private fun saveProgress() {
        val ch = current ?: return
        val p = player ?: return
        if (ch.kind != Kind.VOD) return
        val duration = p.duration
        if (duration == C.TIME_UNSET || duration <= 0) return
        val position = if (p.playbackState == Player.STATE_ENDED) duration else p.currentPosition
        history.record(ch.url, position, duration)
    }

    private fun formatTime(ms: Long): String {
        val total = ms / 1000
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    // ---------------------------------------------------------------- misc UI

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
        // Back on the series page returns to where it was opened from
        if (event.keyCode == KeyEvent.KEYCODE_BACK && isSeriesOpen) {
            if (event.action == KeyEvent.ACTION_UP) closeSeriesPage()
            return true
        }
        // Back while searching clears the search instead of leaving the app
        if (event.keyCode == KeyEvent.KEYCODE_BACK && isSearching) {
            if (event.action == KeyEvent.ACTION_UP) {
                clearSearch()
                searchBox.requestFocus()
            }
            return true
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
        if (scrubbing) return handleScrubKey(event)
        val controlsVisible = playerView.isControllerFullyVisible
        // Focus sits on the video itself rather than on a button inside the controls
        val onVideo = !controlsVisible || !isInsideControls(currentFocus)
        when (event.keyCode) {
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (down) scrubBy(event.keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, event.repeatCount)
                return true
            }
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
                // Always seek with the preview, also when the on-screen controls have focus
                // (the player puts focus on its pause button / seek bar when they appear).
                // Only the small option buttons (settings, subtitles...) keep ◀ ▶ for moving between them.
                if (focusOnOptionButton()) return false
                if (down) scrubBy(event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT, event.repeatCount)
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

    // ---------------------------------------------------------------- seek preview (VOD)

    /** While seeking: ◀ ▶ keep adding, OK jumps now, Back cancels, ▲ ▼ jump now. */
    private fun handleScrubKey(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_VOLUME_MUTE -> return false // volume still works while seeking
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (down) {
                    val forward = event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ||
                        event.keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
                    scrubBy(forward, event.repeatCount)
                }
            }
            KeyEvent.KEYCODE_BACK -> if (event.action == KeyEvent.ACTION_UP) finishScrub(commit = false)
            else -> if (down) finishScrub(commit = true)
        }
        return true
    }

    /**
     * One press = 10 s. Holding speeds up: 30 s steps after ~1 s, 60 s steps after ~3 s.
     * The movie pauses; the preview box shows the picture at the target, drawn by a second
     * light player. Until that box has a picture (or if the provider refuses it), the paused
     * movie itself moves to the target instead, so there is always something to see.
     */
    private fun scrubBy(forward: Boolean, repeatCount: Int, fromTouch: Boolean = false) {
        val p = player ?: return
        val ch = current ?: return
        val duration = p.duration
        if (duration == C.TIME_UNSET || duration <= 0) {
            // Length not known yet: plain 10 s jump
            if (forward) p.seekForward() else p.seekBack()
            return
        }
        if (!scrubbing) {
            endDragPreview()
            scrubbing = true
            beginPreviewSeeking(p)
            if (fromTouch) {
                // Keep the player's buttons up so further taps keep adding
                playerView.showController()
            } else {
                playerView.hideController()
            }
            showSeekOverlay(ch, withOwnBar = !fromTouch)
        }
        val step = when {
            repeatCount >= 30 -> 60_000L
            repeatCount >= 10 -> 30_000L
            else -> SEEK_STEP_MS
        }
        scrubTarget = (scrubTarget + if (forward) step else -step).coerceIn(0L, (duration - 1_000).coerceAtLeast(0L))
        renderScrub(duration)
        updatePreview()
        seekOverlay.removeCallbacks(commitScrub)
        seekOverlay.postDelayed(commitScrub, 1_500)
    }

    private fun beginPreviewSeeking(p: ExoPlayer) {
        scrubBase = p.currentPosition
        scrubTarget = scrubBase
        previewShownAt = scrubBase // where the main picture is
        lastPreviewSeekAt = 0L
        scrubWasPlaying = p.playWhenReady
        p.playWhenReady = false
        // If the main picture has to move, nearest keyframe: far less to download and decode
        p.setSeekParameters(SeekParameters.CLOSEST_SYNC)
    }

    private fun endPreviewSeeking(p: ExoPlayer) {
        seekOverlay.removeCallbacks(previewSeek)
        p.setSeekParameters(SeekParameters.DEFAULT)
        previewPlayer.idle()
    }

    /** Box first; the main picture moves only while the box has no picture yet. */
    private fun updatePreview() {
        val ch = current ?: return
        if (!previewPlayer.isFailed(ch.url)) {
            previewPlayer.seekTo(ch.url, mediaItemFor(ch, forceHls = false), scrubTarget)
            if (previewPlayer.isReady(ch.url)) return
        }
        scheduleMainSeek()
    }

    private fun doPreviewSeek() {
        val p = player ?: return
        if (!scrubbing && !dragging) return
        val ch = current ?: return
        if (previewPlayer.isReady(ch.url)) return // the box shows it
        if (previewShownAt == scrubTarget) return
        previewShownAt = scrubTarget
        lastPreviewSeekAt = SystemClock.uptimeMillis()
        p.seekTo(scrubTarget)
    }

    /** Moves the paused main picture to the target right away, then at most every 400 ms. */
    private fun scheduleMainSeek() {
        seekOverlay.removeCallbacks(previewSeek)
        val sinceLast = SystemClock.uptimeMillis() - lastPreviewSeekAt
        if (sinceLast >= PREVIEW_SEEK_INTERVAL_MS) {
            doPreviewSeek()
        } else {
            seekOverlay.postDelayed(previewSeek, PREVIEW_SEEK_INTERVAL_MS - sinceLast)
        }
    }

    private fun renderScrub(duration: Long) {
        val delta = scrubTarget - scrubBase
        val amount = kotlin.math.abs(delta)
        val amountText = if (amount < 60_000) getString(R.string.seek_seconds, (amount / 1000).toInt())
        else formatTime(amount)
        seekBadge.text = getString(if (delta >= 0) R.string.seek_forward else R.string.seek_back, amountText)
        if (touchSeek) {
            overlay.text = getString(R.string.seek_touch_badge, seekBadge.text, formatTime(scrubTarget))
            overlay.visibility = View.VISIBLE
        }
        val fraction = scrubTarget.toFloat() / duration
        seekBar.progress = (fraction * 1000).toInt()
        seekBar.secondaryProgress = (scrubBase * 1000 / duration).toInt()
        seekTime.text = getString(R.string.seek_time, formatTime(scrubTarget), formatTime(scrubBase))
        seekDuration.text = formatTime(duration)
        previewTime.text = formatTime(scrubTarget)
        // Slide the box so it sits above the target point on the bar
        previewTrack.post {
            val room = (previewTrack.width - previewColumn.width).coerceAtLeast(0)
            previewColumn.translationX = room * fraction
        }
    }

    /**
     * Remote: badge, preview box, title, bar and times along the bottom.
     * Touch: small preview box just above the player's own bar (clear of its centre
     * buttons) and the badge top-left; the player's buttons and bar stay usable.
     */
    private fun showSeekOverlay(ch: Channel, withOwnBar: Boolean) {
        touchSeek = !withOwnBar
        overlay.removeCallbacks(hideOverlay)
        overlay.visibility = View.GONE
        seekTitle.text = VodLibrary.cardTitle(ch)
        val boxAvailable = !previewPlayer.isFailed(ch.url)
        previewTrack.visibility = if (boxAvailable) View.VISIBLE else View.GONE
        if (boxAvailable) {
            val ready = previewPlayer.isReady(ch.url)
            previewVideo.alpha = if (ready) 1f else 0f
            previewStatus.text = if (ready) "" else getString(R.string.preview_loading)
        }
        val d = resources.displayMetrics.density
        previewBox.layoutParams = previewBox.layoutParams.apply {
            width = ((if (touchSeek) 176 else 288) * d).toInt()
            height = ((if (touchSeek) 99 else 162) * d).toInt()
        }
        val ownBar = if (touchSeek) View.GONE else View.VISIBLE
        seekBadge.visibility = ownBar
        seekTitle.visibility = ownBar
        seekBar.visibility = ownBar
        seekTimes.visibility = ownBar
        seekOverlay.setPadding(
            seekOverlay.paddingLeft, seekOverlay.paddingTop, seekOverlay.paddingRight,
            ((if (touchSeek) 72 else 36) * d).toInt(),
        )
        // Touch with no box: nothing to show here (badge is top-left, picture moves itself)
        seekOverlay.visibility = if (touchSeek && !boxAvailable) View.GONE else View.VISIBLE
    }

    private fun onPreviewFrame() {
        if (!scrubbing && !dragging) return
        previewVideo.alpha = 1f
        previewStatus.text = ""
    }

    /** The provider refused the preview stream: hide the box and move the main picture. */
    private fun onPreviewFailed() {
        if (!scrubbing && !dragging) return
        previewTrack.visibility = View.GONE
        if (touchSeek) seekOverlay.visibility = View.GONE
        scheduleMainSeek()
    }

    // ---- touch / mouse: the player's own ⟲ ⟳ buttons and progress bar

    private fun controllerView(name: String): View? {
        val id = resources.getIdentifier(name, "id", packageName)
        return if (id != 0) playerView.findViewById(id) else null
    }

    /**
     * Taps on the player's rewind / forward buttons go through the same seek preview as
     * the remote's ◀ ▶, and dragging the player's progress bar moves the picture live.
     */
    private fun hookControllerSeeking() {
        listOf("exo_ffwd" to true, "exo_ffwd_with_amount" to true, "exo_rew" to false, "exo_rew_with_amount" to false)
            .forEach { (name, forward) ->
                controllerView(name)?.setOnClickListener { scrubBy(forward, 0, fromTouch = true) }
            }
        (controllerView("exo_progress") as? TimeBar)?.addListener(object : TimeBar.OnScrubListener {
            override fun onScrubStart(timeBar: TimeBar, position: Long) = startDragPreview(position)
            override fun onScrubMove(timeBar: TimeBar, position: Long) = updateDragPreview(position)
            override fun onScrubStop(timeBar: TimeBar, position: Long, canceled: Boolean) = endDragPreview()
        })
    }

    private fun startDragPreview(position: Long) {
        val p = player ?: return
        val ch = current ?: return
        if (ch.kind != Kind.VOD || scrubbing) return
        dragging = true
        beginPreviewSeeking(p)
        showSeekOverlay(ch, withOwnBar = false)
        updateDragPreview(position)
    }

    private fun updateDragPreview(position: Long) {
        if (!dragging) return
        val p = player ?: return
        val duration = p.duration
        if (duration == C.TIME_UNSET || duration <= 0) return
        scrubTarget = position.coerceIn(0L, duration)
        renderScrub(duration)
        updatePreview()
    }

    /** The player itself jumps to where the finger lifts; restore play state. */
    private fun endDragPreview() {
        if (!dragging) return
        dragging = false
        seekOverlay.visibility = View.GONE
        overlay.visibility = View.GONE
        val p = player ?: return
        endPreviewSeeking(p)
        p.playWhenReady = scrubWasPlaying
    }

    /** Leaves seek mode (switching / closing): back to where it was, play state untouched. */
    private fun cancelScrub() {
        endDragPreview()
        if (!scrubbing) return
        scrubbing = false
        seekOverlay.removeCallbacks(commitScrub)
        seekOverlay.visibility = View.GONE
        overlay.visibility = View.GONE
        val p = player ?: return
        endPreviewSeeking(p)
        if (previewShownAt != scrubBase) p.seekTo(scrubBase)
    }

    /** Stay at the target (commit) or go back to where it was (cancel), then resume. */
    private fun finishScrub(commit: Boolean) {
        if (!scrubbing) return
        scrubbing = false
        seekOverlay.removeCallbacks(commitScrub)
        seekOverlay.visibility = View.GONE
        if (touchSeek) overlay.visibility = View.GONE
        val p = player ?: return
        if (commit) {
            seekOverlay.removeCallbacks(previewSeek)
            endPreviewSeeking(p)
            if (previewShownAt != scrubTarget) p.seekTo(scrubTarget)
        } else {
            endPreviewSeeking(p)
            if (previewShownAt != scrubBase) p.seekTo(scrubBase) // exact original spot
        }
        p.playWhenReady = scrubWasPlaying
        playerView.requestFocus()
    }

    /** Settings / subtitles / audio / speed buttons in the player's bottom bar. */
    private fun focusOnOptionButton(): Boolean {
        val v = currentFocus ?: return false
        if (!isInsideControls(v) || v.id == View.NO_ID) return false
        val name = try {
            resources.getResourceEntryName(v.id)
        } catch (_: Exception) {
            return false
        }
        return listOf("settings", "subtitle", "audio", "speed", "overflow", "fullscreen")
            .any { name.contains(it) }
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
        previewPlayer.release()
        player?.release()
        player = null
        playerView.player = null
    }
}
