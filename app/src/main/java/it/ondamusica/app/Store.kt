package it.ondamusica.app

import android.content.Context
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import org.json.JSONObject
import java.io.File
import java.util.Collections

/** Info di un brano trovate online (o corrette a mano). */
data class TrackInfo(
    val album: String = "",
    val year: String = "",
    val genre: String = "",
    val trackNo: String = "",
    val coverSource: String = "",
    val infoSource: String = "",
    /** Titolo e artista corretti a mano per la ricerca (vuoti = quelli del file). */
    val fixTitle: String = "",
    val fixArtist: String = "",
    val checkedAt: Long = 0L,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("album", album).put("year", year).put("genre", genre).put("trackNo", trackNo)
        .put("coverSource", coverSource).put("infoSource", infoSource)
        .put("fixTitle", fixTitle).put("fixArtist", fixArtist).put("checkedAt", checkedAt)

    companion object {
        fun fromJson(j: JSONObject) = TrackInfo(
            album = Safety.cleanText(j.optString("album"), 200),
            year = Safety.cleanText(j.optString("year"), 4),
            genre = Safety.cleanText(j.optString("genre"), 60),
            trackNo = Safety.cleanText(j.optString("trackNo"), 12),
            coverSource = Safety.cleanText(j.optString("coverSource"), 40),
            infoSource = Safety.cleanText(j.optString("infoSource"), 40),
            fixTitle = Safety.cleanText(j.optString("fixTitle"), 200),
            fixArtist = Safety.cleanText(j.optString("fixArtist"), 200),
            checkedAt = j.optLong("checkedAt"),
        )
    }
}

/** File salvati dall'app (solo nella sua cartella privata). */
object Store {
    private val _changes = MutableSharedFlow<String>(extraBufferCapacity = 128)

    /** Chiavi dei brani per cui copertina, info o testo sono appena cambiati. */
    val changes: SharedFlow<String> = _changes

    fun notifyChanged(key: String) {
        _changes.tryEmit(key)
    }

    private val lyricsKeys: MutableSet<String> = Collections.synchronizedSet(HashSet())

    @Volatile
    private var lyricsLoaded = false

    private fun dir(context: Context, name: String): File =
        File(context.filesDir, name).apply { mkdirs() }

    fun coverFile(context: Context, key: String) = File(dir(context, "covers"), "$key.jpg")
    private fun infoFile(context: Context, key: String) = File(dir(context, "meta"), "$key.json")
    fun lyricsFile(context: Context, key: String) = File(dir(context, "lyrics"), "$key.json")
    fun lyricsMissFile(context: Context, key: String) = File(dir(context, "lyrics"), "$key.none")

    fun readInfo(context: Context, key: String): TrackInfo? = try {
        val f = infoFile(context, key)
        if (f.exists() && f.length() < 64 * 1024) TrackInfo.fromJson(JSONObject(f.readText())) else null
    } catch (e: Exception) {
        null
    }

    fun writeInfo(context: Context, key: String, info: TrackInfo) {
        writeAtomic(infoFile(context, key), info.toJson().toString().toByteArray(Charsets.UTF_8))
    }

    fun writeAtomic(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            target.delete()
            tmp.renameTo(target)
        }
    }

    /** Brani con testo già salvato (per il badge TESTO nella lista). */
    fun hasLyrics(context: Context, key: String): Boolean {
        if (!lyricsLoaded) {
            dir(context, "lyrics").list()?.forEach { name ->
                if (name.endsWith(".json")) lyricsKeys.add(name.removeSuffix(".json"))
            }
            lyricsLoaded = true
        }
        return key in lyricsKeys
    }

    fun markLyrics(key: String, found: Boolean) {
        if (found) lyricsKeys.add(key) else lyricsKeys.remove(key)
    }

    /**
     * Titolo o artista cambiati nel file: copertina, info e testo passano alla nuova chiave.
     * La correzione manuale non serve più (ora è nel file) e la ricerca online si rifà.
     */
    fun migrate(context: Context, oldKey: String, newKey: String) {
        val info = readInfo(context, oldKey)
        if (oldKey != newKey) {
            fun move(from: File, to: File) {
                if (!from.exists()) return
                to.delete()
                if (!from.renameTo(to)) {
                    from.copyTo(to, overwrite = true)
                    from.delete()
                }
            }
            move(coverFile(context, oldKey), coverFile(context, newKey))
            move(lyricsFile(context, oldKey), lyricsFile(context, newKey))
            move(lyricsMissFile(context, oldKey), lyricsMissFile(context, newKey))
            infoFile(context, oldKey).delete()
            if (lyricsKeys.remove(oldKey) && lyricsFile(context, newKey).exists()) lyricsKeys.add(newKey)
        }
        if (info != null) {
            writeInfo(context, newKey, info.copy(fixTitle = "", fixArtist = "", checkedAt = 0L))
        }
        notifyChanged(newKey)
    }

    fun sizeBytes(context: Context): Long =
        listOf("covers", "meta", "lyrics").sumOf { name ->
            dir(context, name).listFiles()?.sumOf { it.length() } ?: 0L
        }

    fun clear(context: Context) {
        listOf("covers", "meta", "lyrics").forEach { name ->
            dir(context, name).listFiles()?.forEach { it.delete() }
        }
        lyricsKeys.clear()
    }
}
