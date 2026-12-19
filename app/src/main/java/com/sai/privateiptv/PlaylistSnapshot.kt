package com.sai.privateiptv

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * A compact, ready-to-use copy of the playlist kept on the device, so the app does not
 * download and re-read the whole M3U file on every launch.
 *
 * Search keys are stored already computed (the slowest part of reading the M3U), and
 * repeated URL beginnings ("https://host/movie/user/pass/") and group names are stored
 * once and referred to by number, which keeps the file small.
 */
object PlaylistSnapshot {
    private const val MAGIC = 0x50495456 // "PITV"
    private const val VERSION = 2 // 2: + running time
    private const val TAG_ENTRY: Byte = 1
    private const val TAG_END: Byte = 0

    class Contents(val savedAt: Long, val channels: List<Channel>)

    /** Writes entries one at a time (to a temporary file, renamed into place on [Writer.commit]). */
    class Writer(private val target: File) : Closeable {
        private val temp = File(target.parentFile, target.name + ".tmp")
        private val out = DataOutputStream(BufferedOutputStream(FileOutputStream(temp), 256 * 1024))
        private val prefixes = HashMap<String, Int>()
        private val groups = HashMap<String, Int>()
        private var committed = false
        var count = 0
            private set

        init {
            out.writeInt(MAGIC)
            out.writeInt(VERSION)
            out.writeLong(System.currentTimeMillis())
        }

        fun add(c: Channel) {
            out.writeByte(TAG_ENTRY.toInt())
            out.writeByte(
                (if (c.kind == Kind.VOD) 1 else 0) or (if (c.logo != null) 2 else 0),
            )
            out.writeUTF(c.name)
            out.writeUTF(c.nameKey)
            out.writeInt(c.durationSec)
            writeRef(groups, c.group) { out.writeUTF(c.group); out.writeUTF(c.groupKey) }
            writeSplit(c.url)
            c.logo?.let { writeSplit(it) }
            count++
        }

        /** Saves the copy; until then any older copy stays in place. */
        fun commit() {
            out.writeByte(TAG_END.toInt())
            out.close()
            committed = true
            target.delete()
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
        }

        override fun close() {
            if (!committed) {
                try {
                    out.close()
                } catch (_: Exception) {
                }
                temp.delete()
            }
        }

        private fun writeSplit(s: String) {
            val cut = s.lastIndexOf('/') + 1
            val prefix = s.substring(0, cut)
            writeRef(prefixes, prefix) { out.writeUTF(prefix) }
            out.writeUTF(s.substring(cut))
        }

        /** Known value: its number. New value: -1, then the value itself (numbered in order). */
        private inline fun writeRef(table: HashMap<String, Int>, key: String, writeNew: () -> Unit) {
            val id = table[key]
            if (id != null) {
                out.writeInt(id)
            } else {
                table[key] = table.size
                out.writeInt(-1)
                writeNew()
            }
        }
    }

    /** Reads the copy; returns null if it is missing, from an older app version, or damaged. */
    fun read(file: File, onProgress: (Int) -> Unit = {}): Contents? {
        if (!file.exists()) return null
        return try {
            DataInputStream(BufferedInputStream(FileInputStream(file), 256 * 1024)).use { input ->
                if (input.readInt() != MAGIC || input.readInt() != VERSION) return null
                val savedAt = input.readLong()
                val prefixes = ArrayList<String>()
                val groupNames = ArrayList<String>()
                val groupKeys = ArrayList<String>()
                val channels = ArrayList<Channel>()
                while (input.readByte() == TAG_ENTRY) {
                    val flags = input.readByte().toInt()
                    val name = input.readUTF()
                    val nameKey = input.readUTF()
                    val durationSec = input.readInt()
                    val g = input.readInt()
                    val gi = if (g >= 0) {
                        g
                    } else {
                        groupNames.add(input.readUTF())
                        groupKeys.add(input.readUTF())
                        groupNames.size - 1
                    }
                    val url = readSplit(input, prefixes)
                    val logo = if (flags and 2 != 0) readSplit(input, prefixes) else null
                    channels.add(
                        Channel(
                            name = name,
                            url = url,
                            logo = logo,
                            group = groupNames[gi],
                            kind = if (flags and 1 != 0) Kind.VOD else Kind.LIVE,
                            groupKey = groupKeys[gi],
                            nameKey = nameKey,
                            durationSec = durationSec,
                        ),
                    )
                    if (channels.size % 10_000 == 0) onProgress(channels.size)
                }
                channels.trimToSize()
                Contents(savedAt, channels)
            }
        } catch (e: OutOfMemoryError) {
            throw e
        } catch (_: Exception) {
            null // damaged or cut short: treat as missing
        }
    }

    private fun readSplit(input: DataInputStream, prefixes: ArrayList<String>): String {
        val p = input.readInt()
        val prefix = if (p >= 0) {
            prefixes[p]
        } else {
            input.readUTF().also { prefixes.add(it) }
        }
        return prefix + input.readUTF()
    }
}
