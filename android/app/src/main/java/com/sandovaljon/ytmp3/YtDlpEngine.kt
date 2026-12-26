package com.sandovaljon.ytmp3

import android.content.Context
import android.util.Log
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Envoltorio del motor yt-dlp en el dispositivo.
 *
 * Librería: io.github.junkfood02.youtubedl-android:library:ffmpeg:0.18.1
 * (fork mantenido de yausername/youtubedl-android). Incluye yt-dlp
 * 2025.11.12, Python 3.8, ffmpeg y un runtime QuickJS (libqjs.so) que
 * yt-dlp necesita desde que abandonó su intérprete JS interno para
 * YouTube. La librería añade --ffmpeg-location automáticamente en cada
 * execute() y pone su directorio de binarios en el PATH del proceso,
 * así que no hay que pasar esas rutas a mano.
 */
object YtDlpEngine {
    private const val TAG = "YtDlpEngine"
    private var ready = false

    fun isReady(): Boolean = ready

    /** Inicializa yt-dlp + ffmpeg. Debe llamarse una vez, en segundo plano. */
    fun init(context: Context): Boolean {
        if (ready) return true
        return try {
            YoutubeDL.getInstance().init(context.applicationContext)
            FFmpeg.getInstance().init(context.applicationContext)
            ready = true
            Log.i(TAG, "yt-dlp listo: ${YoutubeDL.getInstance().version(context)}")
            true
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo iniciar yt-dlp", e)
            false
        }
    }

    /** Actualiza yt-dlp a la última versión estable (descarga de GitHub). */
    fun update(context: Context): String {
        return try {
            val status = YoutubeDL.getInstance()
                .updateYoutubeDL(context.applicationContext, YoutubeDL.UpdateChannel.STABLE)
            "yt-dlp actualizado: $status"
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo actualizar yt-dlp", e)
            "No se pudo actualizar yt-dlp: ${e.message}"
        }
    }

    fun version(context: Context): String =
        try { YoutubeDL.getInstance().version(context) ?: "?" } catch (e: Exception) { "?" }

    /** Error típico de motor desactualizado / bloqueo de YouTube. */
    fun isStaleError(message: String?): Boolean {
        if (message.isNullOrBlank()) return false
        val m = message.lowercase()
        return m.contains("sign in to confirm") || m.contains("not a bot") ||
            m.contains("http error 403") || m.contains("403") ||
            m.contains("requested format is not available") ||
            m.contains("no formats") || m.contains("no video formats") ||
            m.contains("unable to extract") || m.contains("failed to extract")
    }

    fun isEmbedError(message: String?): Boolean {
        if (message.isNullOrBlank()) return false
        val m = message.lowercase()
        return m.contains("thumbnail") || m.contains("embed") || m.contains("ffmpeg") ||
            m.contains("post-process") || m.contains("postprocessing")
    }

    // --- Canales Topic y canales sin lista (paridad con la app de PC v1.5) ---

    const val TOPIC_MESSAGE =
        "Este es un canal Topic de artista (los que YouTube Music crea solo, vía la " +
        "distribuidora): no tiene una lista de canciones descargable ni pestaña de " +
        "videos, por eso aquí no hay nada que descargar.\n" +
        "Lo que sí funciona: abre el álbum o sencillo en YouTube Music y pega su " +
        "enlace (playlist?list=…), pega una playlist normal, o pega el enlace de " +
        "una canción suelta (watch?v=…)."

    const val CHANNEL_EMPTY_MESSAGE =
        "Ese enlace de canal no devolvió ninguna canción descargable (puede ser un " +
        "canal sin videos públicos o sin pestaña de videos).\n" +
        "Prueba con el enlace del álbum o de una playlist (playlist?list=…), o con " +
        "el de una canción suelta (watch?v=…)."

    fun isChannelUrl(url: String): Boolean {
        val u = url.lowercase()
        return listOf("/channel/", "/@", "/c/", "/user/").any { u.contains(it) } &&
            !u.contains("list=")
    }

    fun isTopicTitle(title: String?): Boolean =
        (title ?: "").trim().lowercase().endsWith("- topic")

    /** Mensaje claro cuando una URL válida devuelve 0 canciones (app.py). */
    fun emptyListMessage(url: String, title: String): String = when {
        isTopicTitle(title) -> TOPIC_MESSAGE
        isChannelUrl(url) -> CHANNEL_EMPTY_MESSAGE
        else -> "La playlist está vacía o no es accesible (¿privada?)."
    }

    /** Traduce el error de yt-dlp de un canal sin esa pestaña, o null (app.py). */
    fun tabErrorMessage(msg: String?): String? {
        val low = (msg ?: "").lowercase()
        return if (low.contains("does not have a") && low.contains("tab")) TOPIC_MESSAGE else null
    }

    /** «SawHellSilent Beats - Topic» -> «SawHellSilent Beats» (app.py). */
    fun artistFromTopicTitle(title: String): String {
        var t = title.trim()
        if (t.lowercase().endsWith("- topic")) t = t.dropLast("- topic".length).trim()
        return t
    }

    /**
     * Carga la playlist con `yt-dlp --flat-playlist -J` (solo metadata,
     * sin descargar nada), igual que playlist_info() en app.py.
     * Acepta también la URL de un video suelto (se envuelve como lista de 1)
     * y URLs de canal/perfil (@handle, /channel/, /c/): las pestañas
     * (Videos / Shorts) se aplanan en una sola lista con el origen en
     * Track.tab, igual que en la web.
     */
    @Throws(Exception::class)
    fun loadPlaylist(url: String, cookiesFile: File?): PlaylistInfo {
        val request = YoutubeDLRequest(url)
            .addOption("--flat-playlist")
            .addOption("-J")
            .addOption("--no-warnings")
        if (cookiesFile != null && cookiesFile.isFile) {
            request.addOption("--cookies", cookiesFile.absolutePath)
        }
        val response = YoutubeDL.getInstance().execute(request)
        if (response.exitCode != 0) {
            val errText = response.err.ifBlank { "yt-dlp devolvió un error." }
            // Canal sin esa pestaña (Topic): mensaje claro de la app de PC.
            tabErrorMessage(errText)?.let { throw RuntimeException(it) }
            throw RuntimeException(errText)
        }
        val data = JSONObject(response.out)
        val entries = data.optJSONArray("entries")
        val items = ArrayList<Track>()
        if (entries == null) {
            // Video suelto
            val single = trackFromJson(data, 1, "")
            if (single != null) items.add(single)
        } else {
            collectEntries(entries, "", items)
        }
        // Sin canciones NO es error aquí: DownloadManager decide (puede ser
        // un canal Topic y tocar armar la lista por discografía/búsqueda,
        // como hace /api/playlist en app.py v1.6–v1.7).
        // Reindexar tras aplanar (los canales traen tabs Videos + Shorts).
        val reindexed = items.mapIndexed { i, t -> t.copy(index = i + 1) }
        // Los Shorts quedan desmarcados por defecto: solo canciones.
        val withDefaults = reindexed.map { t ->
            if (isShortTab(t.tab) && !t.unavailable) t.copy(selected = false) else t
        }
        val lowered = url.lowercase()
        val kind = if ("list=" in lowered) "playlist"
            else if (listOf("/@", "/channel/", "/c/", "/user/", "music.youtube.com/@").any { lowered.contains(it) }) "canal"
            else "playlist"
        val titleOut = data.optString("title")
            .ifBlank { data.optString("channel").ifBlank { "Playlist" } }
        return PlaylistInfo(
            title = titleOut,
            uploader = data.optString("uploader").ifBlank { data.optString("channel") },
            items = withDefaults,
            kind = kind,
            isTopic = isTopicTitle(titleOut) || isTopicTitle(data.optString("channel")),
            isChannel = isChannelUrl(url)
        )
    }

    /**
     * Todas las canciones de un artista Topic, vía búsqueda de YouTube
     * (respaldo de la app de PC v1.6, search_artist_items en app.py).
     * Los canales Topic no tienen lista propia, pero sus canciones aparecen
     * en el buscador con el canal «<artista> - Topic»: se filtra por ese
     * canal exacto (clave normalizada) y se deduplica por id de video.
     */
    @Throws(Exception::class)
    fun searchArtistItems(artist: String, cookiesFile: File?): List<Track> {
        if (artist.isBlank()) return emptyList()
        val request = YoutubeDLRequest("ytsearchall:$artist")
            .addOption("--flat-playlist")
            .addOption("-J")
            .addOption("--no-warnings")
        if (cookiesFile != null && cookiesFile.isFile) {
            request.addOption("--cookies", cookiesFile.absolutePath)
        }
        val response = YoutubeDL.getInstance().execute(request)
        if (response.exitCode != 0) return emptyList()
        val data = JSONObject(response.out)
        val entries = data.optJSONArray("entries") ?: return emptyList()
        val wanted = setOf(titleKey(artist), titleKey("$artist - Topic"))
        val items = ArrayList<Track>()
        val seen = HashSet<String>()
        for (i in 0 until entries.length()) {
            val e = entries.optJSONObject(i) ?: continue
            val uploader = e.optString("uploader").ifBlank { e.optString("channel") }
            if (titleKey(uploader) !in wanted) continue
            val track = trackFromJson(e, items.size + 1, "") ?: continue
            if (!seen.add(track.id)) continue
            items.add(track.copy(uploader = uploader))
        }
        return items.mapIndexed { idx, t -> t.copy(index = idx + 1) }
    }

    // --- Letras (LRCLIB, v2.0): misma lógica que app.py ---

    fun cleanSongTitle(title: String): String {
        val t = Regex(
            "\\s*[\\(\\[][^)\\]]*(official|video|audio|lyric|mv|hd|4k)[^)\\]]*[\\)\\]]",
            RegexOption.IGNORE_CASE
        ).replace(title, "")
        return t.replace(Regex("\\s+"), " ").trim(' ', '-', '·')
    }

    fun cleanArtist(uploader: String): String {
        val a = uploader.trim()
        return if (a.lowercase().endsWith("- topic")) a.dropLast("- topic".length).trim() else a
    }

    /** Letra plana desde LRCLIB (sin clave), o null si no hay. */
    fun fetchLyrics(title: String, artist: String, durationSec: Long?): String? {
        fun ask(url: String): Any? {
            val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                setRequestProperty("User-Agent", "YTMusic-MP3/2.0 (Android)")
                connectTimeout = 15000
                readTimeout = 15000
            }
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
            return if (text.trimStart().startsWith("[")) JSONArray(text) else JSONObject(text)
        }

        fun plain(entry: JSONObject?): String? {
            if (entry == null || entry.optBoolean("instrumental")) return null
            val p = entry.optString("plainLyrics").trim()
            if (p.isNotEmpty()) return p
            val s = entry.optString("syncedLyrics").trim()
            if (s.isNotEmpty()) {
                val lines = s.lines().map { it.replace(Regex("^\\[[^]]*]\\s*"), "").trim() }
                    .filter { it.isNotEmpty() }
                if (lines.isNotEmpty()) return lines.joinToString("\n")
            }
            return null
        }

        fun enc(v: String) = java.net.URLEncoder.encode(v, "UTF-8")
        try {
            if (artist.isNotBlank() && durationSec != null) {
                val url = "https://lrclib.net/api/get?track_name=${enc(title)}" +
                    "&artist_name=${enc(artist)}&duration=$durationSec"
                val got = plain(ask(url) as? JSONObject)
                if (got != null) return got
            }
        } catch (e: Exception) {
            // Se cae a la búsqueda.
        }
        try {
            val url = "https://lrclib.net/api/search?track_name=${enc(title)}&artist_name=${enc(artist)}"
            val results = ask(url) as? JSONArray ?: return null
            for (i in 0 until minOf(5, results.length())) {
                val got = plain(results.optJSONObject(i))
                if (got != null) return got
            }
        } catch (e: Exception) {
            // Sin letra.
        }
        return null
    }

    /**
     * Buscador interno (v1.9, paridad con /api/search de la app de PC):
     * hasta 30 resultados de YouTube para un texto libre, sin filtrar por
     * canal y deduplicados por id de video.
     */
    @Throws(Exception::class)
    fun searchItems(query: String, cookiesFile: File?): List<Track> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val request = YoutubeDLRequest("ytsearch30:$q")
            .addOption("--flat-playlist")
            .addOption("-J")
            .addOption("--no-warnings")
        if (cookiesFile != null && cookiesFile.isFile) {
            request.addOption("--cookies", cookiesFile.absolutePath)
        }
        val response = YoutubeDL.getInstance().execute(request)
        if (response.exitCode != 0) {
            throw RuntimeException(response.err.ifBlank { "yt-dlp devolvió un error." })
        }
        val data = JSONObject(response.out)
        val entries = data.optJSONArray("entries") ?: return emptyList()
        val items = ArrayList<Track>()
        val seen = HashSet<String>()
        for (i in 0 until entries.length()) {
            val e = entries.optJSONObject(i) ?: continue
            val track = trackFromJson(e, items.size + 1, "") ?: continue
            if (!seen.add(track.id)) continue
            items.add(track)
        }
        return items.mapIndexed { idx, t -> t.copy(index = idx + 1) }
    }

    /** Aplana entries: si un elemento trae sus propios entries es una
     *  pestaña (Videos / Shorts) o sub-playlist; se recorre en profundidad. */
    private fun collectEntries(entries: org.json.JSONArray, tabName: String, out: ArrayList<Track>) {
        for (i in 0 until entries.length()) {
            val e = entries.optJSONObject(i) ?: continue
            val nested = e.optJSONArray("entries")
            if (nested != null) {
                collectEntries(nested, e.optString("title").ifBlank { tabName }, out)
                continue
            }
            val track = trackFromJson(e, out.size + 1, tabName)
            if (track != null) out.add(track)
        }
    }

    private fun trackFromJson(e: JSONObject, index: Int, tab: String = ""): Track? {
        val vid = e.optString("id").ifBlank {
            e.optString("url").substringAfter("v=").substringBefore("&")
        }
        if (vid.isBlank()) return null
        val rawTitle = e.optString("title")
        val unavailable = rawTitle.isBlank() ||
            rawTitle.startsWith("[Private") || rawTitle.startsWith("[Deleted")
        return Track(
            index = index,
            id = vid,
            title = rawTitle.ifBlank { "(sin título)" },
            uploader = e.optString("uploader")
                .ifBlank { e.optString("channel") }
                .ifBlank { e.optString("channel_id") },
            durationSec = if (e.has("duration") && !e.isNull("duration"))
                e.optLong("duration") else null,
            thumbnailUrl = "https://i.ytimg.com/vi/$vid/mqdefault.jpg",
            unavailable = unavailable,
            tab = tab
        )
    }

    /**
     * Descarga una canción como MP3 con la calidad elegida.
     * Equivale al comando de download_job() en app.py:
     * yt-dlp -x --audio-format mp3 --audio-quality <calidad>
     *   --embed-metadata --embed-thumbnail --newline --no-colors
     *   --no-playlist -o "<tmpDir>/<NN> - %(title)s.%(ext)s" <url>
     * onProgress recibe el % de la canción actual (0..100).
     */
    @Throws(Exception::class)
    fun downloadTrack(
        track: Track,
        position: Int,
        quality: String,
        tmpDir: File,
        cookiesFile: File?,
        processId: String,
        onProgress: (Float) -> Unit,
        embed: Boolean = true,
        normalize: Boolean = false,
        cutSilence: Boolean = false
    ): File? {
        val url = "https://www.youtube.com/watch?v=${track.id}"
        val request = YoutubeDLRequest(url)
            .addOption("-f", "bestaudio/best")
        // Formato (v2.0, paridad con app.py): MP3 con calidad, FLAC/WAV
        // sin pérdida u ORIGINAL sin convertir. Los filtros van con
        // alcance «ExtractAudio» (con «ffmpeg» romperían metadatos/portada).
        val fmt = quality.uppercase()
        if (fmt != "ORIGINAL") {
            request.addOption("-x")
            when (fmt) {
                "FLAC" -> request.addOption("--audio-format", "flac")
                "WAV" -> request.addOption("--audio-format", "wav")
                else -> {
                    request.addOption("--audio-format", "mp3")
                    request.addOption("--audio-quality", fmt)
                }
            }
            val af = ArrayList<String>()
            if (cutSilence) {
                af.add("silenceremove=start_periods=1:start_threshold=-50dB:start_silence=0.3")
                af.add("areverse")
                af.add("silenceremove=start_periods=1:start_threshold=-50dB:start_silence=0.3")
                af.add("areverse")
            }
            if (normalize) af.add("loudnorm=I=-14:TP=-1.5:LRA=11")
            if (af.isNotEmpty()) {
                request.addOption("--postprocessor-args", "ExtractAudio:-af " + af.joinToString(","))
            }
        }
        // Recorte (PC v1.4): --download-sections baja SOLO ese tramo y
        // --force-keyframes-at-cuts hace el corte exacto, no por keyframe.
        val trim = normalizeTrim(track)
        var suffix = ""
        if (trim != null) {
            val (tStart, tEnd) = trim
            val section = "*${fmtSecs(tStart)}-${tEnd?.let { fmtSecs(it) } ?: ""}"
            request.addOption("--download-sections", section)
            request.addOption("--force-keyframes-at-cuts")
            suffix = trimSuffix(tStart, tEnd)
        }
        if (embed) {
            request.addOption("--embed-metadata")
            request.addOption("--embed-thumbnail")
        }
        request.addOption("--newline")
            .addOption("--no-colors")
            .addOption("--no-playlist")
            .addOption("--windows-filenames")
        if (cookiesFile != null && cookiesFile.isFile) {
            request.addOption("--cookies", cookiesFile.absolutePath)
        }
        val outTemplate = File(tmpDir, "%02d - %%(title)s%s.%%(ext)s".format(position, suffix)).absolutePath
        request.addOption("-o", outTemplate)

        val response = YoutubeDL.getInstance()
            .execute(request, processId) { progress, _, _ -> onProgress(progress) }
        if (response.exitCode != 0) {
            // Antes solo se guardaban las últimas 3 líneas y luego solo
            // la última, así era imposible saber por qué fallaba.
            // Ahora se guarda el error completo (últimas 12 líneas).
            val errText = response.err.lines()
                .map { it.trim() }.filter { it.isNotEmpty() }
                .takeLast(12).joinToString("\n")
            throw RuntimeException(
                errText.ifBlank { "yt-dlp devolvió el código ${response.exitCode}." }
            )
        }
        // El archivo resultante es «<NN> - <título>.<ext>» dentro de
        // tmpDir; la extensión depende del formato elegido (v2.0).
        val wantedExt = when (fmt) {
            "FLAC" -> "flac"
            "WAV" -> "wav"
            "ORIGINAL" -> null
            else -> "mp3"
        }
        val audioExts = setOf("mp3", "flac", "wav", "opus", "m4a", "webm", "ogg")
        return tmpDir.listFiles()
            ?.filter {
                it.name.startsWith("%02d - ".format(position)) &&
                    it.extension.lowercase() in audioExts &&
                    (wantedExt == null || it.extension.equals(wantedExt, true))
            }
            ?.maxByOrNull { it.lastModified() }
    }

    fun destroyProcess(processId: String) {
        try { YoutubeDL.getInstance().destroyProcessById(processId) } catch (e: Exception) { /* noop */ }
    }
}
