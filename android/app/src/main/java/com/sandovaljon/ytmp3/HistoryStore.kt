package com.sandovaljon.ytmp3

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Una descarga terminada, guardada en el historial (v2.0). */
data class HistoryEntry(
    val id: String,
    val ts: Long,
    val title: String,
    val format: String,
    val total: Int,
    val done: Int,
    val failed: Int,
    val failedTracks: List<Track>
)

/**
 * Historial persistente (v2.0): últimos 50 trabajos terminados en
 * filesDir/history.json, con las pistas fallidas para reintentarlas.
 */
object HistoryStore {
    private const val MAX_ENTRIES = 50

    private fun file(context: Context) = File(context.filesDir, "history.json")

    fun load(context: Context): List<HistoryEntry> {
        return try {
            val f = file(context)
            if (!f.isFile) return emptyList()
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val failedArr = o.optJSONArray("failed") ?: JSONArray()
                val failed = (0 until failedArr.length()).mapNotNull { j ->
                    val t = failedArr.optJSONObject(j) ?: return@mapNotNull null
                    Track(
                        id = t.optString("id"),
                        title = t.optString("title"),
                        uploader = t.optString("uploader"),
                        durationSec = if (t.has("duration") && !t.isNull("duration")) {
                            t.optLong("duration")
                        } else {
                            null
                        },
                        thumbnailUrl = "",
                        unavailable = false,
                        index = t.optInt("num"),
                        listTitle = t.optString("listTitle"),
                        selected = true,
                        forced = true
                    )
                }
                HistoryEntry(
                    id = o.optString("id"),
                    ts = o.optLong("ts"),
                    title = o.optString("title"),
                    format = o.optString("format"),
                    total = o.optInt("total"),
                    done = o.optInt("done"),
                    failed = o.optInt("failed"),
                    failedTracks = failed
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun add(context: Context, entry: HistoryEntry) {
        try {
            val entries = (listOf(entry) + load(context)).take(MAX_ENTRIES)
            val arr = JSONArray()
            for (e in entries) {
                val failed = JSONArray()
                for (t in e.failedTracks) {
                    failed.put(JSONObject()
                        .put("id", t.id)
                        .put("title", t.title)
                        .put("uploader", t.uploader)
                        .put("duration", t.durationSec ?: JSONObject.NULL)
                        .put("num", t.index)
                        .put("listTitle", t.listTitle))
                }
                arr.put(JSONObject()
                    .put("id", e.id)
                    .put("ts", e.ts)
                    .put("title", e.title)
                    .put("format", e.format)
                    .put("total", e.total)
                    .put("done", e.done)
                    .put("failed", e.failed)
                    .put("failed", failed))
            }
            file(context).writeText(arr.toString(), Charsets.UTF_8)
        } catch (e: Exception) {
            // El historial es un extra: nunca debe tumbar una descarga.
        }
    }

    fun clear(context: Context) {
        try {
            file(context).delete()
        } catch (e: Exception) {
            // Sin más.
        }
    }
}
