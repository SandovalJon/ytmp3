package com.sandovaljon.ytmp3

/** Una canción de la playlist, tal como la devuelve yt-dlp --flat-playlist -J. */
data class Track(
    val index: Int,
    val id: String,
    val title: String,
    val uploader: String,
    val durationSec: Long?,
    val thumbnailUrl: String,
    val unavailable: Boolean,
    val selected: Boolean = !unavailable,
    val status: String = "pendiente", // pendiente | descargando | ok | error | cancelado | saltada
    val tab: String = "", // pestaña de origen en canales (Videos / Shorts); vacío en playlists
    // Lista de origen en la cola (v1.9): cada canción baja a la carpeta de
    // SU lista, aunque la vista mezcle varias. Vacío = la lista actual.
    val listTitle: String = "",
    // Recorte por canción (PC v1.4): texto tal como lo escribe el usuario
    // («0:30», «90», «1:02:03»); vacío = canción completa.
    val trimStart: String = "",
    val trimEnd: String = "",
    // Criterios automáticos de la app de PC v1.3:
    val exists: Boolean = false,   // «ya la tienes»: su MP3 ya está en la carpeta destino
    val inRange: Boolean = true,   // duración dentro del rango elegido (1–7 min por defecto)
    val forced: Boolean = false    // marcada a mano pese a un criterio: se descarga igual
)

data class PlaylistInfo(
    val title: String,
    val uploader: String,
    val items: List<Track>,
    val kind: String = "playlist", // playlist | canal | artista-discografia | artista-topic
    // Paridad con la app de PC v1.5–v1.7:
    val isTopic: Boolean = false,   // el título o el canal termina en «- Topic»
    val isChannel: Boolean = false, // la URL es de canal/perfil (sin list=)
    val note: String? = null        // aviso informativo (discografía / búsqueda Topic)
)

/** Filtros de la lista (solo relevantes cuando hay pestaña de Shorts). */
const val FILTER_NO_SHORTS = "no-shorts"
const val FILTER_ALL = "all"
const val FILTER_ONLY_SHORTS = "only-shorts"

fun isShortTab(tab: String): Boolean = tab.contains("short", ignoreCase = true)

/** Estado observable de la app (lo expone DownloadManager como StateFlow). */
data class UiState(
    val engineReady: Boolean = false,
    val engineMessage: String = "Iniciando motor yt-dlp…",
    val loadingPlaylist: Boolean = false,
    val loadError: String? = null,
    val loadNote: String? = null,
    val playlistTitle: String = "",
    val playlistUploader: String = "",
    val tracks: List<Track> = emptyList(),
    val quality: String = "320K", // formato (v2.0): 128K–320K = MP3, FLAC, WAV, ORIGINAL
    // Opciones de conversión (v2.0), persistidas en preferencias.
    val normalize: Boolean = false,
    val cutSilence: Boolean = false,
    val lyrics: Boolean = false,
    val parallel: Int = 3,
    val listFilter: String = FILTER_NO_SHORTS,
    val searchQuery: String = "",
    val cookiesName: String? = null,
    val durMinMin: Double = 1.0, // rango de duración elegido, en minutos (PC v1.3: 1–7)
    val durMaxMin: Double = 7.0,
    val existingCount: Int = 0,
    val outCount: Int = 0,
    val jobActive: Boolean = false,
    val jobStatus: String = "",
    val jobDone: Int = 0,
    val jobFailed: Int = 0,
    val jobTotal: Int = 0,
    val currentTrack: String = "",
    val currentPercent: Float = 0f,
    val log: List<String> = emptyList(),
    val outDirDisplay: String = ""
) {
    /** Progreso general 0..100, igual que en la web original (suma de pistas activas en paralelo). */
    val overallPercent: Int
        get() {
            if (jobTotal <= 0) return 0
            val inTrack = currentPercent.coerceIn(0f, 300f) / 100f
            return (((jobDone + inTrack) / jobTotal) * 100).toInt().coerceIn(0, 100)
        }

    /** ¿La lista trae pestaña de Shorts (canal/perfil)? */
    val hasShorts: Boolean
        get() = tracks.any { isShortTab(it.tab) }

    /** Pistas visibles según el filtro de Shorts y el buscador de texto. */
    val visibleTracks: List<Track>
        get() {
            val byTab = when (listFilter) {
                FILTER_ONLY_SHORTS -> tracks.filter { isShortTab(it.tab) }
                FILTER_NO_SHORTS -> tracks.filter { !isShortTab(it.tab) }
                else -> tracks
            }
            val q = searchQuery.trim().lowercase()
            if (q.isEmpty()) return byTab
            return byTab.filter { "${it.title} ${it.uploader}".lowercase().contains(q) }
        }

    /** Pistas que realmente se descargarían: visibles + seleccionadas + disponibles. */
    val downloadableTracks: List<Track>
        get() = visibleTracks.filter { it.selected && !it.unavailable }
}

fun formatDuration(seconds: Long?): String {
    if (seconds == null || seconds < 0) return "--:--"
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

/**
 * Igual que title_key() en app.py: clave comparable de un título, sin
 * acentos, en minúsculas y solo letras/números. Sirve para comparar el
 * título de la playlist con el nombre del MP3 ya descargado.
 */
fun titleKey(title: String): String {
    val decomposed = java.text.Normalizer.normalize(title, java.text.Normalizer.Form.NFD)
    val noMarks = decomposed.replace(Regex("\\p{Mn}+"), "")
    val spaced = noMarks.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()
    return spaced.replace(Regex("\\s+"), " ")
}

/** Igual que duration_in_range() en app.py: sin duración conocida, fuera. */
fun durationInRange(durationSec: Long?, dminMin: Double, dmaxMin: Double): Boolean {
    if (durationSec == null) return false
    val d = durationSec.toDouble()
    return d >= dminMin * 60.0 && d <= dmaxMin * 60.0
}

// --- Recorte por canción (paridad con la app de PC v1.4) ---

/** Igual que parse_time_secs() en app.py: acepta segundos ('90', '90.5'),
 *  'm:ss' o 'h:mm:ss'. Vacío o inválido -> null. */
fun parseTimeSecs(value: String?): Double? {
    val s = value?.trim().orEmpty()
    if (s.isEmpty()) return null
    return try {
        if (!s.contains(":")) {
            val v = s.replace(',', '.').toDouble()
            if (v >= 0) v else null
        } else {
            val parts = s.split(":")
            if (parts.size !in 2..3) return null
            val nums = parts.map { it.replace(',', '.').toDouble() }
            if (nums.any { it < 0 }) return null
            if (parts.size == 2) nums[0] * 60 + nums[1]
            else nums[0] * 3600 + nums[1] * 60 + nums[2]
        }
    } catch (e: NumberFormatException) {
        null
    }
}

/**
 * Igual que normalize_trim() en app.py: devuelve (inicio, fin) en segundos
 * si la canción tiene un recorte válido, o null si se descarga completa.
 * El fin puede ser null (= hasta el final de la canción).
 */
fun normalizeTrim(track: Track): Pair<Double, Double?>? {
    var start = parseTimeSecs(track.trimStart)
    var end = parseTimeSecs(track.trimEnd)
    if (start == null && end == null) return null
    if (start == null) start = 0.0
    val dur = track.durationSec?.toDouble()
    if (end != null && dur != null && end > dur) end = dur
    if (end != null && end <= start) return null
    if (start == 0.0 && (end == null || (dur != null && end >= dur))) return null
    return start to end
}

fun hasTrim(track: Track): Boolean = normalizeTrim(track) != null

/** Formato de segundos como el %g de Python en app.py: 90.0 -> «90», 90.5 -> «90.5». */
fun fmtSecs(v: Double): String =
    if (v == v.toLong().toDouble()) v.toLong().toString() else v.toString()

/** Igual que trim_suffix() en app.py: « [recorte 0m30s-fin]». */
fun trimSuffix(start: Double, end: Double?): String {
    fun fmt(v: Double?): String {
        if (v == null) return "fin"
        val total = Math.round(v).toInt()
        return "${total / 60}m${(total % 60).toString().padStart(2, '0')}s"
    }
    return " [recorte ${fmt(start)}-${fmt(end)}]"
}

/** Texto corto del recorte para la fila: «✂ 0m30s–fin». */
fun trimLabel(track: Track): String? {
    val (start, end) = normalizeTrim(track) ?: return null
    fun fmt(v: Double?): String {
        if (v == null) return "fin"
        val total = Math.round(v).toInt()
        return "${total / 60}m${(total % 60).toString().padStart(2, '0')}s"
    }
    return "✂ ${fmt(start)}–${fmt(end)}"
}

/** ¿Entra sola en «Seleccionar todo»? Las que cumplen un criterio automático, no. */
fun isAutoSelectable(t: Track): Boolean = !t.unavailable && !t.exists && t.inRange

/** Minutos como en la web: 1, 7, 2.5 (sin ceros de más). */
fun formatMinutes(v: Double): String =
    if (v == v.toLong().toDouble()) v.toLong().toString()
    else v.toString().trimEnd('0').trimEnd('.', ',')

/** Igual que sanitize_filename() en app.py. */
fun sanitizeFilename(name: String, fallback: String = "Playlist", maxLen: Int = 80): String {
    var n = name.trim().replace(Regex("[<>:\"/\\\\|?*\\x00-\\x1f]"), "_")
    n = n.replace(Regex("\\s+"), " ").trim(' ', '.')
    if (n.isEmpty()) n = fallback
    return n.take(maxLen).trimEnd(' ', '.').ifEmpty { fallback }
}

fun isYoutubeUrl(url: String): Boolean {
    val u = url.trim().lowercase()
    return u.contains("youtube.com") || u.contains("youtu.be") ||
        u.contains("music.youtube.com")
}
