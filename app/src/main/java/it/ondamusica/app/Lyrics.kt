package it.ondamusica.app

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/** Una riga del testo con l'istante in cui inizia (ms dall'inizio del brano). */
data class LyricLine(val timeMs: Long, val text: String)

data class Lyrics(
    val lines: List<LyricLine>,
    val synced: Boolean,
    val instrumental: Boolean,
    val source: String,
) {
    /** Indice della riga cantata all'istante [positionMs], -1 se non è ancora iniziata. */
    fun indexAt(positionMs: Long): Int {
        if (!synced || lines.isEmpty()) return -1
        var lo = 0
        var hi = lines.size - 1
        var found = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lines[mid].timeMs <= positionMs) {
                found = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return found
    }
}

/** Formato LRC: righe come "[01:23.45]testo", anche con più tempi sulla stessa riga. */
object Lrc {
    private val TIME = Regex("^\\[(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?]")

    fun parse(raw: String): List<LyricLine> {
        val out = ArrayList<LyricLine>()
        raw.lineSequence().take(3000).forEach { line ->
            var rest = line.trim()
            val times = ArrayList<Long>()
            while (true) {
                val m = TIME.find(rest) ?: break
                val min = m.groupValues[1].toLong()
                val sec = m.groupValues[2].toLong()
                val frac = m.groupValues[3]
                val ms = when (frac.length) {
                    0 -> 0L
                    1 -> frac.toLong() * 100
                    2 -> frac.toLong() * 10
                    else -> frac.take(3).toLong()
                }
                times += min * 60_000 + sec * 1_000 + ms
                rest = rest.substring(m.value.length).trimStart()
            }
            if (times.isNotEmpty()) {
                val text = Safety.cleanText(rest, 300)
                times.forEach { out += LyricLine(it, text) }
            }
        }
        out.sortBy { it.timeMs }
        return out
    }

    fun plain(raw: String): List<LyricLine> =
        raw.lineSequence().take(3000).map { LyricLine(0, Safety.cleanText(it, 300)) }.toList()
            .dropWhile { it.text.isEmpty() }.dropLastWhile { it.text.isEmpty() }
}

/**
 * Testi: prima un file .lrc accanto al brano (se Android lo lascia leggere), poi LRCLIB.
 * Il risultato resta salvato sul telefono; se non si trova si riprova dopo una settimana.
 */
object LyricsRepo {
    const val SRC_LOCAL = "File .lrc"
    private const val SRC_LRCLIB = "LRCLIB"
    private const val RETRY_MS = 7L * 24 * 3600 * 1000
    private val locks = ConcurrentHashMap<String, Mutex>()

    sealed class Result {
        data class Found(val lyrics: Lyrics) : Result()
        object NotFound : Result()
        /** Non ancora cercato e rete non consentita. */
        object Offline : Result()
    }

    suspend fun get(context: Context, track: Track, allowNetwork: Boolean, force: Boolean = false): Result =
        withContext(Dispatchers.IO) {
            val lock = locks.getOrPut(track.key) { Mutex() }
            lock.withLock { load(context.applicationContext, track, allowNetwork, force) }
        }

    private fun load(context: Context, track: Track, allowNetwork: Boolean, force: Boolean): Result {
        val file = Store.lyricsFile(context, track.key)
        val miss = Store.lyricsMissFile(context, track.key)
        if (!force) {
            readCached(file)?.let { return Result.Found(it) }
        }
        localLrc(track)?.let {
            save(file, miss, track.key, it)
            return Result.Found(it)
        }
        if (!force && miss.exists() && System.currentTimeMillis() - miss.lastModified() in 0 until RETRY_MS) {
            return Result.NotFound
        }
        if (!allowNetwork) {
            if (force) readCached(file)?.let { return Result.Found(it) }
            return Result.Offline
        }
        val info = Store.readInfo(context, track.key)
        val title = info?.fixTitle?.ifEmpty { null } ?: track.title
        val artist = info?.fixArtist?.ifEmpty { null } ?: track.rawArtist
        val found = try {
            lrclib(title, artist, track.rawAlbum, track.durationMs)
        } catch (e: Exception) {
            // Errore di rete: si riprova la prossima volta, senza segnare "non trovato"
            return readCached(file)?.let { Result.Found(it) } ?: Result.Offline
        }
        if (found == null) {
            file.delete()
            Store.markLyrics(track.key, false)
            miss.writeText("")
            miss.setLastModified(System.currentTimeMillis())
            Store.notifyChanged(track.key)
            return Result.NotFound
        }
        save(file, miss, track.key, found)
        return Result.Found(found)
    }

    private fun save(file: File, miss: File, key: String, lyrics: Lyrics) {
        val json = JSONObject()
            .put("synced", lyrics.synced)
            .put("instrumental", lyrics.instrumental)
            .put("source", lyrics.source)
            .put("lines", JSONArray().apply {
                lyrics.lines.forEach { put(JSONArray().put(it.timeMs).put(it.text)) }
            })
        Store.writeAtomic(file, json.toString().toByteArray(Charsets.UTF_8))
        miss.delete()
        Store.markLyrics(key, true)
        Store.notifyChanged(key)
    }

    private fun readCached(file: File): Lyrics? = try {
        if (!file.exists() || file.length() > 1024 * 1024) {
            null
        } else {
            val j = JSONObject(file.readText())
            val arr = j.optJSONArray("lines") ?: JSONArray()
            val lines = (0 until arr.length()).mapNotNull { i ->
                arr.optJSONArray(i)?.let { LyricLine(it.optLong(0), Safety.cleanText(it.optString(1), 300)) }
            }
            Lyrics(lines, j.optBoolean("synced"), j.optBoolean("instrumental"), Safety.cleanText(j.optString("source"), 40))
        }
    } catch (e: Exception) {
        null
    }

    private fun localLrc(track: Track): Lyrics? {
        val path = track.path ?: return null
        return try {
            val f = File(path.substringBeforeLast('.') + ".lrc")
            if (!f.canRead() || f.length() > 512 * 1024) return null
            val lines = Lrc.parse(f.readText())
            if (lines.isEmpty()) null else Lyrics(lines, synced = true, instrumental = false, source = SRC_LOCAL)
        } catch (e: Exception) {
            null
        }
    }

    // ------------------------------------------------------------------ LRCLIB

    private fun lrclib(title: String, artist: String, album: String, durationMs: Long): Lyrics? {
        if (title.isBlank()) return null
        val seconds = durationMs / 1000
        if (artist.isNotBlank()) {
            val url = buildString {
                append("https://lrclib.net/api/get?track_name=").append(Http.enc(title))
                append("&artist_name=").append(Http.enc(artist))
                if (album.isNotBlank()) append("&album_name=").append(Http.enc(album))
                if (seconds > 0) append("&duration=").append(seconds)
            }
            try {
                fromJson(JSONObject(Http.getText(url, 1024 * 1024)))?.let { return it }
            } catch (e: HttpStatusException) {
                if (e.code != 404) throw e
            }
        }
        val search = buildString {
            append("https://lrclib.net/api/search?track_name=").append(Http.enc(title))
            if (artist.isNotBlank()) append("&artist_name=").append(Http.enc(artist))
        }
        val arr = JSONArray(Http.getText(search, 2 * 1024 * 1024))
        var best: JSONObject? = null
        var bestScore = Int.MIN_VALUE
        for (i in 0 until minOf(arr.length(), 20)) {
            val o = arr.optJSONObject(i) ?: continue
            val d = o.optDouble("duration", 0.0).toLong()
            if (seconds > 0 && d > 0 && abs(d - seconds) > 5) continue
            val hasSynced = o.optString("syncedLyrics").isNotBlank() && !o.isNull("syncedLyrics")
            val hasPlain = o.optString("plainLyrics").isNotBlank() && !o.isNull("plainLyrics")
            if (!hasSynced && !hasPlain && !o.optBoolean("instrumental")) continue
            val score = (if (hasSynced) 10 else 0) - (if (seconds > 0 && d > 0) abs(d - seconds).toInt() else 3)
            if (score > bestScore) {
                bestScore = score
                best = o
            }
        }
        return best?.let { fromJson(it) }
    }

    private fun fromJson(o: JSONObject): Lyrics? {
        if (o.optBoolean("instrumental")) return Lyrics(emptyList(), synced = false, instrumental = true, source = SRC_LRCLIB)
        val synced = if (o.isNull("syncedLyrics")) "" else o.optString("syncedLyrics")
        if (synced.isNotBlank()) {
            val lines = Lrc.parse(synced)
            if (lines.isNotEmpty()) return Lyrics(lines, synced = true, instrumental = false, source = SRC_LRCLIB)
        }
        val plain = if (o.isNull("plainLyrics")) "" else o.optString("plainLyrics")
        if (plain.isNotBlank()) {
            val lines = Lrc.plain(plain)
            if (lines.isNotEmpty()) return Lyrics(lines, synced = false, instrumental = false, source = SRC_LRCLIB)
        }
        return null
    }
}
