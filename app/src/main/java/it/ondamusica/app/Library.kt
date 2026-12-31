package it.ondamusica.app

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.text.Collator
import java.text.Normalizer
import java.util.Locale

/** Un brano della libreria del telefono. */
data class Track(
    val id: Long,
    val uri: Uri,
    val title: String,
    val artist: String,
    val album: String,
    val albumId: Long,
    val durationMs: Long,
    val trackNumber: Int,
    val year: Int,
    val path: String?,
    val mimeType: String?,
    val sizeBytes: Long,
    /** Artista e album veri (vuoti se il file non li ha): servono alle ricerche online. */
    val rawArtist: String,
    val rawAlbum: String,
) {
    /** Chiave stabile per copertine, info, testi e preferiti (non cambia se il file viene rinominato). */
    val key: String = Keys.of(rawArtist, title)
    val searchText: String = Keys.fold("$title $artist $album")
    val initial: String = title.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "♪"
}

object Keys {
    private val MARKS = Regex("\\p{M}+")
    private val NON_ALNUM = Regex("[^a-z0-9]+")

    /** Minuscolo e senza accenti, per ricerche e confronti. */
    fun fold(s: String): String =
        MARKS.replace(Normalizer.normalize(s, Normalizer.Form.NFD), "").lowercase(Locale.ROOT)

    fun simple(s: String): String = NON_ALNUM.replace(fold(s), " ").trim()

    fun of(artist: String, title: String): String {
        val raw = simple(artist) + "|" + simple(title)
        val digest = MessageDigest.getInstance("SHA-1").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }
}

/** Legge i brani dal MediaStore di Android (solo audio marcato come musica). */
object MusicLibrary {

    @Volatile
    var tracks: List<Track> = emptyList()
        private set

    @Volatile
    private var byId: Map<Long, Track> = emptyMap()

    fun find(id: Long): Track? = byId[id]

    fun permission(): String =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
        else Manifest.permission.READ_EXTERNAL_STORAGE

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, permission()) == PackageManager.PERMISSION_GRANTED

    fun collection(): Uri =
        if (Build.VERSION.SDK_INT >= 29) MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        else MediaStore.Audio.Media.EXTERNAL_CONTENT_URI

    /** true se l'URI è un brano della libreria del telefono (unica sorgente che il player accetta). */
    fun isLibraryUri(uri: Uri?): Boolean =
        uri != null && uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY

    @Suppress("DEPRECATION")
    suspend fun load(
        context: Context,
        unknownArtist: String,
        unknownAlbum: String,
        minDurationMs: Long,
    ): List<Track> =
        withContext(Dispatchers.IO) {
            if (!hasPermission(context)) return@withContext emptyList<Track>()
            val projection = arrayOf(
                MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.TITLE,
                MediaStore.Audio.Media.ARTIST,
                MediaStore.Audio.Media.ALBUM,
                MediaStore.Audio.Media.ALBUM_ID,
                MediaStore.Audio.Media.DURATION,
                MediaStore.Audio.Media.TRACK,
                MediaStore.Audio.Media.YEAR,
                MediaStore.Audio.Media.DATA,
                MediaStore.Audio.Media.MIME_TYPE,
                MediaStore.Audio.Media.SIZE,
                MediaStore.Audio.Media.DISPLAY_NAME,
            )
            val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
            val list = ArrayList<Track>()
            val base = collection()
            context.contentResolver.query(base, projection, selection, null, null)?.use { c ->
                val iId = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val iTitle = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val iArtist = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val iAlbum = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                val iAlbumId = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
                val iDuration = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val iTrack = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TRACK)
                val iYear = c.getColumnIndexOrThrow(MediaStore.Audio.Media.YEAR)
                val iData = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA)
                val iMime = c.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE)
                val iSize = c.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                val iName = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                while (c.moveToNext()) {
                    val duration = c.getLong(iDuration)
                    if (duration in 1 until minDurationMs) continue // suonerie e notifiche
                    val id = c.getLong(iId)
                    val fileName = c.getString(iName).orEmpty().substringBeforeLast('.')
                    val title = clean(c.getString(iTitle)).ifEmpty { clean(fileName) }.ifEmpty { "?" }
                    val rawArtist = clean(c.getString(iArtist))
                    val rawAlbum = clean(c.getString(iAlbum))
                    list += Track(
                        id = id,
                        uri = ContentUris.withAppendedId(base, id),
                        title = title,
                        artist = rawArtist.ifEmpty { unknownArtist },
                        album = rawAlbum.ifEmpty { unknownAlbum },
                        albumId = c.getLong(iAlbumId),
                        durationMs = duration,
                        trackNumber = c.getInt(iTrack) % 1000,
                        year = c.getInt(iYear),
                        path = c.getString(iData),
                        mimeType = c.getString(iMime),
                        sizeBytes = c.getLong(iSize),
                        rawArtist = rawArtist,
                        rawAlbum = rawAlbum,
                    )
                }
            }
            val collator = Collator.getInstance(Locale.ITALIAN).apply { strength = Collator.PRIMARY }
            list.sortWith { a, b -> collator.compare(a.title, b.title) }
            tracks = list
            byId = list.associateBy { it.id }
            list
        }

    /** I file senza tag hanno "<unknown>" come artista o album. */
    private fun clean(raw: String?): String {
        val s = Safety.cleanText(raw, 200)
        return if (s.equals("<unknown>", ignoreCase = true)) "" else s
    }
}

/** Il brano come elemento della coda del player (titolo, artista, copertina salvata se c'è). */
fun Track.toMediaItem(context: Context): MediaItem {
    val cover = Store.coverFile(context, key)
    val metadata = MediaMetadata.Builder()
        .setTitle(title)
        .setArtist(artist)
        .setAlbumTitle(album)
        .apply { if (cover.exists()) setArtworkUri(Uri.fromFile(cover)) }
        .build()
    return MediaItem.Builder()
        .setMediaId(id.toString())
        .setUri(uri)
        .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(uri).build())
        .setMediaMetadata(metadata)
        .build()
}
