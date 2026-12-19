package com.sai.privateiptv

import java.text.Normalizer

enum class Kind { LIVE, VOD }

/**
 * One playlist entry. Kept small on purpose: big playlists (150,000+ entries) must fit in
 * a TV's memory. Group strings are shared between entries, and only one search key is kept.
 */
class Channel(
    val name: String,
    val url: String,
    val logo: String?,
    val group: String,
    val kind: Kind,
    /** Normalized group text, shared by every entry of the same group. */
    val groupKey: String,
    /** Normalized name for search (lowercase, no accents or punctuation). */
    val nameKey: String = SearchIndex.normalize(name),
    /** Running time from #EXTINF in seconds, or -1 when unknown (live channels). */
    val durationSec: Int = -1,
) {
    /** YouTube / Twitch pages are not media streams; they get handed to the matching app. */
    val isExternal: Boolean = EXTERNAL_HOSTS.any { url.contains(it, ignoreCase = true) }

    private companion object {
        val EXTERNAL_HOSTS = listOf("youtube.com", "youtu.be", "twitch.tv")
    }
}

/**
 * Parser for extended M3U playlists, reading line by line (never the whole file at once):
 *
 *   #EXTINF:-1 tvg-name="..." tvg-logo="..." group-title="...",Display Name
 *   #EXTGRP:...            (optional, ignored)
 *   http://host/stream
 */
object M3uParser {
    private val attrRegex = Regex("""([A-Za-z0-9_-]+)="([^"]*)"""")

    private val VOD_EXTENSIONS = setOf(
        "mp4", "mkv", "avi", "mov", "m4v", "webm", "wmv", "flv", "mpg", "mpeg", "3gp",
    )
    private val LIVE_EXTENSIONS = setOf("ts", "m3u8", "m3u", "mpd")

    /** Xtream-style panels put movies and series under these path segments. */
    private val VOD_PATH = Regex("""/(movie|movies|series|vod)/""", RegexOption.IGNORE_CASE)

    /** Group names such as "VOD | English", "Movies: Action", "Series - Netflix". */
    private val VOD_GROUP = Regex(
        """^\s*(vod|movies?|films?|series|tv\s*series|tv\s*shows?)\b|\bvod\b""",
        RegexOption.IGNORE_CASE,
    )

    /** All entries as a list. [onProgress] is called every 5,000 entries with the count so far. */
    fun parse(lines: Sequence<String>, onProgress: (Int) -> Unit = {}): List<Channel> {
        val result = ArrayList<Channel>()
        forEachEntry(lines) { c ->
            result.add(c)
            if (result.size % 5_000 == 0) onProgress(result.size)
        }
        result.trimToSize()
        return result
    }

    /** Hands over entries one at a time, so they can be saved without keeping them all. */
    fun forEachEntry(lines: Sequence<String>, onEntry: (Channel) -> Unit) {
        // group-title -> (shared group string, shared normalized key)
        val groups = HashMap<String, Pair<String, String>>()
        var pendingInfo: String? = null
        for (raw in lines) {
            val line = raw.trim()
            when {
                line.isEmpty() -> Unit
                line.startsWith("#EXTINF", ignoreCase = true) -> pendingInfo = line
                line.startsWith("#") -> Unit
                else -> {
                    val info = pendingInfo
                    pendingInfo = null
                    // Skips placeholders such as "[NO PUBLIC STREAM]"
                    if (info != null && line.contains("://")) onEntry(build(info, line, groups))
                }
            }
        }
    }

    fun parse(text: String): List<Channel> = parse(text.lineSequence())

    private fun build(info: String, url: String, groups: HashMap<String, Pair<String, String>>): Channel {
        var logo: String? = null
        var groupTitle: String? = null
        var tvgName: String? = null
        var type: String? = null
        for (m in attrRegex.findAll(info)) {
            val value = m.groupValues[2].trim()
            when (m.groupValues[1].lowercase()) {
                "tvg-logo" -> logo = value.takeIf { it.isNotEmpty() }
                "group-title" -> groupTitle = value
                "tvg-name" -> tvgName = value
                "tvg-type", "type" -> type = value.lowercase()
            }
        }
        val name = displayName(info)
            .ifBlank { tvgName.orEmpty() }
            .ifBlank { url }
        val title = groupTitle?.takeIf { it.isNotBlank() } ?: "Other"
        val (group, groupKey) = groups.getOrPut(title) { title to SearchIndex.normalize(title) }
        val duration = duration(info)
        return Channel(
            name = name,
            url = url,
            logo = logo,
            group = group,
            kind = classify(url, group, duration, type),
            groupKey = groupKey,
            durationSec = if (duration != null && duration > 0) duration else -1,
        )
    }

    /**
     * Decides Live TV vs VOD. The stream URL is the most reliable signal
     * (path segment, then file extension); then explicit type attributes,
     * a positive #EXTINF duration, and finally VOD-style group names.
     */
    fun classify(url: String, group: String, duration: Int?, type: String?): Kind {
        val path = url.substringAfter("://").substringAfter('/', "")
            .substringBefore('?').substringBefore('#')
        if (VOD_PATH.containsMatchIn("/$path")) return Kind.VOD
        val ext = path.substringAfterLast('/').substringAfterLast('.', "").lowercase()
        if (ext in VOD_EXTENSIONS) return Kind.VOD
        if (ext in LIVE_EXTENSIONS) return Kind.LIVE
        if (type in setOf("movie", "movies", "vod", "series")) return Kind.VOD
        if (type in setOf("live", "stream", "channel")) return Kind.LIVE
        if (duration != null && duration > 0) return Kind.VOD
        if (VOD_GROUP.containsMatchIn(group)) return Kind.VOD
        return Kind.LIVE
    }

    /** "#EXTINF:-1 tvg-..." -> -1 ; "#EXTINF:5400,Name" -> 5400 */
    private fun duration(info: String): Int? =
        info.substringAfter(':', "").takeWhile { it == '-' || it.isDigit() }.toIntOrNull()

    /** The display name follows the first comma that is not inside a quoted attribute. */
    private fun displayName(info: String): String {
        var inQuotes = false
        for (i in info.indices) {
            when (info[i]) {
                '"' -> inQuotes = !inQuotes
                ',' -> if (!inQuotes) return info.substring(i + 1).trim()
            }
        }
        return ""
    }
}

/**
 * Keyword search over every entry. Case-, accent- and punctuation-insensitive;
 * every typed word must appear (in the name or group); entries whose name starts
 * with a typed word come first. "spiderman" also finds "Spider-Man".
 */
object SearchIndex {
    private val MARKS = Regex("""\p{Mn}+""")
    private val NON_ALNUM = Regex("""[^\p{L}\p{N}]+""")

    fun normalize(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFD)
            .replace(MARKS, "")
            .lowercase()
            .replace(NON_ALNUM, " ")
            .trim()

    /** [checkCancelled] is called every few thousand entries so a stale search can stop early. */
    fun search(
        all: List<Channel>,
        query: String,
        checkCancelled: () -> Unit = {},
    ): List<Channel> {
        val tokens = normalize(query).split(' ').filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return emptyList()
        val first = tokens[0]
        val strong = ArrayList<Channel>()
        val weak = ArrayList<Channel>()
        for (i in all.indices) {
            if (i and 0xFFF == 0) checkCancelled()
            val c = all[i]
            if (!tokens.all { matches(c, it) }) continue
            val n = c.nameKey
            if (n.startsWith(first) || n.contains(" $first")) strong.add(c) else weak.add(c)
        }
        strong.addAll(weak)
        return strong
    }

    private fun matches(c: Channel, token: String): Boolean =
        c.nameKey.contains(token) || c.groupKey.contains(token) ||
            containsIgnoringSpaces(c.nameKey, token)

    /** "spiderman" in "spider man": compares while skipping spaces, without copying. */
    fun containsIgnoringSpaces(hay: String, needle: String): Boolean {
        if (needle.isEmpty()) return true
        val first = needle[0]
        for (i in hay.indices) {
            if (hay[i] != first) continue
            var h = i
            var n = 0
            while (h < hay.length && n < needle.length) {
                val c = hay[h]
                if (c == ' ') {
                    h++
                    continue
                }
                if (c != needle[n]) break
                h++
                n++
            }
            if (n == needle.length) return true
        }
        return false
    }
}
