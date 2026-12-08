package it.ondamusica.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Outline
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.LruCache
import android.util.Size
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.Collections

/**
 * Copertine nelle liste e nel player: prima quella salvata dall'app, poi quella dentro il file.
 * Cache in memoria e al massimo 3 letture insieme.
 */
object CoverLoader {
    private val cache = object : LruCache<String, Bitmap>(cacheSizeKb()) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }
    private val missing: MutableSet<String> = Collections.synchronizedSet(HashSet())
    private val permits = Semaphore(3)

    private fun cacheSizeKb(): Int =
        (Runtime.getRuntime().maxMemory() / 1024 / 8).toInt().coerceIn(8 * 1024, 64 * 1024)

    /** Copertina cambiata (scaricata o cancellata): via dalla cache. */
    fun invalidate(key: String) {
        val prefix = "$key@"
        cache.snapshot().keys.filter { it.startsWith(prefix) }.forEach { cache.remove(it) }
        synchronized(missing) { missing.removeAll { it.startsWith(prefix) } }
    }

    fun clearAll() {
        cache.evictAll()
        missing.clear()
    }

    /**
     * Mostra la copertina di [track] in [image]; sotto resta [placeholder] con l'iniziale.
     * [onResult] riceve la bitmap (o null) sul thread principale.
     */
    fun bind(
        scope: CoroutineScope,
        image: ImageView,
        placeholder: TextView,
        track: Track,
        px: Int,
        onResult: ((Bitmap?) -> Unit)? = null,
    ) {
        placeholder.text = track.initial
        placeholder.backgroundTintList = ColorStateList.valueOf(Ui.colorFor(track.key))
        val id = "${track.key}@$px"
        image.setTag(R.id.tag_cover_key, id)
        cache.get(id)?.let {
            image.setImageBitmap(it)
            onResult?.invoke(it)
            return
        }
        image.setImageDrawable(null)
        if (id in missing) {
            onResult?.invoke(null)
            return
        }
        val appContext = image.context.applicationContext
        scope.launch {
            val bitmap = withContext(Dispatchers.IO) { permits.withPermit { load(appContext, track, px, id) } }
            if (image.getTag(R.id.tag_cover_key) != id) return@launch
            if (bitmap != null) image.setImageBitmap(bitmap)
            onResult?.invoke(bitmap)
        }
    }

    private fun load(context: Context, track: Track, px: Int, id: String): Bitmap? {
        cache.get(id)?.let { return it }
        val bitmap = try {
            val file = Store.coverFile(context, track.key)
            when {
                file.exists() -> decodeFile(file.path, px)
                Build.VERSION.SDK_INT >= 29 -> try {
                    context.contentResolver.loadThumbnail(track.uri, Size(px, px), null)
                } catch (e: Exception) {
                    null
                }
                else -> embedded(context, track, px)
            }
        } catch (e: Exception) {
            null
        } catch (e: OutOfMemoryError) {
            null
        }
        if (bitmap != null) cache.put(id, bitmap) else missing.add(id)
        return bitmap
    }

    private fun decodeFile(path: String, px: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        return BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample(bounds, px) })
    }

    private fun embedded(context: Context, track: Track, px: Int): Bitmap? {
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(context, track.uri)
            val bytes = mmr.embeddedPicture ?: return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || bounds.outWidth > 8000 || bounds.outHeight > 8000) return null
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample(bounds, px) })
        } catch (e: Exception) {
            return null
        } finally {
            try {
                mmr.release()
            } catch (e: Exception) {
                // niente da fare
            }
        }
    }

    private fun sample(bounds: BitmapFactory.Options, px: Int): Int {
        var s = 1
        while (bounds.outWidth / (s * 2) >= px && bounds.outHeight / (s * 2) >= px) s *= 2
        return s
    }
}

/** Piccoli aiuti per l'interfaccia. */
object Ui {
    private val PALETTE = intArrayOf(
        0xFF2D5F73.toInt(), 0xFF5E3352.toInt(), 0xFF3C5A3A.toInt(), 0xFF7A5A16.toInt(),
        0xFF34345C.toInt(), 0xFF6B4A2E.toInt(), 0xFF2F4F6F.toInt(), 0xFF5A3E6B.toInt(),
    )

    fun colorFor(key: String): Int = PALETTE[(key.hashCode() and 0x7FFFFFFF) % PALETTE.size]

    fun dp(context: Context, value: Int): Int = (value * context.resources.displayMetrics.density).toInt()

    fun roundCorners(view: View, radiusPx: Float) {
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                outline.setRoundRect(0, 0, v.width, v.height, radiusPx)
            }
        }
        view.clipToOutline = true
    }

    fun time(ms: Long): String {
        if (ms < 0) return "0:00"
        val total = ms / 1000
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }
}
