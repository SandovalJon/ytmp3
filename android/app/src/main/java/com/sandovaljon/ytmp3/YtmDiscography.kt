package com.sandovaljon.ytmp3

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Discografía oficial del artista, sin el tope de 20 del buscador
 * (paridad con la app de PC v1.7, discography_items en app.py).
 *
 * Se usa la API interna (Innertube) del cliente web de YouTube Music.
 * La clave pública del cliente WEB_REMIX NO se guarda en el código
 * (PC v1.8): se lee en tiempo de ejecución desde la propia página de
 * music.youtube.com, que es donde viaja publicada, y se cachea.
 */
object YtmDiscography {

    @Volatile private var apiKeyCache: String? = null

    private val ctx = JSONObject().put(
        "context", JSONObject().put(
            "client", JSONObject()
                .put("clientName", "WEB_REMIX")
                .put("clientVersion", "1.20241127.01.00")
                .put("hl", "en")
                .put("gl", "US")
        )
    )

    private fun fetchText(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 30000
        conn.readTimeout = 60000
        conn.setRequestProperty(
            "User-Agent",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0 Safari/537.36"
        )
        conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        return conn.inputStream.bufferedReader().use { it.readText() }
    }

    /** Clave pública de Innertube leída de music.youtube.com (PC v1.8). */
    fun apiKey(): String {
        apiKeyCache?.let { return it }
        val html = fetchText("https://music.youtube.com/")
        val m = Regex("\"INNERTUBE_API_KEY\"\\s*:\\s*\"([^\"]+)\"").find(html)
            ?: throw RuntimeException("No se pudo leer la clave pública de YouTube Music")
        val key = m.groupValues[1]
        apiKeyCache = key
        return key
    }

    private fun browse(extra: Map<String, Any>): JSONObject {
        val payload = JSONObject(ctx.toString())
        for ((k, v) in extra) payload.put(k, v)
        val conn = URL("https://music.youtube.com/youtubei/v1/browse?key=${apiKey()}")
            .openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 30000
        conn.readTimeout = 60000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("User-Agent", "Mozilla/5.0")
        conn.setRequestProperty("Origin", "https://music.youtube.com")
        conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
        val text = conn.inputStream.bufferedReader().use { it.readText() }
        return JSONObject(text)
    }

    /** Todos los valores de una clave en el JSON, en profundidad (app.py). */
    private fun findValues(obj: Any?, key: String, out: ArrayList<Any?>) {
        when (obj) {
            is JSONObject -> {
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = obj.opt(k)
                    if (k == key) out.add(v)
                    findValues(v, key, out)
                }
            }
            is JSONArray -> for (i in 0 until obj.length()) findValues(obj.opt(i), key, out)
        }
    }

    private fun continuationToken(data: JSONObject): String? {
        val toks = ArrayList<Any?>()
        findValues(data, "nextContinuationData", toks)
        for (t in toks) {
            if (t is JSONObject) {
                val c = t.optString("continuation")
                if (c.isNotBlank()) return c
            }
        }
        val rends = ArrayList<Any?>()
        findValues(data, "continuationItemRenderer", rends)
        for (r in rends) {
            if (r !is JSONObject) continue
            val tok = r.optJSONObject("continuationEndpoint")
                ?.optJSONObject("continuationCommand")
                ?.optString("token")
            if (!tok.isNullOrBlank()) return tok
        }
        return null
    }

    /** UC… de 24 caracteres dentro de la URL del canal, o null (app.py). */
    fun extractChannelId(url: String): String? =
        Regex("(UC[0-9A-Za-z_-]{22})").find(url)?.groupValues?.get(1)

    /** IDs de lanzamientos (MPRE…) de la discografía oficial del artista. */
    fun discographyReleaseIds(channelId: String): List<String> {
        val artistPage = browse(mapOf("browseId" to channelId))
        val mpadId = "MPAD$channelId"
        val endpoints = ArrayList<Any?>()
        findValues(artistPage, "browseEndpoint", endpoints)
        var params: String? = null
        for (ep in endpoints) {
            if (ep is JSONObject && ep.optString("browseId") == mpadId) {
                val p = ep.optString("params")
                if (p.isNotBlank()) { params = p; break }
            }
        }
        if (params == null) return emptyList()
        val releases = ArrayList<String>()
        val seen = HashSet<String>()
        fun collect(data: JSONObject) {
            val bids = ArrayList<Any?>()
            findValues(data, "browseId", bids)
            for (b in bids) {
                if (b is String && b.startsWith("MPRE") && seen.add(b)) releases.add(b)
            }
        }
        var data = browse(mapOf("browseId" to mpadId, "params" to params))
        collect(data)
        repeat(10) {
            val tok = continuationToken(data) ?: return@repeat
            data = browse(mapOf("continuation" to tok))
            val before = releases.size
            collect(data)
            if (releases.size == before && continuationToken(data) == null) return@repeat
        }
        return releases
    }

    private fun releasePlaylistId(mpre: String): String? {
        val data = browse(mapOf("browseId" to mpre))
        val pids = ArrayList<Any?>()
        findValues(data, "playlistId", pids)
        for (p in pids) {
            if (p is String && p.startsWith("OLAK")) return p
        }
        return null
    }

    /**
     * (canciones, nº de lanzamientos): todas las pistas de la discografía
     * oficial. Cada lanzamiento aporta su playlist completa y las pistas se
     * juntan sin duplicadas, en orden de lanzamiento (app.py v1.7).
     */
    suspend fun discographyItems(
        channelId: String,
        cookiesFile: File?
    ): Pair<List<Track>, Int> = coroutineScope {
        val releases = discographyReleaseIds(channelId)
        if (releases.isEmpty()) return@coroutineScope emptyList<Track>() to 0
        val olaks = releases.map { mpre ->
            async { try { releasePlaylistId(mpre) } catch (e: Exception) { null } }
        }.awaitAll()
        val perRelease = olaks.map { olak ->
            async {
                if (olak == null) emptyList()
                else try {
                    YtDlpEngine.loadPlaylist(
                        "https://music.youtube.com/playlist?list=$olak", cookiesFile
                    ).items
                } catch (e: Exception) {
                    emptyList()
                }
            }
        }.awaitAll()
        val items = ArrayList<Track>()
        val seen = HashSet<String>()
        for (tracks in perRelease) {
            for (t in tracks) {
                if (seen.add(t.id)) items.add(t)
            }
        }
        items.mapIndexed { i, t -> t.copy(index = i + 1) } to releases.size
    }
}
