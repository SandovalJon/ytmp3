package com.sandovaljon.ytmp3

import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Estado y lógica de descarga, compartidos por MainActivity y
 * DownloadService. Equivale a los jobs de app.py (new_job /
 * download_job), adaptado a Android:
 *
 * - Los MP3 se descargan primero a una carpeta temporal privada
 *   (yt-dlp no puede escribir directamente en MediaStore) y al
 *   terminar cada canción se publican en
 *   Music/YouTube Music MP3/<nombre de la playlist>/NN - Título.mp3
 *   mediante MediaStore (Android 10+). En Android 9 o anterior se
 *   escriben directamente en esa misma ruta pública.
 */
object DownloadManager {
    private const val TAG = "DownloadManager"
    private const val PROCESS_ID = "ytmp3-download"

    /** Descargas simultáneas, igual que YTMP3_PARALLEL=3 en la web. */
    private const val MAX_PARALLEL = 3

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var cancelled = false
    @Volatile private var cookiesFile: File? = null
    /** IDs de proceso yt-dlp en curso (uno por pista, para cancelar el árbol completo). */
    private val activeProcessIds = ConcurrentHashMap.newKeySet<String>()

    fun setCookies(file: File?) {
        cookiesFile = file
        _state.update {
            it.copy(cookiesName = file?.name)
        }
    }

    fun setQuality(quality: String) {
        _state.update { it.copy(quality = quality) }
    }

    // --- Criterios automáticos (paridad con la app de PC v1.3) ---

    private const val PREFS = "ytmp3_prefs"
    private const val KEY_DUR_MIN = "dur_min_min"
    private const val KEY_DUR_MAX = "dur_max_min"
    private const val KEY_NORMALIZE = "opt_normalize"
    private const val KEY_CUT_SILENCE = "opt_cut_silence"
    private const val KEY_LYRICS = "opt_lyrics"
    private const val KEY_PARALLEL = "opt_parallel"
    const val DUR_MIN_DEFAULT = 1.0
    const val DUR_MAX_DEFAULT = 7.0

    /** Lee el rango de duración guardado (por defecto 1–7 min, como en la web). */
    fun initPrefs(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val dmin = prefs.getFloat(KEY_DUR_MIN, DUR_MIN_DEFAULT.toFloat()).toDouble()
        val dmax = prefs.getFloat(KEY_DUR_MAX, DUR_MAX_DEFAULT.toFloat()).toDouble()
        _state.update {
            it.copy(
                durMinMin = dmin, durMaxMin = dmax,
                normalize = prefs.getBoolean(KEY_NORMALIZE, false),
                cutSilence = prefs.getBoolean(KEY_CUT_SILENCE, false),
                lyrics = prefs.getBoolean(KEY_LYRICS, false),
                parallel = prefs.getInt(KEY_PARALLEL, MAX_PARALLEL).coerceIn(1, 6)
            )
        }
    }

    /** Opciones de conversión (v2.0): se guardan y se aplican al bajar. */
    fun setNormalize(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_NORMALIZE, value).apply()
        _state.update { it.copy(normalize = value) }
    }

    fun setCutSilence(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_CUT_SILENCE, value).apply()
        _state.update { it.copy(cutSilence = value) }
    }

    fun setLyrics(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_LYRICS, value).apply()
        _state.update { it.copy(lyrics = value) }
    }

    fun setParallel(context: Context, value: Int) {
        val v = value.coerceIn(1, 6)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(KEY_PARALLEL, v).apply()
        _state.update { it.copy(parallel = v) }
    }

    /**
     * Guarda el rango y lo reaplica a la lista ya cargada: las canciones
     * que quedan fuera se desmarcan, salvo las forzadas a mano.
     */
    fun setDurationRange(context: Context, dminRaw: Double, dmaxRaw: Double) {
        val dmin = maxOf(0.0, dminRaw)
        val dmax = maxOf(dmin, dmaxRaw)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putFloat(KEY_DUR_MIN, dmin.toFloat())
            .putFloat(KEY_DUR_MAX, dmax.toFloat())
            .apply()
        _state.update { st ->
            val tracks = st.tracks.map { t ->
                val inR = durationInRange(t.durationSec, dmin, dmax)
                t.copy(inRange = inR, selected = if (!inR && !t.forced) false else t.selected)
            }
            st.copy(
                durMinMin = dmin, durMaxMin = dmax, tracks = tracks,
                outCount = tracks.count { !it.inRange && !it.unavailable }
            )
        }
    }

    /**
     * Claves de título de los MP3 que ya están en la carpeta destino
     * (Music/YouTube Music MP3/<playlist>/). Equivale a
     * existing_title_keys() de app.py, leyendo MediaStore (Android 10+)
     * o la carpeta pública (Android 9 o anterior).
     */
    fun existingTitleKeys(context: Context, folderName: String): Set<String> {
        val names = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val relativePath = "Music/YouTube Music MP3/$folderName/"
            try {
                val projection = arrayOf(MediaStore.Audio.Media.DISPLAY_NAME)
                val selection = "${MediaStore.Audio.Media.RELATIVE_PATH} = ?"
                context.contentResolver.query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    projection, selection, arrayOf(relativePath), null
                )?.use { cursor ->
                    val col = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                    while (cursor.moveToNext()) {
                        cursor.getString(col)?.let { names.add(it) }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo leer MediaStore para «ya la tienes»", e)
            }
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
                "YouTube Music MP3/$folderName"
            )
            dir.listFiles()?.forEach { if (it.extension.equals("mp3", true)) names.add(it.name) }
        }
        val keys = HashSet<String>()
        for (name in names) {
            val stem = name.substringBeforeLast('.', name)
            val bare = stem.replace(Regex("^\\d+\\s*-\\s*"), "")
            val k = titleKey(bare)
            if (k.isNotEmpty()) keys.add(k)
        }
        return keys
    }

    /** Aplica los dos criterios a una lista recién cargada (como /api/playlist). */
    private fun applyCriteria(context: Context, info: PlaylistInfo): List<Track> {
        val st = _state.value
        val keys = existingTitleKeys(context, sanitizeFilename(info.title))
        return info.items.map { t ->
            val exists = titleKey(t.title) in keys
            val inRange = durationInRange(t.durationSec, st.durMinMin, st.durMaxMin)
            t.copy(
                exists = exists,
                inRange = inRange,
                selected = t.selected && !exists && inRange
            )
        }
    }

    fun setListFilter(filter: String) {
        _state.update { it.copy(listFilter = filter) }
    }

    fun setSearchQuery(query: String) {
        _state.update { it.copy(searchQuery = query) }
    }

    fun initEngine(context: Context) {
        scope.launch {
            val ok = YtDlpEngine.init(context)
            _state.update {
                it.copy(
                    engineReady = ok,
                    engineMessage = if (ok) {
                        "Motor yt-dlp listo (yt-dlp ${YtDlpEngine.version(context)})."
                    } else {
                        "No se pudo iniciar el motor yt-dlp. Reintenta al abrir la app."
                    }
                )
            }
        }
    }

    fun updateEngine(context: Context, onDone: (String) -> Unit) {
        scope.launch {
            val msg = YtDlpEngine.update(context)
            _state.update { it.copy(engineMessage = msg) }
            withContext(Dispatchers.Main) { onDone(msg) }
        }
    }

    /**
     * Resuelve UNA URL a su lista final (v1.9): lee la playlist y, si es un
     * canal Topic/de artista sin lista propia, la arma desde la discografía
     * oficial o por búsqueda (flujo de /api/playlist en app.py v1.6–v1.7).
     * Lanza RuntimeException con el mensaje para el usuario si no hay lista.
     */
    private suspend fun resolveList(cleanUrl: String): PlaylistInfo {
        var info = YtDlpEngine.loadPlaylist(cleanUrl, cookiesFile)
        if (info.items.isEmpty()) {
            if (info.isTopic || info.isChannel) {
                val artist = YtDlpEngine.artistFromTopicTitle(info.title)
                var found: List<Track> = emptyList()
                var nReleases = 0
                val channelId = YtmDiscography.extractChannelId(cleanUrl)
                if (channelId != null) {
                    try {
                        val (disco, n) = YtmDiscography.discographyItems(channelId, cookiesFile)
                        found = disco
                        nReleases = n
                    } catch (e: Exception) {
                        Log.w(TAG, "Discografía no disponible, se cae a búsqueda", e)
                    }
                }
                if (found.isEmpty() && artist.isNotBlank() &&
                    artist.lowercase() !in listOf("playlist", "channel", "canal")
                ) {
                    try {
                        found = YtDlpEngine.searchArtistItems(artist, cookiesFile)
                    } catch (e: Exception) {
                        Log.w(TAG, "Búsqueda del artista sin resultados", e)
                    }
                }
                if (found.isNotEmpty()) {
                    info = info.copy(
                        title = artist,
                        items = found,
                        kind = if (nReleases > 0) "artista-discografia" else "artista-topic",
                        note = if (nReleases > 0) {
                            "Canal Topic sin lista propia: ${found.size} canciones de " +
                                "$artist desde su discografía oficial " +
                                "($nReleases lanzamientos), sin tope, todas de una."
                        } else {
                            "Canal Topic sin lista propia: ${found.size} canciones de " +
                                "$artist encontradas por búsqueda, todas de una."
                        }
                    )
                } else if (info.isTopic) {
                    throw RuntimeException(YtDlpEngine.TOPIC_MESSAGE)
                } else {
                    throw RuntimeException(YtDlpEngine.emptyListMessage(cleanUrl, info.title))
                }
            } else {
                throw RuntimeException(YtDlpEngine.emptyListMessage(cleanUrl, info.title))
            }
        }
        return info
    }

    /** Buscador interno (v1.9): texto libre -> lista de resultados. */
    fun loadSearch(context: Context, query: String) {
        val q = query.trim()
        if (q.isEmpty()) return
        scope.launch {
            _state.update { it.copy(loadingPlaylist = true, loadError = null, loadNote = null) }
            try {
                val items = YtDlpEngine.searchItems(q, cookiesFile)
                if (items.isEmpty()) {
                    throw RuntimeException("Sin resultados para «$q».")
                }
                val info = PlaylistInfo(
                    title = "Búsqueda · $q",
                    uploader = "",
                    items = items,
                    kind = "busqueda"
                )
                val marked = applyCriteria(context, info).map { it.copy(listTitle = info.title) }
                _state.update {
                    it.copy(
                        loadingPlaylist = false,
                        playlistTitle = info.title,
                        playlistUploader = "",
                        tracks = marked,
                        existingCount = marked.count { t -> t.exists },
                        outCount = marked.count { t -> !t.inRange && !t.unavailable },
                        listFilter = FILTER_ALL,
                        searchQuery = "",
                        outDirDisplay = "Music/YouTube Music MP3/${sanitizeFilename(info.title)}"
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error en la búsqueda", e)
                _state.update {
                    it.copy(loadingPlaylist = false, loadError = e.message ?: "No se pudo buscar.")
                }
            }
        }
    }

    /** Cola de varias URLs (v1.9): se resuelven en orden y se juntan en una
     *  sola vista; cada canción conserva su lista de origen y baja a su
     *  carpeta. Las que fallen se anotan en la nota, sin tumbar la cola. */
    fun loadQueue(context: Context, urls: List<String>) {
        val clean = urls.map { it.trim() }.filter { isYoutubeUrl(it) }.distinct()
        if (clean.isEmpty()) return
        if (clean.size == 1) {
            loadPlaylist(context, clean[0])
            return
        }
        scope.launch {
            _state.update { it.copy(loadingPlaylist = true, loadError = null, loadNote = null) }
            val all = ArrayList<Track>()
            val titles = ArrayList<String>()
            val errors = ArrayList<String>()
            var existing = 0
            var out = 0
            for (u in clean) {
                try {
                    val info = resolveList(u)
                    val marked = applyCriteria(context, info)
                        .map { it.copy(listTitle = info.title) }
                    all.addAll(marked)
                    titles.add(info.title)
                    existing += marked.count { t -> t.exists }
                    out += marked.count { t -> !t.inRange && !t.unavailable }
                } catch (e: Exception) {
                    errors.add(e.message ?: u)
                }
            }
            if (all.isEmpty()) {
                _state.update {
                    it.copy(
                        loadingPlaylist = false,
                        loadError = errors.firstOrNull() ?: "No se pudo cargar ninguna lista."
                    )
                }
                return@launch
            }
            val note = buildString {
                append("${titles.size} listas en cola")
                if (errors.isNotEmpty()) append(" · ${errors.size} con error: ${errors.first()}")
            }
            _state.update {
                it.copy(
                    loadingPlaylist = false,
                    loadNote = note,
                    playlistTitle = "Cola · ${titles.size} listas",
                    playlistUploader = "",
                    tracks = all,
                    existingCount = existing,
                    outCount = out,
                    listFilter = FILTER_NO_SHORTS,
                    searchQuery = "",
                    outDirDisplay = "Music/YouTube Music MP3/ (una carpeta por lista)"
                )
            }
        }
    }

    fun loadPlaylist(context: Context, url: String) {
        val cleanUrl = url.trim()
        if (!isYoutubeUrl(cleanUrl)) {
            _state.update { it.copy(loadError = "Introduce una URL válida de YouTube o YouTube Music.") }
            return
        }
        scope.launch {
            _state.update { it.copy(loadingPlaylist = true, loadError = null, loadNote = null) }
            try {
                val info = resolveList(cleanUrl)
                val marked = applyCriteria(context, info).map { it.copy(listTitle = info.title) }
                _state.update {
                    it.copy(
                        loadingPlaylist = false,
                        loadNote = info.note,
                        playlistTitle = info.title,
                        playlistUploader = info.uploader,
                        tracks = marked,
                        existingCount = marked.count { t -> t.exists },
                        outCount = marked.count { t -> !t.inRange && !t.unavailable },
                        listFilter = FILTER_NO_SHORTS,
                        searchQuery = "",
                        outDirDisplay = "Music/YouTube Music MP3/${sanitizeFilename(info.title)}"
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error al cargar playlist", e)
                var msg = e.message ?: "No se pudo leer la playlist."
                if (msg.contains("Sign in", true) || msg.contains("cookies", true)) {
                    msg += "\nLa playlist puede requerir inicio de sesión: " +
                        "exporta cookies.txt de tu navegador y usa el botón de cookies."
                }
                _state.update { it.copy(loadingPlaylist = false, loadError = msg) }
            }
        }
    }

    /** Reintento desde el historial (v2.0): deja las fallidas como la
     *  lista actual, listas para darle a Descargar. */
    fun loadHistoryRetry(entry: HistoryEntry) {
        if (entry.failedTracks.isEmpty()) return
        val folders = entry.failedTracks.map { it.listTitle }.distinct()
        _state.update {
            it.copy(
                loadError = null,
                loadNote = "Reintento desde el historial: ${entry.failedTracks.size} " +
                    "canciones de «${entry.title}»",
                playlistTitle = entry.title,
                playlistUploader = "",
                tracks = entry.failedTracks,
                existingCount = 0,
                outCount = 0,
                listFilter = FILTER_ALL,
                searchQuery = "",
                outDirDisplay = if (folders.size == 1 && folders[0].isNotBlank()) {
                    "Music/YouTube Music MP3/${sanitizeFilename(folders[0])}"
                } else {
                    "Music/YouTube Music MP3/ (una carpeta por lista)"
                }
            )
        }
    }

    /** Guarda el recorte de una canción (PC v1.4): texto libre, vacío = completa. */
    fun setTrim(id: String, start: String, end: String) {
        _state.update {
            it.copy(tracks = it.tracks.map { t ->
                if (t.id == id) t.copy(trimStart = start.trim(), trimEnd = end.trim()) else t
            })
        }
    }

    fun toggleTrack(id: String, selected: Boolean) {
        _state.update {
            it.copy(tracks = it.tracks.map { t ->
                if (t.id != id) t
                else if (!selected) t.copy(selected = false, forced = false)
                // Marcar a mano una que cumple un criterio = forzarla (como en la web).
                else t.copy(selected = true, forced = t.exists || !t.inRange)
            })
        }
    }

    fun toggleAll(selected: Boolean) {
        // Solo afecta a lo visible (respeta el filtro y el buscador) y, al
        // marcar, solo a las auto-seleccionables: las que ya tienes y las
        // fuera de rango quedan fuera, igual que en la web.
        val visibleIds = _state.value.visibleTracks.map { it.id }.toSet()
        _state.update {
            it.copy(tracks = it.tracks.map { t ->
                if (t.unavailable || t.id !in visibleIds) t
                else if (selected && !isAutoSelectable(t)) t
                else t.copy(selected = selected, forced = if (selected) t.forced else false)
            })
        }
    }

    fun selectedTracks(): List<Track> = _state.value.tracks.filter { it.selected && !it.unavailable }

    /** Lo que realmente se descarga: visibles + seleccionadas + disponibles. */
    fun downloadableTracks(): List<Track> = _state.value.downloadableTracks

    /** Relanza solo las pistas con error (paridad con /retry de la web). Devuelve cuántas. */
    fun retryFailed(context: Context): Int {
        val cur = _state.value
        if (cur.jobActive) return 0
        val ids = cur.tracks.filter { it.status == "error" }.map { it.id }.toSet()
        if (ids.isEmpty()) return 0
        pendingRetryIds = ids
        _state.update { st ->
            // Reintentar es una orden manual: pasa por encima de los criterios.
            st.copy(tracks = st.tracks.map {
                if (it.id in ids) it.copy(status = "pendiente", forced = true) else it
            })
        }
        launchService(context)
        return ids.size
    }

    private var pendingRetryIds: Set<String>? = null

    /** Arranca el servicio en primer plano; el servicio ejecuta runDownload(). */
    fun startDownload(context: Context) {
        val selected = downloadableTracks()
        if (selected.isEmpty() || _state.value.jobActive) return
        launchService(context)
    }

    private fun launchService(context: Context) {
        val intent = Intent(context, DownloadService::class.java)
            .setAction(DownloadService.ACTION_START)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }

    fun cancelDownload() {
        cancelled = true
        activeProcessIds.forEach { YtDlpEngine.destroyProcess(it) }
        _state.update { it.copy(jobStatus = "cancelando…") }
    }

    fun stopService(context: Context) {
        context.stopService(Intent(context, DownloadService::class.java))
    }

    /** Bucle de descarga en paralelo (hasta MAX_PARALLEL pistas a la vez),
     *  ejecutado por DownloadService. El progreso general suma las pistas
     *  activas, igual que en la web. */
    suspend fun runDownload(context: Context) {
        val snapshot = _state.value
        val retryIds = pendingRetryIds
        pendingRetryIds = null
        // En reintento: solo las fallidas (con su número original para no duplicar archivos).
        val selected = if (retryIds != null) {
            snapshot.tracks.filter { it.id in retryIds && it.selected && !it.unavailable }
        } else {
            snapshot.downloadableTracks
        }
        if (selected.isEmpty()) return
        cancelled = false
        val playlistTitle = snapshot.playlistTitle.ifBlank { "Playlist" }
        val quality = snapshot.quality
        val folderName = sanitizeFilename(playlistTitle)
        val tmpDir = File(context.cacheDir, "ytmp3-downloads").apply {
            deleteRecursively(); mkdirs()
        }
        val outDisplay = "Music/YouTube Music MP3/$folderName"
        val logLines = ArrayList<String>()
        fun log(line: String) {
            synchronized(logLines) {
                logLines.add(line)
                if (logLines.size > 400) logLines.removeAt(0)
            }
            _state.update { it.copy(log = logLines.toList()) }
        }
        fun setTrackStatus(id: String, status: String) {
            _state.update {
                it.copy(tracks = it.tracks.map { t -> if (t.id == id) t.copy(status = status) else t })
            }
        }

        _state.update {
            it.copy(
                jobActive = true, jobStatus = "descargando", jobDone = 0,
                jobFailed = 0, jobTotal = selected.size, currentTrack = "",
                currentPercent = 0f, log = emptyList(), outDirDisplay = outDisplay
            )
        }
        log("Carpeta de destino: $outDisplay ($MAX_PARALLEL en paralelo)")
        log("Motor yt-dlp: ${YtDlpEngine.version(context)}")
        // Criterios automáticos, segunda verificación como en la web: lo
        // que ya esté en la carpeta no se descarga otra vez, y solo entran
        // las del rango de duración (salvo las forzadas a mano).
        // En la cola (v1.9) cada canción se verifica contra SU carpeta.
        val keysByFolder = ConcurrentHashMap<String, MutableSet<String>>()
        fun existingKeysFor(track: Track): MutableSet<String> {
            val folder = sanitizeFilename(track.listTitle.ifBlank { playlistTitle })
            return keysByFolder.computeIfAbsent(folder) {
                ConcurrentHashMap.newKeySet<String>().apply { addAll(existingTitleKeys(context, it)) }
            }
        }
        val existingKeys = existingKeysFor(
            selected.firstOrNull() ?: return
        )
        if (existingKeys.isNotEmpty()) {
            log("${existingKeys.size} MP3 ya están en la carpeta: se saltan salvo las forzadas")
        }
        val rangeLabel = "${formatMinutes(snapshot.durMinMin)}–${formatMinutes(snapshot.durMaxMin)} min"

        val titles = selected.associate { it.id to it.title }
        val activePercents = ConcurrentHashMap<String, Float>()
        val doneCount = AtomicInteger(0)
        val failedCount = AtomicInteger(0)
        val updatedEngine = AtomicBoolean(false)

        fun publishAggregate() {
            val sum = activePercents.values.sumOf { it.toDouble() }.toFloat()
            val names = activePercents.keys.mapNotNull { titles[it] }.joinToString(" · ")
            _state.update {
                it.copy(
                    currentPercent = sum,
                    currentTrack = if (names.length > 140) names.take(140) + "…" else names
                )
            }
        }

        suspend fun downloadOne(track: Track, number: Int, total: Int) {
            if (cancelled) return
            // Con recorte (PC v1.4), los criterios automáticos no saltan la
            // canción: el tramo pedido casi nunca coincide con el MP3 entero.
            val trim = normalizeTrim(track)
            val hasTrim = trim != null
            if (!track.forced && !hasTrim && titleKey(track.title) in existingKeysFor(track)) {
                log("Ya la tienes, saltada: ${track.title}")
                setTrackStatus(track.id, "saltada")
                return
            }
            if (!track.forced && !hasTrim && !track.inRange) {
                log("Fuera de rango ($rangeLabel), saltada: ${track.title}")
                setTrackStatus(track.id, "saltada")
                return
            }
            if (trim != null) {
                log(
                    "Recorte: ${fmtSecs(trim.first)}s–" +
                        "${trim.second?.let { fmtSecs(it) + "s" } ?: "fin"} en: ${track.title}"
                )
            }
            val pid = "$PROCESS_ID-${track.id}"
            activeProcessIds.add(pid)
            setTrackStatus(track.id, "descargando")
            log("[$number/$total] Descargando: ${track.title}")
            activePercents[track.id] = 0f
            publishAggregate()
            try {
                fun attempt(embed: Boolean) {
                    val file = YtDlpEngine.downloadTrack(
                        track = track,
                        position = number,
                        quality = quality,
                        tmpDir = tmpDir,
                        cookiesFile = cookiesFile,
                        processId = pid,
                        onProgress = { p ->
                            activePercents[track.id] = p
                            publishAggregate()
                        },
                        embed = embed,
                        normalize = snapshot.normalize,
                        cutSilence = snapshot.cutSilence
                    )
                    if (file == null || !file.exists()) {
                        throw RuntimeException("No se generó el archivo de audio.")
                    }
                    // Letra incrustada (v2.0): solo MP3, marco USLT nativo.
                    if (snapshot.lyrics && file.extension.equals("mp3", true)) {
                        val lyr = YtDlpEngine.fetchLyrics(
                            YtDlpEngine.cleanSongTitle(track.title),
                            YtDlpEngine.cleanArtist(track.uploader),
                            track.durationSec
                        )
                        if (lyr != null && LyricsEmbedder.embed(file, lyr)) {
                            log("Letra incrustada: ${track.title}")
                        } else if (lyr == null) {
                            log("Sin letra encontrada en LRCLIB: ${track.title}")
                        }
                    }
                    publishToMusic(
                        context, file,
                        sanitizeFilename(track.listTitle.ifBlank { playlistTitle }),
                        track
                    )
                    file.delete()
                }

                try {
                    attempt(embed = true)
                } catch (e: Exception) {
                    if (cancelled) throw e
                    val msg = e.message ?: ""
                    if (YtDlpEngine.isStaleError(msg) && updatedEngine.compareAndSet(false, true)) {
                        // Motor desactualizado / bloqueo de YouTube:
                        // actualizar yt-dlp y reintentar una vez (una sola vez por trabajo).
                        log("YouTube bloqueó la descarga, actualizando yt-dlp…")
                        val updateMsg = YtDlpEngine.update(context)
                        log(updateMsg)
                        _state.update { it.copy(engineMessage = updateMsg) }
                        activePercents[track.id] = 0f
                        publishAggregate()
                        attempt(embed = true)
                    } else if (YtDlpEngine.isEmbedError(msg)) {
                        // Falló al incrustar portada/metadatos:
                        // reintentar sin incrustar, el MP3 sí se genera.
                        log("Reintentando sin incrustar portada/metadatos…")
                        attempt(embed = false)
                    } else {
                        throw e
                    }
                }
                if (cancelled) {
                    setTrackStatus(track.id, "cancelado")
                    log("Cancelado por el usuario en: ${track.title}")
                    return
                }
                existingKeys.add(titleKey(track.title))
                doneCount.incrementAndGet()
                setTrackStatus(track.id, "ok")
                log("OK: ${track.title}")
            } catch (e: Exception) {
                if (cancelled) {
                    setTrackStatus(track.id, "cancelado")
                    log("Cancelado por el usuario en: ${track.title}")
                    return
                }
                failedCount.incrementAndGet()
                setTrackStatus(track.id, "error")
                Log.e(TAG, "Error con ${track.title}", e)
                // Mostrar el error completo, no solo la última línea.
                val fullMsg = (e.message ?: "No se pudo descargar.").trim()
                log("ERROR: ${track.title}")
                fullMsg.lines().forEach { line -> if (line.isNotBlank()) log(line) }
                if (YtDlpEngine.isStaleError(fullMsg)) {
                    log("Si el error persiste, carga un cookies.txt o pulsa Actualizar motor yt-dlp.")
                }
            } finally {
                activePercents.remove(track.id)
                activeProcessIds.remove(pid)
                publishAggregate()
                _state.update { it.copy(jobDone = doneCount.get(), jobFailed = failedCount.get()) }
            }
        }

        try {
            coroutineScope {
                val semaphore = Semaphore(snapshot.parallel.coerceIn(1, 6))
                selected.map { track ->
                    async { semaphore.withPermit { downloadOne(track, track.index, selected.size) } }
                }.awaitAll()
            }
        } finally {
            tmpDir.deleteRecursively()
            val done = doneCount.get()
            val failed = failedCount.get()
            val status = when {
                cancelled -> "cancelado"
                failed == 0 -> "completado"
                else -> "completado con errores"
            }
            _state.update {
                it.copy(
                    jobActive = false, jobStatus = status, jobDone = done,
                    jobFailed = failed, currentTrack = "", currentPercent = 0f
                )
            }
            // Historial persistente y aviso al terminar (v2.0).
            HistoryStore.add(
                context,
                HistoryEntry(
                    id = "job-${System.currentTimeMillis()}",
                    ts = System.currentTimeMillis(),
                    title = playlistTitle,
                    format = quality,
                    total = selected.size,
                    done = done,
                    failed = failed,
                    failedTracks = _state.value.tracks.filter { t -> t.status == "error" }
                )
            )
            notifyFinished(context, playlistTitle, done, selected.size, failed)
        }
    }

    /** Notificación de fin de trabajo (v2.0), en el canal del servicio. */
    private fun notifyFinished(context: Context, title: String, done: Int, total: Int, failed: Int) {
        try {
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pending = PendingIntent.getActivity(
                context, 2, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val text = if (failed > 0) "$done/$total canciones · $failed con error"
            else "$done/$total canciones descargadas"
            val notif = NotificationCompat.Builder(context, DownloadService.CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("YTMusic → MP3 · $title")
                .setContentText(text)
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build()
            NotificationManagerCompat.from(context).notify(2, notif)
        } catch (e: Exception) {
            // Sin permiso de notificaciones o sin canal: el aviso es un extra.
        }
    }

    /**
     * Publica un MP3 terminado en la colección de audio del sistema:
     * Music/YouTube Music MP3/<playlist>/NN - Título.mp3
     */
    private fun publishToMusic(context: Context, file: File, folderName: String, track: Track) {
        val relativePath = "Music/YouTube Music MP3/$folderName/"
        // MIME según el formato real del archivo (v2.0: ya no todo es MP3).
        val mime = when (file.extension.lowercase()) {
            "mp3" -> "audio/mpeg"
            "flac" -> "audio/flac"
            "wav" -> "audio/x-wav"
            "opus" -> "audio/opus"
            "m4a" -> "audio/mp4"
            "webm" -> "audio/webm"
            "ogg" -> "audio/ogg"
            else -> "audio/mpeg"
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, file.name)
                put(MediaStore.Audio.Media.MIME_TYPE, mime)
                put(MediaStore.Audio.Media.RELATIVE_PATH, relativePath)
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw RuntimeException("No se pudo crear el archivo en la biblioteca de música.")
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(file).use { input -> input.copyTo(out) }
            } ?: throw RuntimeException("No se pudo escribir el archivo MP3.")
            values.clear()
            values.put(MediaStore.Audio.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
                "YouTube Music MP3/$folderName"
            ).apply { mkdirs() }
            val dest = File(dir, file.name)
            file.copyTo(dest, overwrite = true)
            MediaScannerConnection.scanFile(context, arrayOf(dest.absolutePath), arrayOf(mime), null)
        }
    }
}
