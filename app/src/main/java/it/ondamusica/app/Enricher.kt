package it.ondamusica.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Copertine e info dei brani.
 *
 * Ordine: copertina incorporata nel file → MusicBrainz (album, anno, traccia, genere)
 * + Cover Art Archive (copertina) → iTunes come riserva per copertina e genere.
 * Tutto viene salvato sul telefono: ogni brano si cerca una volta sola (se non si trova,
 * si riprova dopo una settimana). Online si inviano solo titolo, artista e durata.
 */
object Enricher {
    const val SRC_FILE = "file"
    private const val SRC_MB = "MusicBrainz"
    private const val SRC_CAA = "Cover Art Archive"
    private const val SRC_ITUNES = "iTunes"
    private const val RETRY_MS = 7L * 24 * 3600 * 1000
    private const val MAX_IMAGE_BYTES = 6_000_000
    private const val COVER_PX = 700

    private val MBID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val mbLock = Mutex()
    private var lastMbCall = 0L

    /**
     * Si assicura che il brano abbia copertina e info. Con [allowNetwork] false usa solo il file.
     * [force] ignora la pausa di una settimana tra un tentativo e l'altro.
     */
    suspend fun ensure(context: Context, track: Track, allowNetwork: Boolean, force: Boolean = false): TrackInfo =
        withContext(Dispatchers.IO) {
            val lock = locks.getOrPut(track.key) { Mutex() }
            lock.withLock { doEnsure(context.applicationContext, track, allowNetwork, force) }
        }

    private suspend fun doEnsure(context: Context, track: Track, allowNetwork: Boolean, force: Boolean): TrackInfo {
        val old = Store.readInfo(context, track.key)
        val coverFile = Store.coverFile(context, track.key)
        var info = old ?: TrackInfo()
        // Primo passaggio su questo brano: si salva comunque, così il controllo sul file non si ripete
        var changed = old == null

        // 1) Copertina dentro il file audio: basta saperlo, si legge direttamente dal file
        var embedded = info.coverSource == SRC_FILE
        if (old == null && !coverFile.exists() && hasEmbeddedPicture(context, track)) {
            embedded = true
            info = info.copy(coverSource = SRC_FILE)
        }
        val hasCover = { embedded || coverFile.exists() }

        val complete = hasCover() && info.infoSource.isNotEmpty()
        val recentlyTried = old != null && System.currentTimeMillis() - old.checkedAt in 0 until RETRY_MS
        if (!allowNetwork || (!force && (complete || recentlyTried))) {
            // Solo dati locali: la copertina dentro il file si vede già, niente da ridisegnare
            if (changed) Store.writeInfo(context, track.key, info)
            return info
        }

        val title = info.fixTitle.ifEmpty { track.title }
        val artist = info.fixArtist.ifEmpty { track.rawArtist }

        // 2) MusicBrainz + Cover Art Archive
        val mb = try {
            musicBrainz(title, artist, track.durationMs)
        } catch (e: Exception) {
            null
        }
        if (mb != null) {
            info = info.copy(
                album = mb.album.ifEmpty { info.album },
                year = mb.year.ifEmpty { info.year },
                trackNo = mb.trackNo.ifEmpty { info.trackNo },
                genre = mb.genre.ifEmpty { info.genre },
                infoSource = SRC_MB,
            )
            if (!embedded && (!coverFile.exists() || force)) {
                val bytes = coverArt("release/${mb.releaseId}")
                    ?: mb.releaseGroupId?.let { coverArt("release-group/$it") }
                if (bytes != null && saveCover(coverFile, bytes)) info = info.copy(coverSource = SRC_CAA)
            }
        }

        // 3) iTunes come riserva
        if (!hasCover() || info.genre.isEmpty() || info.infoSource.isEmpty()) {
            val itr = try {
                iTunes(title, artist, track.durationMs)
            } catch (e: Exception) {
                null
            }
            if (itr != null) {
                if (!hasCover() && itr.artworkUrl != null) {
                    val bytes = try {
                        Http.getBytes(itr.artworkUrl, MAX_IMAGE_BYTES, "image/*")
                    } catch (e: Exception) {
                        null
                    }
                    if (bytes != null && saveCover(coverFile, bytes)) info = info.copy(coverSource = SRC_ITUNES)
                }
                if (info.genre.isEmpty()) info = info.copy(genre = itr.genre)
                if (info.infoSource.isEmpty()) {
                    info = info.copy(album = itr.album, year = itr.year, trackNo = itr.trackNo, infoSource = SRC_ITUNES)
                }
            }
        }

        info = info.copy(checkedAt = System.currentTimeMillis())
        save(context, track.key, info)
        return info
    }

    /** Salva titolo e artista corretti a mano e cancella copertina scaricata e info vecchie. */
    fun setFix(context: Context, track: Track, title: String, artist: String) {
        val old = Store.readInfo(context, track.key) ?: TrackInfo()
        val fixT = Safety.cleanText(title, 200).takeIf { it != track.title }.orEmpty()
        val fixA = Safety.cleanText(artist, 200).takeIf { it != track.rawArtist }.orEmpty()
        if (old.coverSource != SRC_FILE) Store.coverFile(context, track.key).delete()
        Store.writeInfo(
            context,
            track.key,
            TrackInfo(
                fixTitle = fixT,
                fixArtist = fixA,
                coverSource = if (old.coverSource == SRC_FILE) SRC_FILE else "",
            ),
        )
    }

    private fun save(context: Context, key: String, info: TrackInfo) {
        Store.writeInfo(context, key, info)
        Store.notifyChanged(key)
    }

    // ------------------------------------------------------------------ copertine

    private fun hasEmbeddedPicture(context: Context, track: Track): Boolean {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(context, track.uri)
            mmr.embeddedPicture != null
        } catch (e: Exception) {
            false
        } finally {
            try {
                mmr.release()
            } catch (e: Exception) {
                // niente da fare
            }
        }
    }

    /** Ricodifica l'immagine (max 700 px, JPEG): nel telefono finisce solo un'immagine pulita. */
    fun saveCover(target: File, bytes: ByteArray): Boolean {
        if (bytes.size > MAX_IMAGE_BYTES) return false
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w < 32 || h < 32 || w > 8000 || h > 8000) return false
        var sample = 1
        while (w / (sample * 2) >= COVER_PX && h / (sample * 2) >= COVER_PX) sample *= 2
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return false
        return try {
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
            Store.writeAtomic(target, out.toByteArray())
            true
        } catch (e: Exception) {
            false
        } finally {
            bitmap.recycle()
        }
    }

    private fun coverArt(path: String): ByteArray? = try {
        Http.getBytes("https://coverartarchive.org/$path/front-500", MAX_IMAGE_BYTES, "image/*")
    } catch (e: Exception) {
        null
    }

    // ------------------------------------------------------------------ MusicBrainz

    private class MbResult(
        val releaseId: String,
        val releaseGroupId: String?,
        val album: String,
        val year: String,
        val trackNo: String,
        val genre: String,
    )

    /** MusicBrainz chiede al massimo una richiesta al secondo. */
    private suspend fun mbGet(url: String): String = mbLock.withLock {
        val wait = 1_100 - (SystemClock.elapsedRealtime() - lastMbCall)
        if (wait > 0) delay(wait)
        try {
            Http.getText(url, 2 * 1024 * 1024)
        } finally {
            lastMbCall = SystemClock.elapsedRealtime()
        }
    }

    private fun lucene(s: String): String = s.replace(Regex("[\"\\\\]"), " ").trim()

    private suspend fun musicBrainz(title: String, artist: String, durationMs: Long): MbResult? {
        if (title.isBlank()) return null
        val q = buildString {
            append("recording:\"").append(lucene(title)).append('"')
            if (artist.isNotBlank()) append(" AND artist:\"").append(lucene(artist)).append('"')
        }
        val url = "https://musicbrainz.org/ws/2/recording/?query=${Http.enc(q)}&fmt=json&limit=10"
        val recordings = JSONObject(mbGet(url)).optJSONArray("recordings") ?: return null

        var best: MbResult? = null
        var bestScore = Double.NEGATIVE_INFINITY
        for (i in 0 until recordings.length()) {
            val rec = recordings.optJSONObject(i) ?: continue
            val score = rec.optInt("score")
            if (score < 75) continue
            val length = rec.optLong("length", 0L)
            if (length > 0 && durationMs > 0 && abs(length - durationMs) > 15_000) continue
            val genre = topTag(rec.optJSONArray("tags"))
            val releases = rec.optJSONArray("releases") ?: continue
            for (k in 0 until releases.length()) {
                val rel = releases.optJSONObject(k) ?: continue
                val id = rel.optString("id")
                if (!MBID.matches(id)) continue
                val group = rel.optJSONObject("release-group")
                val primary = group?.optString("primary-type").orEmpty()
                val secondary = group?.optJSONArray("secondary-types")?.length() ?: 0
                val date = rel.optString("date")
                var s = score.toDouble()
                if (rel.optString("status") == "Official") s += 5
                s += when (primary) {
                    "Album" -> 4.0
                    "Single", "EP" -> 2.0
                    else -> 0.0
                }
                if (secondary > 0) s -= 6 // raccolte, live, colonne sonore
                if (date.length >= 4) s += 1
                if (s > bestScore) {
                    bestScore = s
                    val trackNo = rel.optJSONArray("media")?.optJSONObject(0)
                        ?.optJSONArray("track")?.optJSONObject(0)?.optString("number").orEmpty()
                    best = MbResult(
                        releaseId = id,
                        releaseGroupId = group?.optString("id")?.takeIf { MBID.matches(it) },
                        album = Safety.cleanText(rel.optString("title"), 200),
                        year = date.take(4).takeIf { it.all(Char::isDigit) }.orEmpty(),
                        trackNo = Safety.cleanText(trackNo, 8),
                        genre = genre,
                    )
                }
            }
        }
        return best
    }

    private fun topTag(tags: JSONArray?): String {
        if (tags == null) return ""
        var name = ""
        var count = 0
        for (i in 0 until tags.length()) {
            val t = tags.optJSONObject(i) ?: continue
            if (t.optInt("count") > count) {
                count = t.optInt("count")
                name = t.optString("name")
            }
        }
        return Safety.cleanText(name, 40).replaceFirstChar { it.titlecase(Locale.ITALIAN) }
    }

    // ------------------------------------------------------------------ iTunes

    private class ItResult(
        val artworkUrl: String?,
        val album: String,
        val year: String,
        val trackNo: String,
        val genre: String,
    )

    private fun iTunes(title: String, artist: String, durationMs: Long): ItResult? {
        val wantTitle = Keys.simple(title)
        if (wantTitle.isEmpty()) return null
        val wantArtist = Keys.simple(artist)
        val term = if (artist.isNotBlank()) "$artist $title" else title
        val url = "https://itunes.apple.com/search?term=${Http.enc(term)}&media=music&entity=song&limit=10&country=IT"
        val results = JSONObject(Http.getText(url, 1024 * 1024)).optJSONArray("results") ?: return null
        for (i in 0 until results.length()) {
            val r = results.optJSONObject(i) ?: continue
            val t = Keys.simple(r.optString("trackName"))
            val a = Keys.simple(r.optString("artistName"))
            if (t.isEmpty()) continue
            val titleOk = t == wantTitle || t.startsWith(wantTitle) || wantTitle.startsWith(t)
            val artistOk = wantArtist.isEmpty() || (a.isNotEmpty() && (a.contains(wantArtist) || wantArtist.contains(a)))
            val ms = r.optLong("trackTimeMillis", 0L)
            val durationOk = ms <= 0 || durationMs <= 0 || abs(ms - durationMs) <= 15_000
            if (!titleOk || !artistOk || !durationOk) continue
            val art = r.optString("artworkUrl100").replace("100x100bb", "600x600bb").takeIf { Safety.isHttpsUrl(it) }
            val count = r.optInt("trackNumber", 0)
            return ItResult(
                artworkUrl = art,
                album = Safety.cleanText(r.optString("collectionName"), 200),
                year = r.optString("releaseDate").take(4).takeIf { it.length == 4 && it.all(Char::isDigit) }.orEmpty(),
                trackNo = if (count > 0) count.toString() else "",
                genre = Safety.cleanText(r.optString("primaryGenreName"), 40),
            )
        }
        return null
    }
}
