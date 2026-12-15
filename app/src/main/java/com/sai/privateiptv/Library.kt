package com.sai.privateiptv

import android.content.Context

/** Stable per-entry key used for watch history and "recently added" tracking. */
fun watchKey(url: String): String = Integer.toHexString(url.hashCode())

class Episode(val channel: Channel, val season: Int, val number: Int)

/** What a poster card on the VOD home screen stands for: a movie, or a whole series. */
sealed class VodItem {
    abstract val title: String
    abstract val poster: String?
    abstract val group: String
    abstract val year: Int?

    class Movie(val channel: Channel, override val title: String = channel.name) : VodItem() {
        override val poster: String? get() = channel.logo
        override val group: String get() = channel.group
        override val year: Int? get() = VodLibrary.yearOf(channel.name)
    }

    class Series(override val title: String, val episodes: List<Episode>) : VodItem() {
        override val poster: String? get() = episodes.firstNotNullOfOrNull { it.channel.logo }
        override val group: String get() = episodes.first().channel.group
        override val year: Int?
            get() = VodLibrary.yearOf(title)
                ?: episodes.firstNotNullOfOrNull { VodLibrary.yearOf(it.channel.name) }
        val seasons: Int get() = episodes.map { it.season }.distinct().size
    }
}

class Rail(val title: String, val items: List<VodItem>)

/** A loaded playlist; the VOD catalog is filled in once it has been prepared. */
class PlaylistData(
    val url: String,
    val channels: List<Channel>,
    var catalog: VodLibrary.Catalog?,
    val savedAt: Long,
)

/** Keeps the loaded playlist while the app process lives, so reopening the app is instant. */
object PlaylistStore {
    @Volatile
    var data: PlaylistData? = null
}

object VodLibrary {
    /** "Show Name S01 E02", "Show.Name.S1E2", "Show - S01E02 - Title" */
    private val EPISODE = Regex(
        """^(.*?)[\s._\-:|]*\bS(\d{1,2})\s*[._-]?\s*E(\d{1,4})\b""",
        RegexOption.IGNORE_CASE,
    )
    private val YEAR = Regex("""\b(19[3-9]\d|20[0-4]\d)\b""")
    private const val RAIL_LIMIT = 30

    class EpisodeInfo(val series: String, val season: Int, val number: Int)

    fun yearOf(name: String): Int? = YEAR.findAll(name).lastOrNull()?.value?.toInt()

    fun episodeInfo(name: String): EpisodeInfo? {
        val m = EPISODE.find(name) ?: return null
        val series = m.groupValues[1].trim().trimEnd('-', ':', '|', '.', '_', ' ')
        if (series.isBlank()) return null
        return EpisodeInfo(series, m.groupValues[2].toInt(), m.groupValues[3].toInt())
    }

    fun seriesKey(seriesName: String) = SearchIndex.normalize(seriesName)

    /** Card title for a single entry: "Show · S1 E2" for an episode, else its name. */
    fun cardTitle(c: Channel): String =
        episodeInfo(c.name)?.let { "${it.series} · S${it.season} E${it.number}" } ?: c.name

    /** Turns VOD entries into cards, folding all episodes of a series into one card. */
    fun collapse(list: List<Channel>): List<VodItem> {
        val slots = ArrayList<Any>(list.size) // VodItem, or a series key filled in below
        val episodes = HashMap<String, MutableList<Episode>>()
        val names = HashMap<String, String>()
        for (c in list) {
            val info = episodeInfo(c.name)
            if (info == null) {
                slots.add(VodItem.Movie(c))
                continue
            }
            val key = seriesKey(info.series)
            val eps = episodes.getOrPut(key) {
                slots.add(key)
                names[key] = info.series
                ArrayList()
            }
            eps.add(Episode(c, info.season, info.number))
        }
        return slots.map { slot ->
            if (slot is String) {
                VodItem.Series(
                    names.getValue(slot),
                    episodes.getValue(slot).sortedWith(compareBy({ it.season }, { it.number })),
                )
            } else {
                slot as VodItem
            }
        }
    }

    /** What the VOD home screen needs from the playlist; rebuilt only when it reloads. */
    class Catalog(
        val latest: Rail?,
        val seriesByKey: Map<String, VodItem.Series>,
        val byKey: Map<String, Channel>,
        val movieCount: Int,
        val seriesCount: Int,
    )

    /**
     * One pass over the VOD entries (memory-light for very large playlists): an index for
     * watch history, series with their episodes, and the newest movies by year, preferring
     * entries the playlist itself tags as "Latest".
     */
    fun buildCatalog(vod: List<Channel>, latestTitle: String): Catalog {
        val byKey = HashMap<String, Channel>(vod.size * 2)
        val episodes = HashMap<String, MutableList<Episode>>()
        val names = HashMap<String, String>()
        val tagged = ArrayList<Channel>()
        val dated = ArrayList<Channel>()
        var movieCount = 0
        for (c in vod) {
            byKey[watchKey(c.url)] = c
            val info = episodeInfo(c.name)
            if (info == null) {
                movieCount++
                if (yearOf(c.name) != null) {
                    dated.add(c)
                    if (c.group.contains("latest", ignoreCase = true)) tagged.add(c)
                }
            } else {
                val key = seriesKey(info.series)
                names.getOrPut(key) { info.series }
                episodes.getOrPut(key) { ArrayList() }.add(Episode(c, info.season, info.number))
            }
        }
        val seriesByKey = HashMap<String, VodItem.Series>(episodes.size * 2)
        for ((key, eps) in episodes) {
            seriesByKey[key] = VodItem.Series(
                names.getValue(key),
                eps.sortedWith(compareBy({ it.season }, { it.number })),
            )
        }
        val latestItems = (tagged.ifEmpty { dated })
            .sortedByDescending { yearOf(it.name) ?: 0 }
            .take(RAIL_LIMIT)
            .map { VodItem.Movie(it) }
        return Catalog(
            latest = latestItems.takeIf { it.isNotEmpty() }?.let { Rail(latestTitle, it) },
            seriesByKey = seriesByKey,
            byKey = byKey,
            movieCount = movieCount,
            seriesCount = seriesByKey.size,
        )
    }
}

/** What was watched, how far, and when. Stored only on this device. */
class WatchHistory(context: Context) {
    class Entry(val key: String, val position: Long, val duration: Long, val watchedAt: Long) {
        val inProgress: Boolean
            get() = duration > 0 && position > 30_000 && position < duration - 60_000
        val finished: Boolean
            get() = duration > 0 && position >= duration - 60_000
        val progress: Float
            get() = if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f
    }

    private val prefs = context.getSharedPreferences("watch_history", Context.MODE_PRIVATE)

    fun get(url: String): Entry? = parse(watchKey(url), prefs.getString(watchKey(url), null))

    fun record(url: String, position: Long, duration: Long) {
        prefs.edit()
            .putString(watchKey(url), "$position;$duration;${System.currentTimeMillis()}")
            .apply()
        trim()
    }

    /** Most recent first. */
    fun entries(): List<Entry> =
        prefs.all.mapNotNull { (k, v) -> parse(k, v as? String) }.sortedByDescending { it.watchedAt }

    private fun trim() {
        val all = prefs.all
        if (all.size <= 400) return
        val oldest = entries().drop(300)
        prefs.edit().apply { oldest.forEach { remove(it.key) } }.apply()
    }

    private fun parse(key: String, raw: String?): Entry? {
        val p = raw?.split(';') ?: return null
        if (p.size < 3) return null
        return Entry(
            key,
            p[0].toLongOrNull() ?: return null,
            p[1].toLongOrNull() ?: return null,
            p[2].toLongOrNull() ?: return null,
        )
    }
}
