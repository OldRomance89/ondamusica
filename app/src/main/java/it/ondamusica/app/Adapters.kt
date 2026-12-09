package it.ondamusica.app

import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import it.ondamusica.app.databinding.ItemLyricBinding
import it.ondamusica.app.databinding.ItemQueueBinding
import it.ondamusica.app.databinding.ItemRecentBinding
import it.ondamusica.app.databinding.ItemTrackBinding
import kotlinx.coroutines.CoroutineScope

/** Riga della lista: un brano oppure un album/artista. */
sealed class Row {
    data class Song(val track: Track) : Row()
    data class Group(
        val id: String,
        val title: String,
        val subtitle: String,
        val cover: Track,
        val tracks: List<Track>,
    ) : Row()
}

class RowAdapter(
    private val scope: CoroutineScope,
    private val onSong: (Row.Song) -> Unit,
    private val onGroup: (Row.Group) -> Unit,
    private val onSongLong: (Track) -> Unit,
) : RecyclerView.Adapter<RowAdapter.VH>() {

    class VH(val b: ItemTrackBinding) : RecyclerView.ViewHolder(b.root)

    var rows: List<Row> = emptyList()
        private set
    var favorites: Set<String> = emptySet()
    private var currentId: Long = -1L

    fun submit(list: List<Row>) {
        rows = list
        notifyDataSetChanged()
    }

    fun setCurrent(id: Long) {
        if (id == currentId) return
        val old = currentId
        currentId = id
        rows.forEachIndexed { i, r -> if (r is Row.Song && (r.track.id == old || r.track.id == id)) notifyItemChanged(i) }
    }

    /** Copertina, preferito o testo di un brano cambiati. */
    fun refreshKey(key: String) {
        rows.forEachIndexed { i, r ->
            val match = when (r) {
                is Row.Song -> r.track.key == key
                is Row.Group -> r.cover.key == key
            }
            if (match) notifyItemChanged(i)
        }
    }

    override fun getItemCount(): Int = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemTrackBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        Ui.roundCorners(b.cover, Ui.dp(parent.context, 8).toFloat())
        val holder = VH(b)
        b.root.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
            when (val r = rows[pos]) {
                is Row.Song -> onSong(r)
                is Row.Group -> onGroup(r)
            }
        }
        b.root.setOnLongClickListener {
            val pos = holder.bindingAdapterPosition
            val r = if (pos == RecyclerView.NO_POSITION) null else rows[pos]
            if (r is Row.Song) {
                onSongLong(r.track)
                true
            } else {
                false
            }
        }
        return holder
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val b = holder.b
        val ctx = b.root.context
        val px = Ui.dp(ctx, 48)
        when (val r = rows[position]) {
            is Row.Song -> {
                val t = r.track
                b.title.text = t.title
                b.title.setTextColor(
                    ContextCompat.getColor(ctx, if (t.id == currentId) R.color.accent else R.color.text_primary)
                )
                b.subtitle.text = ctx.getString(R.string.track_subtitle, t.artist, Ui.time(t.durationMs))
                b.fav.isVisible = t.key in favorites
                b.badge.isVisible = Store.hasLyrics(ctx, t.key)
                CoverLoader.bind(scope, b.cover, b.coverPh, t, px)
            }
            is Row.Group -> {
                b.title.text = r.title
                b.title.setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
                b.subtitle.text = r.subtitle
                b.fav.isVisible = false
                b.badge.isVisible = false
                CoverLoader.bind(scope, b.cover, b.coverPh, r.cover, px)
            }
        }
    }
}

/** Un'unica vista fissa in cima alla lista (recenti e titolo), che scorre insieme ai brani. */
class HeaderAdapter(private val view: View) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    override fun getItemCount(): Int = 1
    override fun getItemViewType(position: Int): Int = 1

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        (view.parent as? ViewGroup)?.removeView(view)
        view.layoutParams = RecyclerView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        return object : RecyclerView.ViewHolder(view) {}
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) = Unit
}

class RecentAdapter(
    private val scope: CoroutineScope,
    private val onClick: (Track) -> Unit,
) : RecyclerView.Adapter<RecentAdapter.VH>() {

    class VH(val b: ItemRecentBinding) : RecyclerView.ViewHolder(b.root)

    var tracks: List<Track> = emptyList()
        private set

    fun submit(list: List<Track>) {
        tracks = list
        notifyDataSetChanged()
    }

    fun refreshKey(key: String) {
        tracks.forEachIndexed { i, t -> if (t.key == key) notifyItemChanged(i) }
    }

    override fun getItemCount(): Int = tracks.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemRecentBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        Ui.roundCorners(b.cover, Ui.dp(parent.context, 12).toFloat())
        val holder = VH(b)
        b.root.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) onClick(tracks[pos])
        }
        return holder
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val t = tracks[position]
        holder.b.title.text = t.title
        holder.b.subtitle.text = t.artist
        CoverLoader.bind(scope, holder.b.cover, holder.b.coverPh, t, Ui.dp(holder.b.root.context, 112))
    }
}

class LyricsAdapter(private val onTap: (LyricLine) -> Unit) : RecyclerView.Adapter<LyricsAdapter.VH>() {

    class VH(val b: ItemLyricBinding) : RecyclerView.ViewHolder(b.root)

    var lines: List<LyricLine> = emptyList()
        private set
    private var synced = false
    var current = -1
        private set

    fun submit(list: List<LyricLine>, isSynced: Boolean) {
        lines = list
        synced = isSynced
        current = -1
        notifyDataSetChanged()
    }

    fun setCurrent(index: Int): Boolean {
        if (index == current) return false
        val old = current
        current = index
        if (old in lines.indices) notifyItemChanged(old)
        if (index in lines.indices) notifyItemChanged(index)
        return true
    }

    override fun getItemCount(): Int = lines.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemLyricBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        val holder = VH(b)
        b.root.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (synced && pos != RecyclerView.NO_POSITION) onTap(lines[pos])
        }
        return holder
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val line = lines[position]
        val tv = holder.b.line
        tv.text = line.text.ifEmpty { "♪" }
        val (alpha, size) = when {
            !synced -> 0.92f to 19f
            position == current -> 1f to 27f
            position < current -> 0.5f to 22f
            else -> 0.75f to 22f
        }
        tv.setTextColor(android.graphics.Color.argb((alpha * 255).toInt(), 255, 255, 255))
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        tv.isClickable = synced
    }
}

/** Un brano nella coda, nell'ordine in cui verrà riprodotto. */
data class QueueEntry(val index: Int, val track: Track?, val title: String, val artist: String)

class QueueAdapter(
    private val scope: CoroutineScope,
    private val onPlay: (QueueEntry) -> Unit,
    private val onStartDrag: (RecyclerView.ViewHolder) -> Unit,
) : RecyclerView.Adapter<QueueAdapter.VH>() {

    class VH(val b: ItemQueueBinding) : RecyclerView.ViewHolder(b.root)

    private val items = ArrayList<QueueEntry>()
    val entries: List<QueueEntry> get() = items
    var currentIndex = -1
        private set

    /** Con la riproduzione casuale l'ordine mostrato non è quello della coda: niente trascinamento. */
    var dragEnabled = true

    fun submit(list: List<QueueEntry>, current: Int) {
        items.clear()
        items.addAll(list)
        currentIndex = current
        notifyDataSetChanged()
    }

    /** Spostamento solo visivo durante il trascinamento. */
    fun moveLocal(from: Int, to: Int) {
        if (from !in items.indices || to !in items.indices) return
        items.add(to, items.removeAt(from))
        notifyItemMoved(from, to)
    }

    fun removeLocal(pos: Int) {
        if (pos !in items.indices) return
        items.removeAt(pos)
        notifyItemRemoved(pos)
    }

    override fun getItemCount(): Int = items.size

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemQueueBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        Ui.roundCorners(b.cover, Ui.dp(parent.context, 8).toFloat())
        val holder = VH(b)
        b.root.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) onPlay(items[pos])
        }
        b.drag.setOnTouchListener { _, e ->
            if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN && dragEnabled) onStartDrag(holder)
            false
        }
        return holder
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val e = items[position]
        val b = holder.b
        val ctx = b.root.context
        val current = e.index == currentIndex
        b.root.isActivated = current
        b.title.text = e.title
        b.title.setTextColor(ContextCompat.getColor(ctx, if (current) R.color.accent else R.color.text_primary))
        b.subtitle.text = e.track?.let { ctx.getString(R.string.track_subtitle, e.artist, Ui.time(it.durationMs)) } ?: e.artist
        b.playing.isVisible = current
        b.drag.isVisible = dragEnabled
        val t = e.track
        if (t != null) {
            CoverLoader.bind(scope, b.cover, b.coverPh, t, Ui.dp(ctx, 46))
        } else {
            b.cover.setImageDrawable(null)
            b.coverPh.text = "♪"
        }
    }
}
