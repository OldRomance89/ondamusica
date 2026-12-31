package it.ondamusica.app

import android.Manifest
import android.app.Activity
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.RecoverableSecurityException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.text.InputType
import android.util.DisplayMetrics
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import androidx.palette.graphics.Palette
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.LinearSmoothScroller
import androidx.recyclerview.widget.RecyclerView
import com.google.common.util.concurrent.ListenableFuture
import it.ondamusica.app.databinding.ActivityMainBinding
import it.ondamusica.app.databinding.HeaderLibraryBinding
import it.ondamusica.app.databinding.LayoutInfoBinding
import it.ondamusica.app.databinding.LayoutPlayerBinding
import it.ondamusica.app.databinding.LayoutQueueBinding
import it.ondamusica.app.databinding.LayoutSettingsBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlinx.coroutines.withContext
import java.text.Collator
import java.util.Locale
import kotlin.math.abs
import kotlin.random.Random

/**
 * Unica schermata dell'app: libreria, player (copertina o testo), info brano e impostazioni.
 * Home e schermo spento: la musica continua. Indietro dalla libreria chiude l'app e ferma la musica.
 */
class MainActivity : ComponentActivity() {

    private enum class Tab { TRACKS, ALBUMS, ARTISTS, FAVORITES }

    private lateinit var b: ActivityMainBinding
    private lateinit var h: HeaderLibraryBinding
    private lateinit var p: LayoutPlayerBinding
    private lateinit var info: LayoutInfoBinding
    private lateinit var q: LayoutQueueBinding
    private lateinit var queueAdapter: QueueAdapter
    private lateinit var st: LayoutSettingsBinding
    private lateinit var prefs: Prefs
    private lateinit var rowAdapter: RowAdapter
    private lateinit var recentAdapter: RecentAdapter
    private lateinit var lyricsAdapter: LyricsAdapter
    private lateinit var chips: Map<Tab, TextView>

    private var tab = Tab.TRACKS
    private var openGroup: Row.Group? = null
    private var groupLabel = ""
    private var query = ""
    private var tracks: List<Track> = emptyList()
    private var loading = false
    private var permissionRequested = false
    private var restoreChecked = false
    private var queueDragging = false

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private var currentTrack: Track? = null
    private var currentLyrics: Lyrics? = null
    private var lyricsJob: Job? = null
    private var enrichJob: Job? = null
    private var tickJob: Job? = null
    private var reloadJob: Job? = null
    private var playerColor = 0
    private var lyricsMode = false
    private var userScrollUntil = 0L
    private var seeking = false
    private var infoTrack: Track? = null
    private var toast: Toast? = null

    private val miniBg = GradientDrawable()
    private val cardBg = GradientDrawable()
    private val sheetBg = GradientDrawable()

    private val libraryObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = scheduleReload()
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) loadLibrary() else showPermission()
        }

    /** Brano in attesa della conferma di eliminazione da parte di Android. */
    private var pendingDelete: Track? = null

    private val deleteLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            val t = pendingDelete
            pendingDelete = null
            if (t == null || result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
            // Android 11+: il sistema ha già cancellato il file. Android 10: ora si può cancellare.
            if (Build.VERSION.SDK_INT >= 30) onDeleted(t) else deleteNow(t)
        }

    /** Cosa fare dopo la risposta al permesso di scrittura (solo Android 8-9). */
    private var afterWritePermission: ((Boolean) -> Unit)? = null

    private val writePermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val action = afterWritePermission
            afterWritePermission = null
            action?.invoke(granted)
        }

    /** Modifica di titolo e artista in attesa del permesso di Android per scrivere nel file. */
    private class TagEdit(val track: Track, val title: String, val artist: String)

    private var pendingTagEdit: TagEdit? = null

    private val tagWriteLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            val edit = pendingTagEdit ?: return@registerForActivityResult
            if (result.resultCode == Activity.RESULT_OK) {
                writeTags(edit)
            } else {
                pendingTagEdit = null
                showToast(getString(R.string.fix_denied))
                refreshOnline(edit.track)
            }
        }

    // Serve solo a mostrare i comandi nella notifica (Android 13+): la musica suona comunque.
    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val playerListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_TIMELINE_CHANGED)) {
                onTrackChanged()
            }
            updateControls()
            if (q.queueRoot.isVisible && !queueDragging &&
                events.containsAny(
                    Player.EVENT_TIMELINE_CHANGED,
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                )
            ) {
                refreshQueue(scrollToCurrent = false)
            }
        }

        override fun onPlayerError(error: PlaybackException) = showToast(getString(R.string.error_play))
    }

    // ================================================================== ciclo di vita

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        p = b.player
        info = b.info
        q = b.queuePanel
        st = b.settingsPanel
        prefs = Prefs(this)
        playerColor = ContextCompat.getColor(this, R.color.player_bg)

        setupLibrary()
        setupPlayer()
        setupQueue()
        setupInfo()
        setupSettings()
        setPlayerColor(playerColor)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = goBack()
        })

        lifecycleScope.launch {
            Store.changes.collect { key -> onStoreChanged(key) }
        }

        contentResolver.registerContentObserver(MusicLibrary.collection(), true, libraryObserver)

        if (MusicLibrary.hasPermission(this)) loadLibrary() else showPermission()

        if (System.currentTimeMillis() - prefs.lastUpdateCheck > 24L * 3600 * 1000) checkUpdates(silent = true)
    }

    override fun onStart() {
        super.onStart()
        if (!loading && tracks.isEmpty() && MusicLibrary.hasPermission(this)) loadLibrary()

        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        controllerFuture = future
        future.addListener({
            if (controllerFuture !== future) return@addListener
            val c: MediaController = (
                try {
                    future.get()
                } catch (e: Exception) {
                    null
                }
                ) ?: return@addListener
            controller = c
            c.addListener(playerListener)
            tryRestore()
            onTrackChanged()
            updateControls()
        }, ContextCompat.getMainExecutor(this))

        tickJob?.cancel()
        tickJob = lifecycleScope.launch {
            while (isActive) {
                tick()
                delay(if (p.playerRoot.isVisible && lyricsMode) 100L else 400L)
            }
        }
    }

    override fun onStop() {
        b.root.keepScreenOn = false
        tickJob?.cancel()
        tickJob = null
        // Impostazione "Continua con il tasto Home" spenta: la musica si mette in pausa
        if (!prefs.continueOnHome && !isChangingConfigurations && !isFinishing) controller?.pause()
        controller?.removeListener(playerListener)
        controller = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        super.onStop()
    }

    override fun onDestroy() {
        contentResolver.unregisterContentObserver(libraryObserver)
        super.onDestroy()
    }

    /** Indietro: chiude i pannelli uno alla volta; dalla libreria chiude l'app. */
    private fun goBack() {
        when {
            st.settingsRoot.isVisible -> st.settingsRoot.isVisible = false
            info.infoRoot.isVisible -> info.infoRoot.isVisible = false
            q.queueRoot.isVisible -> hideQueue()
            p.playerRoot.isVisible -> closePlayer()
            openGroup != null -> closeGroup()
            query.isNotEmpty() -> b.searchInput.setText("")
            else -> {
                if (prefs.stopOnClose) {
                    controller?.run {
                        pause()
                        stop()
                        clearMediaItems()
                    }
                }
                finish()
            }
        }
    }

    // ================================================================== libreria

    private fun setupLibrary() {
        // Il LayoutManager va impostato prima di creare l'intestazione dentro la lista
        b.list.layoutManager = LinearLayoutManager(this)
        h = HeaderLibraryBinding.inflate(layoutInflater, b.list, false)
        rowAdapter = RowAdapter(lifecycleScope, ::onSongClicked, ::showGroup, ::showSongMenu)
        b.list.adapter = ConcatAdapter(HeaderAdapter(h.root), rowAdapter)
        b.list.itemAnimator = null

        recentAdapter = RecentAdapter(lifecycleScope) { t ->
            // La coda è tutta la libreria a partire da quel brano, così "successivo" funziona
            val index = tracks.indexOfFirst { it.id == t.id }
            if (index >= 0) {
                playTracks(tracks, index, getString(R.string.queue_from_tracks))
            } else {
                playTracks(listOf(t), 0, getString(R.string.recent))
            }
        }
        h.recentList.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        h.recentList.adapter = recentAdapter
        h.recentList.itemAnimator = null

        chips = linkedMapOf(
            Tab.TRACKS to b.chipTracks,
            Tab.ALBUMS to b.chipAlbums,
            Tab.ARTISTS to b.chipArtists,
            Tab.FAVORITES to b.chipFavorites,
        )
        chips.forEach { (t, view) -> view.setOnClickListener { selectTab(t) } }
        chips.forEach { (t, view) -> view.isSelected = t == tab }

        b.searchInput.doAfterTextChanged { text ->
            val q = text?.toString().orEmpty()
            if (q != query) {
                query = q
                b.searchClear.isVisible = q.isNotEmpty()
                refreshList()
            }
        }
        b.searchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                hideKeyboard()
                true
            } else {
                false
            }
        }
        b.searchClear.setOnClickListener { b.searchInput.setText("") }
        h.listBack.setOnClickListener { closeGroup() }
        h.shuffleAll.setOnClickListener { shuffleAll() }
        b.settingsButton.setOnClickListener { showSettings() }

        miniBg.cornerRadius = Ui.dp(this, 16).toFloat()
        b.miniPlayer.background = miniBg
        Ui.roundCorners(b.miniCover, Ui.dp(this, 8).toFloat())
        b.miniPlayer.setOnClickListener { openPlayer() }
        b.miniPlay.setOnClickListener { togglePlay() }
    }

    private fun selectTab(t: Tab) {
        openGroup = null
        tab = t
        chips.forEach { (k, v) -> v.isSelected = k == t }
        refreshList()
        b.list.scrollToPosition(0)
    }

    private fun loadLibrary(quiet: Boolean = false) {
        if (loading) return
        if (!quiet && tracks.isEmpty()) showMessage(getString(R.string.loading))
        lifecycleScope.launch { loadLibraryNow() }
    }

    private suspend fun loadLibraryNow() {
        if (loading) return
        loading = true
        run {
            val list = try {
                MusicLibrary.load(
                    this@MainActivity,
                    getString(R.string.unknown_artist),
                    getString(R.string.unknown_album),
                    prefs.minSeconds * 1000L,
                )
            } catch (e: Exception) {
                emptyList()
            }
            loading = false
            tracks = list
            openGroup = openGroup?.let { g -> g.copy(tracks = g.tracks.mapNotNull { MusicLibrary.find(it.id) }) }
            refreshList()
            refreshRecent()
            tryRestore()
            onTrackChanged()
            startEnrichment()
        }
    }

    private fun scheduleReload() {
        if (!MusicLibrary.hasPermission(this)) return
        reloadJob?.cancel()
        reloadJob = lifecycleScope.launch {
            delay(2_000)
            loadLibrary(quiet = true)
        }
    }

    /** In sottofondo, un brano alla volta: copertine, info e (per il brano in ascolto) testi. */
    private fun startEnrichment() {
        enrichJob?.cancel()
        val snapshot = tracks
        enrichJob = lifecycleScope.launch {
            delay(1_500)
            for (t in snapshot) {
                if (!isActive) break
                try {
                    Enricher.ensure(this@MainActivity, t, prefs.downloadsAllowed())
                } catch (e: Exception) {
                    // si riprova al prossimo avvio
                }
            }
        }
    }

    private fun countText(n: Int): String =
        if (n == 1) getString(R.string.one_track) else getString(R.string.n_tracks, n)

    private fun refreshList() {
        val q = Keys.fold(query.trim())
        fun matches(t: Track) = q.isEmpty() || t.searchText.contains(q)
        val favorites = prefs.favorites()
        rowAdapter.favorites = favorites
        val collator = Collator.getInstance(Locale.ITALIAN).apply { strength = Collator.PRIMARY }
        val group = openGroup

        val rows: List<Row>
        val title: String
        val count: String
        var empty = getString(R.string.empty_search)
        when {
            group != null -> {
                rows = group.tracks.filter(::matches).map { Row.Song(it) }
                title = group.title
                count = countText(rows.size)
            }
            tab == Tab.TRACKS -> {
                rows = tracks.filter(::matches).map { Row.Song(it) }
                title = getString(if (q.isEmpty()) R.string.all_tracks else R.string.results)
                count = countText(rows.size)
                if (q.isEmpty()) empty = getString(R.string.empty_library)
            }
            tab == Tab.FAVORITES -> {
                rows = tracks.filter { it.key in favorites && matches(it) }.map { Row.Song(it) }
                title = getString(R.string.tab_favorites)
                count = countText(rows.size)
                if (q.isEmpty()) empty = getString(R.string.empty_favorites)
            }
            tab == Tab.ALBUMS -> {
                rows = tracks.filter(::matches)
                    .groupBy { it.albumId }
                    .map { (id, list) ->
                        val sorted = list.sortedWith(compareBy<Track> { it.trackNumber }.thenBy { it.title })
                        val first = sorted.first()
                        Row.Group(
                            id = "album:$id",
                            title = first.album,
                            subtitle = getString(R.string.track_subtitle, first.artist, countText(list.size)),
                            cover = first,
                            tracks = sorted,
                        )
                    }
                    .sortedWith { a, c -> collator.compare(a.title, c.title) }
                title = getString(if (q.isEmpty()) R.string.tab_albums else R.string.results)
                count = getString(R.string.n_albums, rows.size)
            }
            else -> {
                rows = tracks.filter(::matches)
                    .groupBy { Keys.simple(it.artist) }
                    .map { (k, list) ->
                        val sorted = list.sortedWith { a, c ->
                            val byAlbum = collator.compare(a.album, c.album)
                            if (byAlbum != 0) byAlbum else a.trackNumber.compareTo(c.trackNumber)
                        }
                        Row.Group(
                            id = "artist:$k",
                            title = sorted.first().artist,
                            subtitle = countText(list.size),
                            cover = sorted.first(),
                            tracks = sorted,
                        )
                    }
                    .sortedWith { a, c -> collator.compare(a.title, c.title) }
                title = getString(if (q.isEmpty()) R.string.tab_artists else R.string.results)
                count = getString(R.string.n_artists, rows.size)
            }
        }
        rowAdapter.submit(rows)
        rowAdapter.setCurrent(currentTrack?.id ?: -1L)
        h.listTitle.text = title
        h.listCount.text = count
        h.listBack.isVisible = group != null
        refreshRecentVisibility()

        if (!MusicLibrary.hasPermission(this)) return
        if (rows.isEmpty() && !loading) {
            showMessage(empty)
        } else {
            b.emptyState.isVisible = false
            b.list.isVisible = true
        }
    }

    private fun onSongClicked(row: Row.Song) {
        val list = rowAdapter.rows.filterIsInstance<Row.Song>().map { it.track }
        val index = list.indexOfFirst { it.id == row.track.id }.coerceAtLeast(0)
        val group = openGroup
        if (group == null && query.isNotEmpty()) {
            // Brano cercato: parte quello, poi il resto della libreria in ordine casuale
            val rest = tracks.filter { it.id != row.track.id }.shuffled()
            playTracks(listOf(row.track) + rest, 0, getString(R.string.queue_from_search_shuffle))
            return
        }
        val label = when {
            group != null -> groupLabel
            tab == Tab.FAVORITES -> getString(R.string.queue_from_favorites)
            else -> getString(R.string.queue_from_tracks)
        }
        playTracks(list, index, label)
    }

    /** Pulsante "Casuale": i brani della lista mostrata, in ordine casuale. */
    private fun shuffleAll() {
        val c = controller ?: return
        val list = rowAdapter.rows.flatMap { r ->
            when (r) {
                is Row.Song -> listOf(r.track)
                is Row.Group -> r.tracks
            }
        }.distinctBy { it.id }
        if (list.isEmpty()) return
        c.shuffleModeEnabled = true
        playTracks(list, Random.nextInt(list.size), getString(R.string.queue_from_shuffle, h.listTitle.text))
    }

    private fun showGroup(group: Row.Group) {
        openGroup = group
        groupLabel = if (group.id.startsWith("album:")) {
            getString(R.string.queue_from_album, group.title)
        } else {
            getString(R.string.queue_from_artist, group.title)
        }
        b.searchInput.setText("")
        refreshList()
        b.list.scrollToPosition(0)
    }

    private fun closeGroup() {
        openGroup = null
        refreshList()
    }

    private fun refreshRecent() {
        recentAdapter.submit(prefs.recent().mapNotNull { MusicLibrary.find(it) })
        refreshRecentVisibility()
    }

    private fun refreshRecentVisibility() {
        h.recentSection.isVisible = tab == Tab.TRACKS && openGroup == null && query.isEmpty() &&
            recentAdapter.itemCount > 0
    }

    private fun showMessage(text: String) {
        b.list.isVisible = false
        b.emptyState.isVisible = true
        b.emptyTitle.isVisible = false
        b.emptyButton.isVisible = false
        b.emptyText.text = text
    }

    private fun showPermission() {
        b.list.isVisible = false
        h.recentSection.isVisible = false
        b.emptyState.isVisible = true
        b.emptyTitle.isVisible = true
        b.emptyTitle.text = getString(R.string.permission_title)
        b.emptyText.text = getString(R.string.permission_text)
        b.emptyButton.isVisible = true
        val permission = MusicLibrary.permission()
        // Rifiutato per sempre: si può solo andare nelle impostazioni di Android
        val blocked = permissionRequested && !shouldShowRequestPermissionRationale(permission)
        b.emptyButton.text = getString(if (blocked) R.string.permission_settings else R.string.permission_button)
        b.emptyButton.setOnClickListener {
            if (blocked) {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                )
            } else {
                permissionRequested = true
                permissionLauncher.launch(permission)
            }
        }
    }

    private fun onStoreChanged(key: String) {
        CoverLoader.invalidate(key)
        rowAdapter.refreshKey(key)
        recentAdapter.refreshKey(key)
        val t = currentTrack
        if (t != null && t.key == key) bindNowPlaying(t)
        val shown = infoTrack
        if (shown != null && shown.key == key && info.infoRoot.isVisible) fillInfo(shown)
    }

    // ================================================================== riproduzione

    private fun mediaItem(t: Track): MediaItem = t.toMediaItem(this)

    private fun playTracks(list: List<Track>, index: Int, label: String) {
        val c = controller ?: return
        if (list.isEmpty()) return
        askNotificationPermission()
        p.playerContext.text = label
        ResumeStore.saveLabel(this, label)
        c.setMediaItems(list.map(::mediaItem), index.coerceIn(0, list.size - 1), 0L)
        c.prepare()
        c.play()
        hideKeyboard()
        openPlayerWhenReady = true
    }

    /**
     * All'apertura dell'app: se non suona niente, ricarica l'ultima coda al punto in cui eri, in pausa.
     * Serve sia il collegamento al player sia la libreria caricata.
     */
    private fun tryRestore() {
        if (restoreChecked) return
        val c = controller ?: return
        if (loading || tracks.isEmpty()) return
        restoreChecked = true
        if (c.mediaItemCount > 0) return
        val state = ResumeStore.load(this) ?: return

        val items = ArrayList<Track>(state.ids.size)
        var index = -1
        var foundBefore = 0
        state.ids.forEachIndexed { i, id ->
            val t = MusicLibrary.find(id) ?: return@forEachIndexed
            if (i == state.index) index = items.size
            if (i < state.index) foundBefore++
            items += t
        }
        if (items.isEmpty()) return
        val currentFound = index >= 0
        if (!currentFound) index = foundBefore.coerceAtMost(items.size - 1)
        val current = items[index]
        // Brano cancellato o quasi finito: si riparte dall'inizio
        val position = if (currentFound && state.positionMs < current.durationMs - 3_000) state.positionMs else 0L

        p.playerContext.text = state.label.ifEmpty { getString(R.string.queue_from_tracks) }
        c.shuffleModeEnabled = state.shuffle
        c.repeatMode = state.repeatMode
        c.setMediaItems(items.map(::mediaItem), index, position)
        c.pause()
        c.prepare()
    }

    /** Il player si apre appena il nuovo brano è caricato. */
    private var openPlayerWhenReady = false

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33 || prefs.notificationAsked) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        prefs.notificationAsked = true
        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun togglePlay() {
        val c = controller ?: return
        when {
            c.playbackState == Player.STATE_IDLE && c.mediaItemCount > 0 -> {
                c.prepare()
                c.play()
            }
            c.playbackState == Player.STATE_ENDED -> {
                c.seekToDefaultPosition(0)
                c.play()
            }
            c.playWhenReady -> c.pause()
            else -> c.play()
        }
    }

    private fun onTrackChanged() {
        val c = controller
        val id = c?.currentMediaItem?.mediaId?.toLongOrNull()
        val t = id?.let { MusicLibrary.find(it) }
        rowAdapter.setCurrent(t?.id ?: -1L)
        b.miniPlayer.isVisible = t != null
        if (t == null) {
            currentTrack = null
            if (p.playerRoot.isVisible) closePlayer()
            return
        }
        val changed = t.id != currentTrack?.id
        currentTrack = t
        if (openPlayerWhenReady) {
            openPlayerWhenReady = false
            openPlayer()
        }
        if (!changed) return
        prefs.addRecent(t.id)
        refreshRecent()
        bindNowPlaying(t)
        loadLyrics(t)
        lifecycleScope.launch {
            try {
                Enricher.ensure(this@MainActivity, t, prefs.downloadsAllowed())
            } catch (e: Exception) {
                // riprova al prossimo ascolto
            }
        }
    }

    private fun bindNowPlaying(t: Track) {
        b.miniTitle.text = t.title
        b.miniArtist.text = t.artist
        CoverLoader.bind(lifecycleScope, b.miniCover, b.miniCoverPh, t, Ui.dp(this, 48))

        p.playerTitle.text = t.title
        p.playerTitle.isSelected = true // titoli lunghi che scorrono
        p.playerArtist.text = t.artist
        p.lyricsSongTitle.text = t.title
        p.lyricsSongArtist.text = t.artist
        updateFavIcon(t)
        val px = Ui.dp(this, 360).coerceAtMost(1000)
        CoverLoader.bind(lifecycleScope, p.playerCover, p.playerCoverPh, t, px) { bitmap ->
            if (currentTrack?.id == t.id) applyPalette(bitmap, t)
        }
    }

    private fun updateFavIcon(t: Track) {
        val fav = prefs.isFavorite(t.key)
        p.playerFav.setImageResource(if (fav) R.drawable.ic_heart else R.drawable.ic_heart_border)
    }

    private fun toggleFavorite() {
        currentTrack?.let { toggleFavorite(it) }
    }

    private fun toggleFavorite(t: Track) {
        prefs.toggleFavorite(t.key)
        currentTrack?.let { if (it.key == t.key) updateFavIcon(it) }
        rowAdapter.favorites = prefs.favorites()
        if (tab == Tab.FAVORITES && openGroup == null) refreshList() else rowAdapter.refreshKey(t.key)
    }

    /** Schermo sempre acceso solo mentre il testo sincronizzato scorre davanti a te. */
    private fun updateKeepScreenOn() {
        val c = controller
        val on = !isFinishing && lyricsMode && p.playerRoot.isVisible &&
            !q.queueRoot.isVisible && !info.infoRoot.isVisible && !st.settingsRoot.isVisible &&
            currentLyrics?.synced == true && c != null && c.isPlaying
        if (b.root.keepScreenOn != on) b.root.keepScreenOn = on
    }

    private fun updateControls() {
        updateKeepScreenOn()
        val c = controller
        val playing = c != null && c.playWhenReady &&
            c.playbackState != Player.STATE_ENDED && c.playbackState != Player.STATE_IDLE
        val icon = if (playing) R.drawable.ic_pause else R.drawable.ic_play
        val label = getString(if (playing) R.string.pause else R.string.play)
        p.playButton.setImageResource(icon)
        p.playButton.contentDescription = label
        b.miniPlay.setImageResource(icon)
        b.miniPlay.contentDescription = label
        if (c == null) return

        val on = ContextCompat.getColor(this, R.color.accent)
        val off = Color.argb(200, 255, 255, 255)
        p.shuffleButton.setColorFilter(if (c.shuffleModeEnabled) on else off)
        when (c.repeatMode) {
            Player.REPEAT_MODE_ONE -> {
                p.repeatButton.setImageResource(R.drawable.ic_repeat_one)
                p.repeatButton.setColorFilter(on)
            }
            Player.REPEAT_MODE_ALL -> {
                p.repeatButton.setImageResource(R.drawable.ic_repeat)
                p.repeatButton.setColorFilter(on)
            }
            else -> {
                p.repeatButton.setImageResource(R.drawable.ic_repeat)
                p.repeatButton.setColorFilter(off)
            }
        }
        b.miniPlayer.isVisible = currentTrack != null && c.mediaItemCount > 0
    }

    /** Avanzamento, tempi e riga del testo. */
    private fun tick() {
        updateKeepScreenOn()
        val c = controller ?: return
        val t = currentTrack ?: return
        val pos = c.currentPosition.coerceAtLeast(0L)
        val dur = c.duration.takeIf { it > 0 } ?: t.durationMs
        if (p.playerRoot.isVisible && !seeking && dur > 0) {
            p.seek.progress = (pos * 1000 / dur).toInt().coerceIn(0, 1000)
            // Si ridisegna solo se il testo cambia (meno lavoro e meno batteria)
            val posText = Ui.time(pos)
            if (p.timePos.text.toString() != posText) p.timePos.text = posText
            val durText = Ui.time(dur)
            if (p.timeDur.text.toString() != durText) p.timeDur.text = durText
        }
        val ly = currentLyrics ?: return
        if (!ly.synced) return
        val idx = ly.indexAt(pos + 150)
        if (lyricsAdapter.setCurrent(idx)) {
            p.lyricsCardLine.text = if (idx >= 0) ly.lines[idx].text.ifEmpty { "♪" } else ly.lines.firstOrNull()?.text.orEmpty()
            if (lyricsMode && p.playerRoot.isVisible && SystemClock.uptimeMillis() > userScrollUntil) {
                scrollLyricsTo(idx, smooth = true)
            }
        }
    }

    // ================================================================== player

    private fun setupPlayer() {
        Ui.roundCorners(p.playerCover, Ui.dp(this, 20).toFloat())
        Ui.roundCorners(p.playerCoverPh, Ui.dp(this, 20).toFloat())
        cardBg.cornerRadius = Ui.dp(this, 16).toFloat()
        p.lyricsCard.background = cardBg

        p.playerClose.setOnClickListener { closePlayer() }
        p.playerInfo.setOnClickListener { currentTrack?.let(::showInfo) }
        p.playButton.setOnClickListener { togglePlay() }
        p.prevButton.setOnClickListener { controller?.seekToPrevious() }
        setupPlayerGestures()
        p.nextButton.setOnClickListener { goNext() }
        p.shuffleButton.setOnClickListener {
            controller?.let { it.shuffleModeEnabled = !it.shuffleModeEnabled }
        }
        p.repeatButton.setOnClickListener {
            controller?.let {
                it.repeatMode = when (it.repeatMode) {
                    Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                    Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                    else -> Player.REPEAT_MODE_OFF
                }
            }
        }
        p.playerFav.setOnClickListener { toggleFavorite() }
        p.lyricsCard.setOnClickListener { setLyricsMode(true) }
        p.toggleLyrics.setOnClickListener { setLyricsMode(!lyricsMode) }
        p.queueButton.setOnClickListener { showQueue() }
        p.lyricsRetry.setOnClickListener { currentTrack?.let { retryLyrics(it) } }

        p.seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val dur = durationMs()
                if (dur > 0) p.timePos.text = Ui.time(dur * progress / 1000)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {
                seeking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar) {
                seeking = false
                val dur = durationMs()
                if (dur > 0) controller?.seekTo(dur * seekBar.progress / 1000)
            }
        })

        lyricsAdapter = LyricsAdapter { line ->
            controller?.seekTo(line.timeMs)
            userScrollUntil = 0L
        }
        p.lyricsList.layoutManager = LinearLayoutManager(this)
        p.lyricsList.adapter = lyricsAdapter
        p.lyricsList.itemAnimator = null
        p.lyricsList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                // Se scorri il testo a mano, per qualche secondo non lo riporto alla riga cantata
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) userScrollUntil = SystemClock.uptimeMillis() + 4_000
            }
        })
    }

    private fun goNext() {
        val c = controller ?: return
        if (c.hasNextMediaItem() || c.mediaItemCount <= 1) {
            c.seekToNext()
        } else {
            // Fine della coda: si riparte dal primo brano
            val first = c.currentTimeline.getFirstWindowIndex(c.shuffleModeEnabled)
            c.seekToDefaultPosition(if (first == C.INDEX_UNSET) 0 else first)
        }
    }

    /** Con il gesto si passa sempre al brano prima (il pulsante invece, dopo 3 secondi, riavvolge). */
    private fun goPreviousTrack() {
        val c = controller ?: return
        if (c.hasPreviousMediaItem()) c.seekToPreviousMediaItem() else c.seekTo(0L)
    }

    /**
     * Gesti sulla copertina: scorri a sinistra = brano successivo, a destra = precedente,
     * trascina verso il basso = chiudi il player.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun setupPlayerGestures() {
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        val density = resources.displayMetrics.density
        var downX = 0f
        var downY = 0f
        var mode = 0 // 0 = da decidere, 1 = orizzontale, 2 = verso il basso
        var tracker: VelocityTracker? = null

        p.artPanel.setOnTouchListener { _, e ->
            val dx = e.rawX - downX
            val dy = e.rawY - downY
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    mode = 0
                    tracker?.recycle()
                    tracker = VelocityTracker.obtain().also { it.addMovement(e) }
                }
                MotionEvent.ACTION_MOVE -> {
                    tracker?.addMovement(e)
                    if (mode == 0) {
                        if (abs(dx) > slop && abs(dx) > abs(dy)) {
                            mode = 1
                        } else if (dy > slop && dy > abs(dx)) {
                            mode = 2
                        }
                    }
                    when (mode) {
                        1 -> {
                            p.coverFrame.translationX = dx
                            p.coverFrame.alpha = 1f - (abs(dx) / p.coverFrame.width.coerceAtLeast(1)).coerceAtMost(0.6f)
                        }
                        2 -> p.playerRoot.translationY = dy.coerceAtLeast(0f)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val vt = tracker
                    vt?.addMovement(e)
                    vt?.computeCurrentVelocity(1000)
                    val vx = vt?.xVelocity ?: 0f
                    val vy = vt?.yVelocity ?: 0f
                    vt?.recycle()
                    tracker = null
                    val cancelled = e.actionMasked == MotionEvent.ACTION_CANCEL
                    when (mode) {
                        1 -> {
                            val far = abs(dx) > p.coverFrame.width / 4f || abs(vx) > 900 * density
                            if (!cancelled && far && controller != null) {
                                swipeCover(next = dx < 0)
                            } else {
                                p.coverFrame.animate().translationX(0f).alpha(1f).setDuration(160).start()
                            }
                        }
                        2 -> {
                            val far = dy > p.playerRoot.height / 5f || vy > 1200 * density
                            if (!cancelled && far) {
                                closePlayer()
                            } else {
                                p.playerRoot.animate().translationY(0f).setDuration(160).start()
                            }
                        }
                    }
                    mode = 0
                }
            }
            true
        }
    }

    /** La copertina esce di lato, cambia brano, quella nuova entra dall'altra parte. */
    private fun swipeCover(next: Boolean) {
        val w = p.coverFrame.width.toFloat().coerceAtLeast(1f)
        val out = if (next) -w else w
        p.coverFrame.animate().translationX(out).alpha(0f).setDuration(140).withEndAction {
            if (next) goNext() else goPreviousTrack()
            p.coverFrame.translationX = -out / 2
            p.coverFrame.animate().translationX(0f).alpha(1f).setDuration(200).start()
        }.start()
    }

    private fun durationMs(): Long =
        controller?.duration?.takeIf { it > 0 } ?: currentTrack?.durationMs ?: 0L

    private fun openPlayer() {
        if (currentTrack == null || p.playerRoot.isVisible) return
        hideKeyboard()
        p.playerRoot.isVisible = true
        p.playerRoot.translationY = resources.displayMetrics.heightPixels * 0.25f
        p.playerRoot.alpha = 0f
        p.playerRoot.animate().translationY(0f).alpha(1f).setDuration(220).start()
        setBarsColor(playerColor)
        tick()
        if (lyricsMode) scrollLyricsTo(lyricsAdapter.current, smooth = false)
        updateKeepScreenOn()
    }

    private fun closePlayer() {
        if (!p.playerRoot.isVisible) return
        p.playerRoot.animate().translationY(resources.displayMetrics.heightPixels * 0.25f).alpha(0f)
            .setDuration(180)
            .withEndAction {
                p.playerRoot.isVisible = false
                p.playerRoot.translationY = 0f
                p.playerRoot.alpha = 1f
                p.coverFrame.translationX = 0f
                p.coverFrame.alpha = 1f
            }
            .start()
        setBarsColor(ContextCompat.getColor(this, R.color.bg))
        b.root.keepScreenOn = false
    }

    @Suppress("DEPRECATION")
    private fun setBarsColor(color: Int) {
        window.statusBarColor = color
        window.navigationBarColor = color
    }

    private fun setLyricsMode(on: Boolean) {
        lyricsMode = on
        p.artPanel.isVisible = !on
        p.lyricsPanel.isVisible = on
        p.lyricsCard.isVisible = !on
        p.toggleLyrics.text = getString(if (on) R.string.cover_button else R.string.lyrics_button)
        val icon = ContextCompat.getDrawable(this, if (on) R.drawable.ic_album else R.drawable.ic_lyrics)?.mutate()
        icon?.setTint(ContextCompat.getColor(this, R.color.text_primary))
        p.toggleLyrics.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, null, null, null)
        if (on) {
            userScrollUntil = 0L
            p.lyricsList.post { scrollLyricsTo(lyricsAdapter.current, smooth = false) }
        }
        updateKeepScreenOn()
    }

    private fun scrollLyricsTo(index: Int, smooth: Boolean) {
        val lm = p.lyricsList.layoutManager as? LinearLayoutManager ?: return
        if (index < 0) {
            lm.scrollToPositionWithOffset(0, 0)
            return
        }
        if (!smooth) {
            lm.scrollToPositionWithOffset(index, p.lyricsList.height / 4)
            return
        }
        val scroller = object : LinearSmoothScroller(this) {
            override fun calculateDtToFit(viewStart: Int, viewEnd: Int, boxStart: Int, boxEnd: Int, snapPreference: Int): Int =
                (boxStart + (boxEnd - boxStart) / 4) - viewStart

            override fun calculateSpeedPerPixel(displayMetrics: DisplayMetrics): Float = 70f / displayMetrics.densityDpi
        }
        scroller.targetPosition = index
        lm.startSmoothScroll(scroller)
    }

    /** Colore del player preso dalla copertina, scurito quanto basta per leggere bene il testo bianco. */
    private fun applyPalette(bitmap: Bitmap?, t: Track) {
        val base = ContextCompat.getColor(this, R.color.player_bg)
        if (bitmap == null) {
            setPlayerColor(base)
            return
        }
        lifecycleScope.launch {
            val color = withContext(Dispatchers.Default) {
                try {
                    val pal = Palette.from(bitmap).maximumColorCount(16).generate()
                    val c = pal.darkMutedSwatch?.rgb ?: pal.mutedSwatch?.rgb
                        ?: pal.darkVibrantSwatch?.rgb ?: pal.dominantSwatch?.rgb ?: base
                    var dark = c
                    repeat(8) {
                        if (ColorUtils.calculateLuminance(dark) > 0.06) dark = ColorUtils.blendARGB(dark, Color.BLACK, 0.25f)
                    }
                    dark
                } catch (e: Exception) {
                    base
                }
            }
            if (currentTrack?.id == t.id) setPlayerColor(color)
        }
    }

    private fun setPlayerColor(color: Int) {
        playerColor = color
        p.playerRoot.setBackgroundColor(color)
        miniBg.setColor(color)
        cardBg.setColor(ColorUtils.blendARGB(color, Color.WHITE, 0.09f))
        sheetBg.setColor(ColorUtils.blendARGB(color, Color.WHITE, 0.05f))
        b.miniPlay.setColorFilter(color)
        if (p.playerRoot.isVisible) setBarsColor(color)
    }

    private fun setupQueue() {
        val r = Ui.dp(this, 24).toFloat()
        sheetBg.cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        q.queueSheet.background = sheetBg
        lateinit var touchHelper: ItemTouchHelper
        queueAdapter = QueueAdapter(
            lifecycleScope,
            onPlay = { e ->
                controller?.let {
                    it.seekToDefaultPosition(e.index)
                    it.play()
                }
            },
            onStartDrag = { holder -> touchHelper.startDrag(holder) },
        )
        touchHelper = ItemTouchHelper(QueueTouchCallback())
        touchHelper.attachToRecyclerView(q.queueList)
        q.queueList.layoutManager = LinearLayoutManager(this)
        q.queueList.adapter = queueAdapter
        q.queueList.itemAnimator = null
        q.queueScrim.setOnClickListener { hideQueue() }
        q.queueClose.setOnClickListener { hideQueue() }
        setupQueueDragDown()
    }

    /**
     * Trascinando verso il basso la maniglia/il titolo (o la lista quando è già in cima)
     * la coda segue il dito e, oltre un quarto di altezza, si chiude.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun setupQueueDragDown() {
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        val density = resources.displayMetrics.density
        var startY = 0f
        var tracker: VelocityTracker? = null

        fun begin(e: MotionEvent) {
            startY = e.rawY
            tracker?.recycle()
            tracker = VelocityTracker.obtain().also { it.addMovement(e) }
        }

        fun move(e: MotionEvent) {
            tracker?.addMovement(e)
            q.queueSheet.translationY = (e.rawY - startY).coerceAtLeast(0f)
        }

        fun end(e: MotionEvent) {
            val vt = tracker
            vt?.addMovement(e)
            vt?.computeCurrentVelocity(1000)
            val vy = vt?.yVelocity ?: 0f
            vt?.recycle()
            tracker = null
            val dragged = q.queueSheet.translationY
            if (e.actionMasked == MotionEvent.ACTION_UP && (dragged > q.queueSheet.height / 4f || vy > 1100 * density)) {
                hideQueue()
            } else {
                q.queueSheet.animate().translationY(0f).setDuration(160).start()
            }
        }

        // Maniglia e titolo
        var headerDragging = false
        var headerDownY = 0f
        q.queueHeader.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    headerDownY = e.rawY
                    headerDragging = false
                    begin(e)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!headerDragging && e.rawY - headerDownY > slop) {
                        headerDragging = true
                        startY = e.rawY
                    }
                    if (headerDragging) move(e) else tracker?.addMovement(e)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (headerDragging) end(e)
                    headerDragging = false
                }
            }
            true
        }

        // Lista già in cima: un trascinamento verso il basso sposta la coda invece di scorrere
        q.queueList.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            private var downX = 0f
            private var downY = 0f
            private var active = false

            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = e.rawX
                        downY = e.rawY
                        active = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = e.rawY - downY
                        val dx = e.rawX - downX
                        if (!queueDragging && dy > slop && dy > abs(dx) * 1.5f && !rv.canScrollVertically(-1)) {
                            active = true
                            begin(e)
                            return true
                        }
                    }
                }
                return false
            }

            override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {
                if (!active) return
                when (e.actionMasked) {
                    MotionEvent.ACTION_MOVE -> move(e)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        end(e)
                        active = false
                    }
                }
            }
        })
    }

    /** Trascina per riordinare (senza riproduzione casuale), scorri di lato per togliere. */
    private inner class QueueTouchCallback : ItemTouchHelper.Callback() {
        private var dragFrom = -1
        private var dragTo = -1

        override fun isLongPressDragEnabled(): Boolean = false

        override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
            super.onSelectedChanged(viewHolder, actionState)
            if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) queueDragging = true
        }

        override fun getMovementFlags(recyclerView: RecyclerView, holder: RecyclerView.ViewHolder): Int {
            val pos = holder.bindingAdapterPosition
            val entry = queueAdapter.entries.getOrNull(pos) ?: return 0
            val isCurrent = entry.index == queueAdapter.currentIndex
            // Il brano in ascolto resta fermo in cima
            val drag = if (isCurrent) 0 else ItemTouchHelper.UP or ItemTouchHelper.DOWN
            val swipe = if (isCurrent) 0 else ItemTouchHelper.START or ItemTouchHelper.END
            return makeMovementFlags(drag, swipe)
        }

        override fun onMove(
            recyclerView: RecyclerView,
            from: RecyclerView.ViewHolder,
            to: RecyclerView.ViewHolder,
        ): Boolean {
            val a = from.bindingAdapterPosition
            val b = to.bindingAdapterPosition
            if (a == RecyclerView.NO_POSITION || b == RecyclerView.NO_POSITION) return false
            if (a == 0 || b == 0) return false // niente sopra il brano in ascolto
            if (dragFrom < 0) dragFrom = a
            dragTo = b
            queueAdapter.moveLocal(a, b)
            return true
        }

        override fun onSwiped(holder: RecyclerView.ViewHolder, direction: Int) {
            val pos = holder.bindingAdapterPosition
            val entry = queueAdapter.entries.getOrNull(pos) ?: return
            queueAdapter.removeLocal(pos)
            controller?.removeMediaItem(entry.index)
            showToast(getString(R.string.queue_removed))
        }

        override fun clearView(recyclerView: RecyclerView, holder: RecyclerView.ViewHolder) {
            super.clearView(recyclerView, holder)
            val from = dragFrom
            val to = dragTo
            dragFrom = -1
            dragTo = -1
            queueDragging = false
            if (from < 0 || to < 0 || from == to) return
            val c = controller ?: return
            if (c.shuffleModeEnabled) {
                // Casuale attiva: la lista mostrata È l'ordine casuale, quindi si salva quello
                val order = (queuePrefix + queueAdapter.entries.map { it.index }).toIntArray()
                c.sendCustomCommand(
                    SessionCommand(PlaybackService.CMD_SHUFFLE_ORDER, Bundle.EMPTY),
                    Bundle().apply { putIntArray(PlaybackService.KEY_ORDER, order) },
                )
            } else {
                // Senza casuale la riga N della lista è il brano in ascolto + N
                val base = queueAdapter.currentIndex
                c.moveMediaItem(base + from, base + to)
            }
        }
    }

    /** Coda nell'ordine di riproduzione (anche con la riproduzione casuale attiva). */
    /** Brani già suonati prima di quello in ascolto (non mostrati, servono per riordinare). */
    private var queuePrefix: List<Int> = emptyList()

    /** Coda da mostrare: il brano in ascolto e i successivi, nell'ordine in cui verranno suonati. */
    private fun queueEntries(): Pair<List<QueueEntry>, Int> {
        val c = controller ?: return emptyList<QueueEntry>() to -1
        val timeline = c.currentTimeline
        if (timeline.isEmpty) return emptyList<QueueEntry>() to -1
        val shuffle = c.shuffleModeEnabled
        val order = ArrayList<Int>(timeline.windowCount)
        var i = timeline.getFirstWindowIndex(shuffle)
        while (i != C.INDEX_UNSET && order.size < timeline.windowCount) {
            order += i
            i = timeline.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, shuffle)
        }
        val current = c.currentMediaItemIndex
        val currentPos = order.indexOf(current).coerceAtLeast(0)
        queuePrefix = order.take(currentPos)
        val entries = order.drop(currentPos).filter { it < c.mediaItemCount }.map { idx ->
            val item = c.getMediaItemAt(idx)
            val t = item.mediaId.toLongOrNull()?.let { MusicLibrary.find(it) }
            QueueEntry(
                index = idx,
                track = t,
                title = t?.title ?: item.mediaMetadata.title?.toString().orEmpty(),
                artist = t?.artist ?: item.mediaMetadata.artist?.toString().orEmpty(),
            )
        }
        return entries to current
    }

    private fun refreshQueue(scrollToCurrent: Boolean) {
        val (entries, current) = queueEntries()
        val upcoming = (entries.size - 1).coerceAtLeast(0)
        q.queueHint.text = getString(if (upcoming > 0) R.string.queue_hint else R.string.queue_upcoming_none)
        queueAdapter.submit(entries, current)
        val count = when (upcoming) {
            0 -> ""
            1 -> getString(R.string.queue_upcoming_one)
            else -> getString(R.string.queue_upcoming_n, upcoming)
        }
        q.queueContext.text = listOf(p.playerContext.text.toString(), count)
            .filter { it.isNotBlank() }
            .joinToString(" · ")
        if (scrollToCurrent) q.queueList.scrollToPosition(0)
    }


    private fun showQueue() {
        if (controller == null || q.queueRoot.isVisible) return
        refreshQueue(scrollToCurrent = true)
        q.queueRoot.isVisible = true
        updateKeepScreenOn()
        q.queueScrim.alpha = 0f
        q.queueScrim.animate().alpha(1f).setDuration(200).start()
        q.queueSheet.translationY = resources.displayMetrics.heightPixels.toFloat()
        q.queueSheet.animate().translationY(0f).setDuration(240).start()
    }

    private fun hideQueue() {
        if (!q.queueRoot.isVisible) return
        q.queueScrim.animate().alpha(0f).setDuration(180).start()
        q.queueSheet.animate().translationY(resources.displayMetrics.heightPixels.toFloat()).setDuration(200)
            .withEndAction {
                q.queueRoot.isVisible = false
                q.queueSheet.translationY = 0f
                updateKeepScreenOn()
            }
            .start()
    }

    // ================================================================== testi

    private fun loadLyrics(t: Track) {
        lyricsJob?.cancel()
        currentLyrics = null
        lyricsAdapter.submit(emptyList(), false)
        showLyricsMessage(getString(R.string.lyrics_searching), retry = false)
        p.lyricsCardLine.text = getString(R.string.lyrics_searching)
        p.lyricsBadge.isVisible = false
        p.lyricsHint.text = ""
        lyricsJob = lifecycleScope.launch {
            val allow = prefs.lyrics && prefs.downloadsAllowed()
            val result = try {
                LyricsRepo.get(this@MainActivity, t, allow)
            } catch (e: Exception) {
                LyricsRepo.Result.Offline
            }
            if (currentTrack?.id == t.id) applyLyrics(result)
        }
    }

    private fun retryLyrics(t: Track) {
        if (!prefs.manualAllowed()) {
            showToast(getString(R.string.refresh_offline))
            return
        }
        lyricsJob?.cancel()
        showLyricsMessage(getString(R.string.lyrics_searching), retry = false)
        lyricsJob = lifecycleScope.launch {
            val result = try {
                LyricsRepo.get(this@MainActivity, t, allowNetwork = true, force = true)
            } catch (e: Exception) {
                LyricsRepo.Result.Offline
            }
            if (currentTrack?.id == t.id) applyLyrics(result)
        }
    }

    private fun applyLyrics(result: LyricsRepo.Result) {
        when (result) {
            is LyricsRepo.Result.Found -> {
                val ly = result.lyrics
                if (ly.instrumental || ly.lines.isEmpty()) {
                    currentLyrics = null
                    lyricsAdapter.submit(emptyList(), false)
                    showLyricsMessage(getString(R.string.lyrics_instrumental), retry = false)
                    p.lyricsCardLine.text = getString(R.string.lyrics_instrumental)
                    return
                }
                currentLyrics = ly
                lyricsAdapter.submit(ly.lines, ly.synced)
                p.lyricsMessage.isVisible = false
                p.lyricsList.isVisible = true
                p.lyricsBadge.isVisible = true
                p.lyricsBadge.text = getString(if (ly.synced) R.string.synced else R.string.not_synced)
                p.lyricsHint.text = getString(
                    if (ly.synced) R.string.lyrics_source_synced else R.string.lyrics_source,
                    ly.source,
                )
                p.lyricsCardLine.text = if (ly.synced) {
                    ly.lines.firstOrNull { it.text.isNotEmpty() }?.text.orEmpty()
                } else {
                    getString(R.string.lyrics_tap)
                }
                tick()
                if (lyricsMode) p.lyricsList.post { scrollLyricsTo(lyricsAdapter.current, smooth = false) }
                updateKeepScreenOn()
            }
            LyricsRepo.Result.NotFound -> {
                currentLyrics = null
                showLyricsMessage(getString(R.string.lyrics_none), retry = true)
                p.lyricsCardLine.text = getString(R.string.lyrics_none)
            }
            LyricsRepo.Result.Offline -> {
                currentLyrics = null
                showLyricsMessage(getString(R.string.lyrics_offline), retry = true)
                p.lyricsCardLine.text = getString(R.string.lyrics_none)
            }
        }
    }

    private fun showLyricsMessage(text: String, retry: Boolean) {
        b.root.post { updateKeepScreenOn() }
        p.lyricsList.isVisible = false
        p.lyricsMessage.isVisible = true
        p.lyricsMessageText.text = text
        p.lyricsRetry.isVisible = retry
        p.lyricsBadge.isVisible = false
        p.lyricsHint.text = ""
    }

    // ================================================================== menu ed eliminazione

    /** Tenendo premuto un brano: info, preferiti, riproduci dopo, elimina. */
    private fun showSongMenu(t: Track) {
        val fav = prefs.isFavorite(t.key)
        val labels = arrayOf(
            getString(R.string.menu_info),
            getString(if (fav) R.string.menu_fav_remove else R.string.menu_fav_add),
            getString(R.string.menu_play_next),
            getString(R.string.delete_button),
        )
        AlertDialog.Builder(this)
            .setTitle(t.title)
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> showInfo(t)
                    1 -> toggleFavorite(t)
                    2 -> playNext(t)
                    3 -> askDelete(t)
                }
            }
            .show()
    }

    private fun playNext(t: Track) {
        val c = controller ?: return
        if (c.mediaItemCount == 0) {
            playTracks(listOf(t), 0, getString(R.string.queue_from_tracks))
            return
        }
        if (c.currentMediaItem?.mediaId == t.id.toString()) {
            showToast(getString(R.string.play_next_current))
            return
        }
        // Lo fa il servizio, che conosce l'ordine casuale vero della coda
        c.sendCustomCommand(
            SessionCommand(PlaybackService.CMD_PLAY_NEXT, Bundle.EMPTY),
            Bundle().apply { putLong(PlaybackService.KEY_ID, t.id) },
        )
        showToast(getString(R.string.play_next_done, t.title))
    }

    /**
     * Eliminazione definitiva del file.
     * Android 11+: conferma nella finestra di sistema. Android 8-10: conferma nostra
     * (e su Android 10, se serve, anche quella di sistema).
     */
    private fun askDelete(t: Track) {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                val request = MediaStore.createDeleteRequest(contentResolver, listOf(t.uri))
                pendingDelete = t
                deleteLauncher.launch(IntentSenderRequest.Builder(request.intentSender).build())
            } catch (e: Exception) {
                pendingDelete = null
                showToast(getString(R.string.delete_failed))
            }
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_title)
            .setMessage(getString(R.string.delete_text, t.title, t.artist))
            .setPositiveButton(R.string.delete_confirm) { _, _ -> deleteNow(t) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun deleteNow(t: Track) {
        if (Build.VERSION.SDK_INT <= 28 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            afterWritePermission = { granted ->
                if (granted) deleteNow(t) else showToast(getString(R.string.delete_permission))
            }
            writePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        try {
            val rows = contentResolver.delete(t.uri, null, null)
            if (rows > 0) onDeleted(t) else showToast(getString(R.string.delete_failed))
        } catch (e: SecurityException) {
            if (Build.VERSION.SDK_INT == 29 && e is RecoverableSecurityException) {
                pendingDelete = t
                deleteLauncher.launch(IntentSenderRequest.Builder(e.userAction.actionIntent.intentSender).build())
            } else {
                showToast(getString(R.string.delete_failed))
            }
        } catch (e: Exception) {
            showToast(getString(R.string.delete_failed))
        }
    }

    private fun onDeleted(t: Track) {
        // Via dalla coda di riproduzione (se è il brano in ascolto, parte il successivo)
        controller?.let { c ->
            for (i in c.mediaItemCount - 1 downTo 0) {
                if (c.getMediaItemAt(i).mediaId == t.id.toString()) c.removeMediaItem(i)
            }
        }
        prefs.removeFavorite(t.key)
        prefs.removeRecent(t.id)
        if (infoTrack?.id == t.id) info.infoRoot.isVisible = false
        tracks = tracks.filter { it.id != t.id }
        openGroup = openGroup?.let { g -> g.copy(tracks = g.tracks.filter { it.id != t.id }) }
        refreshList()
        refreshRecent()
        showToast(getString(R.string.delete_done))
        loadLibrary(quiet = true)
    }

    // ================================================================== info brano

    private fun setupInfo() {
        Ui.roundCorners(info.infoCover, Ui.dp(this, 16).toFloat())
        Ui.roundCorners(info.infoCoverPh, Ui.dp(this, 16).toFloat())
        info.infoBack.setOnClickListener { info.infoRoot.isVisible = false }
        info.infoRefresh.setOnClickListener { infoTrack?.let { refreshOnline(it) } }
        info.infoFix.setOnClickListener { infoTrack?.let { showFixDialog(it) } }
        info.infoDelete.setOnClickListener { infoTrack?.let { askDelete(it) } }
    }

    private fun showInfo(t: Track) {
        infoTrack = t
        info.infoRoot.isVisible = true
        info.infoRoot.scrollTo(0, 0)
        fillInfo(t)
    }

    private fun fillInfo(t: Track) {
        val none = getString(R.string.none)
        val ti = Store.readInfo(this, t.key) ?: TrackInfo()
        info.infoTitle.text = t.title
        info.infoArtist.text = t.artist
        info.infoAlbum.text = t.rawAlbum.ifEmpty { ti.album }.ifEmpty { none }
        info.infoYear.text = if (t.year > 0) t.year.toString() else ti.year.ifEmpty { none }
        info.infoGenre.text = ti.genre.ifEmpty { none }
        info.infoTrack.text = if (t.trackNumber > 0) t.trackNumber.toString() else ti.trackNo.ifEmpty { none }
        info.infoDuration.text = Ui.time(t.durationMs)
        info.infoFormat.text = formatName(t)
        info.infoFile.text = t.path?.removePrefix("/storage/emulated/0/") ?: t.uri.toString()

        val coverFile = Store.coverFile(this, t.key)
        info.infoSrcCover.text = when {
            ti.coverSource == Enricher.SRC_FILE -> getString(R.string.src_file)
            coverFile.exists() && ti.coverSource.isNotEmpty() -> ti.coverSource
            else -> getString(R.string.src_none)
        }
        info.infoSrcInfo.text = ti.infoSource.ifEmpty {
            if (t.rawAlbum.isNotEmpty()) getString(R.string.src_tags) else getString(R.string.src_none_m)
        }
        val ly = currentLyrics
        info.infoSrcLyrics.text = when {
            t.id == currentTrack?.id && ly != null -> ly.source
            Store.hasLyrics(this, t.key) -> getString(R.string.src_saved)
            else -> getString(R.string.src_none_m)
        }
        CoverLoader.bind(lifecycleScope, info.infoCover, info.infoCoverPh, t, Ui.dp(this, 128))

        // Bitrate letto dal file, senza bloccare l'interfaccia
        lifecycleScope.launch {
            val kbps = withContext(Dispatchers.IO) {
                val mmr = MediaMetadataRetriever()
                try {
                    mmr.setDataSource(this@MainActivity, t.uri)
                    mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull()?.div(1000)
                } catch (e: Exception) {
                    null
                } finally {
                    try {
                        mmr.release()
                    } catch (e: Exception) {
                        // niente da fare
                    }
                }
            }
            if (infoTrack?.id == t.id && kbps != null && kbps > 0) {
                info.infoFormat.text = getString(R.string.track_subtitle, formatName(t), "$kbps kbps")
            }
        }
    }

    private fun formatName(t: Track): String {
        val mime = t.mimeType.orEmpty().lowercase(Locale.ROOT)
        val ext = t.path?.substringAfterLast('.', "")?.uppercase(Locale.ROOT).orEmpty()
        return when {
            "mpeg" in mime || ext == "MP3" -> "MP3"
            "flac" in mime || ext == "FLAC" -> "FLAC"
            "ogg" in mime || "opus" in mime -> if (ext.isNotEmpty()) ext else "OGG"
            "wav" in mime -> "WAV"
            "mp4" in mime || "aac" in mime || "m4a" in mime -> if (ext.isNotEmpty()) ext else "M4A"
            ext.isNotEmpty() -> ext
            else -> mime.substringAfter('/').uppercase(Locale.ROOT).ifEmpty { "?" }
        }
    }

    private fun refreshOnline(t: Track) {
        if (!prefs.manualAllowed()) {
            showToast(getString(R.string.refresh_offline))
            return
        }
        showToast(getString(R.string.refreshing))
        lifecycleScope.launch {
            try {
                Enricher.ensure(this@MainActivity, t, allowNetwork = true, force = true)
                val ly = LyricsRepo.get(this@MainActivity, t, allowNetwork = true, force = true)
                if (currentTrack?.id == t.id) applyLyrics(ly)
            } catch (e: Exception) {
                // la rete può mancare: resta quanto già salvato
            }
            CoverLoader.invalidate(t.key)
            if (currentTrack?.id == t.id) bindNowPlaying(t)
            if (infoTrack?.id == t.id && info.infoRoot.isVisible) fillInfo(t)
            showToast(getString(R.string.refresh_done))
        }
    }

    private fun showFixDialog(t: Track) {
        val ti = Store.readInfo(this, t.key) ?: TrackInfo()
        val pad = Ui.dp(this, 20)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, Ui.dp(this@MainActivity, 8), pad, 0)
        }
        fun field(hint: Int, value: String) = EditText(this).apply {
            setHint(hint)
            setText(value)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setSingleLine(true)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
        }
        val titleField = field(R.string.info_fix_hint_title, ti.fixTitle.ifEmpty { t.title })
        val artistField = field(R.string.info_fix_hint_artist, ti.fixArtist.ifEmpty { t.rawArtist })
        box.addView(titleField)
        box.addView(artistField)
        AlertDialog.Builder(this)
            .setTitle(R.string.info_fix_title)
            .setMessage(if (TagWriter.supported(t)) getString(R.string.info_fix_message) else null)
            .setView(box)
            .setPositiveButton(R.string.info_fix_save) { _, _ ->
                val newTitle = Safety.cleanText(titleField.text.toString(), 200)
                val newArtist = Safety.cleanText(artistField.text.toString(), 200)
                if (newTitle.isEmpty()) return@setPositiveButton
                // Subito nell'app (copertina e testo si cercano con i nuovi dati)...
                Enricher.setFix(this, t, newTitle, newArtist)
                CoverLoader.invalidate(t.key)
                // ...e poi anche nel file, così resta dopo ogni aggiornamento
                if (TagWriter.supported(t)) {
                    askTagWrite(TagEdit(t, newTitle, newArtist))
                } else {
                    showToast(getString(R.string.fix_app_only))
                    refreshOnline(t)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Chiede ad Android il permesso di modificare il file (Android 11+ con una finestra di sistema). */
    private fun askTagWrite(edit: TagEdit) {
        pendingTagEdit = edit
        when {
            Build.VERSION.SDK_INT >= 30 -> try {
                val request = MediaStore.createWriteRequest(contentResolver, listOf(edit.track.uri))
                tagWriteLauncher.launch(IntentSenderRequest.Builder(request.intentSender).build())
            } catch (e: Exception) {
                pendingTagEdit = null
                showToast(getString(R.string.fix_write_failed))
                refreshOnline(edit.track)
            }
            Build.VERSION.SDK_INT <= 28 &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
                PackageManager.PERMISSION_GRANTED -> {
                afterWritePermission = { granted ->
                    if (granted) {
                        writeTags(edit)
                    } else {
                        pendingTagEdit = null
                        showToast(getString(R.string.fix_denied))
                        refreshOnline(edit.track)
                    }
                }
                writePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
            else -> writeTags(edit)
        }
    }

    private fun writeTags(edit: TagEdit) {
        showToast(getString(R.string.fix_writing))
        lifecycleScope.launch {
            val error: Exception? = withContext(Dispatchers.IO) {
                try {
                    TagWriter.write(this@MainActivity, edit.track, edit.title, edit.artist)
                    null
                } catch (e: Exception) {
                    e
                }
            }
            when {
                error == null -> {
                    pendingTagEdit = null
                    onTagsWritten(edit)
                }
                // Android 10: serve una conferma in più, poi si riprova
                Build.VERSION.SDK_INT == 29 && error is RecoverableSecurityException -> {
                    tagWriteLauncher.launch(
                        IntentSenderRequest.Builder(error.userAction.actionIntent.intentSender).build()
                    )
                }
                else -> {
                    pendingTagEdit = null
                    showToast(getString(R.string.fix_write_failed))
                    refreshOnline(edit.track)
                }
            }
        }
    }

    /** File aggiornato: i dati salvati passano alla nuova chiave e la libreria si ricarica. */
    private suspend fun onTagsWritten(edit: TagEdit) {
        val old = edit.track
        val newKey = Keys.of(edit.artist, edit.title)
        withContext(Dispatchers.IO) { Store.migrate(this@MainActivity, old.key, newKey) }
        prefs.renameFavorite(old.key, newKey)
        CoverLoader.invalidate(old.key)
        CoverLoader.invalidate(newKey)
        // Android aggiorna la sua libreria dopo aver riletto il file
        val path = old.path
        withTimeoutOrNull(6_000) {
            suspendCancellableCoroutine<Unit> { cont ->
                if (path == null) {
                    cont.resume(Unit)
                } else {
                    MediaScannerConnection.scanFile(this@MainActivity, arrayOf(path), null) { _, _ ->
                        if (cont.isActive) cont.resume(Unit)
                    }
                }
            }
        }
        reloadJob?.cancel()
        loadLibraryNow()
        val updated = MusicLibrary.find(old.id) ?: old
        if (currentTrack?.id == updated.id) {
            currentTrack = updated
            bindNowPlaying(updated)
        }
        if (infoTrack?.id == updated.id) infoTrack = updated
        showToast(getString(R.string.fix_written))
        refreshOnline(updated)
    }

    // ================================================================== impostazioni

    private fun setupSettings() {
        st.settingsBack.setOnClickListener { st.settingsRoot.isVisible = false }
        st.rowStopOnClose.setOnClickListener {
            prefs.stopOnClose = !prefs.stopOnClose
            bindSettings()
        }
        st.rowContinueHome.setOnClickListener {
            prefs.continueOnHome = !prefs.continueOnHome
            bindSettings()
        }
        st.rowNormalize.setOnClickListener {
            prefs.normalize = !prefs.normalize
            bindSettings()
        }
        st.rowAuto.setOnClickListener {
            prefs.autoDownload = !prefs.autoDownload
            bindSettings()
            if (prefs.autoDownload) startEnrichment()
        }
        st.rowWifi.setOnClickListener {
            prefs.wifiOnly = !prefs.wifiOnly
            bindSettings()
            startEnrichment()
        }
        st.rowLyrics.setOnClickListener {
            prefs.lyrics = !prefs.lyrics
            bindSettings()
        }
        st.rowMinLength.setOnClickListener { chooseMinLength() }
        st.cacheClear.setOnClickListener {
            lifecycleScope.launch {
                withContext(Dispatchers.IO) { Store.clear(this@MainActivity) }
                CoverLoader.clearAll()
                rowAdapter.notifyDataSetChanged()
                recentAdapter.notifyDataSetChanged()
                currentTrack?.let { bindNowPlaying(it) }
                updateCacheSize()
                showToast(getString(R.string.set_cache_cleared))
            }
        }
        st.versionText.text = getString(R.string.set_version, BuildConfig.VERSION_NAME)
        st.checkUpdates.setOnClickListener { checkUpdates(silent = false) }
    }

    private fun chooseMinLength() {
        val values = intArrayOf(0, 10, 20, 30, 45, 60, 90, 120)
        val labels = values.map {
            if (it == 0) getString(R.string.min_length_option_none) else getString(R.string.min_length_option, it)
        }.toTypedArray()
        val selected = values.indexOf(prefs.minSeconds).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle(R.string.min_length_title)
            .setSingleChoiceItems(labels, selected) { dialog, which ->
                dialog.dismiss()
                if (values[which] == prefs.minSeconds) return@setSingleChoiceItems
                prefs.minSeconds = values[which]
                bindSettings()
                reloadNow()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Ricarica subito la libreria (es. dopo aver cambiato il filtro sulla durata). */
    private fun reloadNow() {
        reloadJob?.cancel()
        if (loading) {
            scheduleReload()
        } else {
            loadLibrary(quiet = true)
        }
    }

    private fun showSettings() {
        hideKeyboard()
        bindSettings()
        updateCacheSize()
        st.settingsRoot.isVisible = true
        st.settingsRoot.scrollTo(0, 0)
    }

    private fun bindSettings() {
        st.swStopOnClose.isChecked = prefs.stopOnClose
        st.swContinueHome.isChecked = prefs.continueOnHome
        st.swNormalize.isChecked = prefs.normalize
        st.swAuto.isChecked = prefs.autoDownload
        st.swWifi.isChecked = prefs.wifiOnly
        st.swLyrics.isChecked = prefs.lyrics
        val min = prefs.minSeconds
        st.valueMinLength.text =
            if (min == 0) getString(R.string.min_length_none) else getString(R.string.min_length_seconds, min)
    }

    private fun updateCacheSize() {
        lifecycleScope.launch {
            val bytes = withContext(Dispatchers.IO) { Store.sizeBytes(this@MainActivity) }
            val text = if (bytes < 1024 * 1024) {
                "${bytes / 1024} KB"
            } else {
                String.format(Locale.ITALIAN, "%.1f MB", bytes / 1024.0 / 1024.0)
            }
            st.titleCache.text = getString(R.string.set_cache, text)
        }
    }

    private fun checkUpdates(silent: Boolean) {
        lifecycleScope.launch {
            if (!silent) showToast(getString(R.string.update_checking))
            prefs.lastUpdateCheck = System.currentTimeMillis()
            val release = try {
                Updates.latest()
            } catch (e: Exception) {
                if (!silent) showToast(getString(R.string.update_error))
                return@launch
            }
            if (release == null || !Updates.isNewer(release.version, BuildConfig.VERSION_NAME)) {
                if (!silent) showToast(getString(R.string.update_none))
                return@launch
            }
            if (isFinishing) return@launch
            AlertDialog.Builder(this@MainActivity)
                .setTitle(getString(R.string.update_available_title, release.version))
                .setMessage(release.notes.ifEmpty { getString(R.string.update_available_text) })
                .setPositiveButton(R.string.update_install) { _, _ -> installUpdate(release) }
                .setNegativeButton(R.string.update_later, null)
                .show()
        }
    }

    private fun installUpdate(release: Updates.Release) {
        lifecycleScope.launch {
            showToast(getString(R.string.update_downloading))
            try {
                val apk = Updates.download(this@MainActivity, release)
                if (!Updates.install(this@MainActivity, apk)) showToast(getString(R.string.update_permission))
            } catch (e: Exception) {
                showToast(getString(R.string.update_failed, e.message.orEmpty()))
            }
        }
    }

    // ================================================================== varie

    private fun hideKeyboard() {
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(b.searchInput.windowToken, 0)
        b.searchInput.clearFocus()
    }

    private fun showToast(text: String) {
        toast?.cancel()
        toast = Toast.makeText(this, text, Toast.LENGTH_SHORT).also { it.show() }
    }
}
