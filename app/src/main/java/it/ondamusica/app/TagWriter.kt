package it.ondamusica.app

import android.content.Context
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.TagOptionSingleton
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Scrive titolo e artista dentro il file audio, così la correzione resta anche
 * per altre app e dopo ogni aggiornamento della libreria.
 *
 * Il file viene copiato nella cache dell'app, modificato e controllato lì;
 * solo se tutto è andato bene viene riscritto al suo posto.
 */
object TagWriter {
    private val SUPPORTED = setOf("mp3", "flac", "ogg", "m4a", "mp4", "aac", "wav", "wma", "aif", "aiff")

    fun extension(t: Track): String {
        val fromPath = t.path?.substringAfterLast('.', "")?.lowercase(Locale.ROOT).orEmpty()
        if (fromPath in SUPPORTED) return fromPath
        val mime = t.mimeType.orEmpty().lowercase(Locale.ROOT)
        return when {
            "mpeg" in mime -> "mp3"
            "flac" in mime -> "flac"
            "ogg" in mime -> "ogg"
            "mp4" in mime || "m4a" in mime -> "m4a"
            "wav" in mime -> "wav"
            else -> fromPath
        }
    }

    fun supported(t: Track): Boolean = extension(t) in SUPPORTED

    /** Può lanciare SecurityException (manca il permesso di modifica) o IOException. */
    fun write(context: Context, t: Track, title: String, artist: String) {
        Logger.getLogger("org.jaudiotagger").level = Level.OFF
        TagOptionSingleton.getInstance().isAndroid = true

        val dir = File(context.cacheDir, "tags").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val tmp = File(dir, "brano." + extension(t))
        try {
            val resolver = context.contentResolver
            (resolver.openInputStream(t.uri) ?: throw IOException("File non leggibile")).use { input ->
                tmp.outputStream().use { input.copyTo(it) }
            }
            val audio = AudioFileIO.read(tmp)
            val tag = audio.tagOrCreateAndSetDefault
            tag.setField(FieldKey.TITLE, title)
            if (artist.isNotBlank()) tag.setField(FieldKey.ARTIST, artist) else tag.deleteField(FieldKey.ARTIST)
            audio.commit()

            // Controllo prima di toccare l'originale: il file modificato deve rileggersi bene
            val check = AudioFileIO.read(tmp).tag
            if (check == null || check.getFirst(FieldKey.TITLE) != title || tmp.length() < 1024) {
                throw IOException("Controllo del file modificato non riuscito")
            }
            (resolver.openOutputStream(t.uri, "wt") ?: throw IOException("File non scrivibile")).use { out ->
                tmp.inputStream().use { it.copyTo(out) }
            }
        } finally {
            tmp.delete()
        }
    }
}
