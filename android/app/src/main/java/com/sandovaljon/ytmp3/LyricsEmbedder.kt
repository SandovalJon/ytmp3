package com.sandovaljon.ytmp3

import java.io.File

/**
 * Incrusta la letra en un MP3 escribiendo el marco USLT de ID3v2 a mano
 * (v2.0). La librería de ffmpeg del fork no expone ejecución propia, así
 * que la etiqueta se manipula directamente:
 * - Si el archivo ya trae ID3v2 (yt-dlp incrusta metadatos y portada), se
 *   inserta el marco USLT al final de la etiqueta y se ajusta su tamaño.
 * - Si no trae etiqueta (ruta sin incrustar), se crea una ID3v2.3 mínima
 *   con solo el USLT.
 * Devuelve true si la letra quedó escrita.
 */
object LyricsEmbedder {

    fun embed(mp3: File, lyrics: String): Boolean {
        if (lyrics.isBlank() || !mp3.isFile) return false
        return try {
            val bytes = mp3.readBytes()
            val frame = usltFrame(lyrics, v24 = false)
            val out: ByteArray
            if (bytes.size >= 10 && bytes[0] == 'I'.code.toByte() &&
                bytes[1] == 'D'.code.toByte() && bytes[2] == '3'.code.toByte()
            ) {
                val major = bytes[3].toInt() and 0xFF
                val tagSize = syncsafe(bytes, 6)
                val tagEnd = 10 + tagSize
                if (tagEnd > bytes.size) return false
                // En v2.4 el tamaño del marco va en syncsafe; se reescribe
                // el marco en ese formato si la etiqueta es 2.4.
                val frameFinal = if (major == 4) usltFrame(lyrics, v24 = true) else frame
                val newTagSize = tagSize + frameFinal.size
                val header = bytes.copyOfRange(0, 10)
                writeSyncsafe(header, 6, newTagSize)
                out = header + bytes.copyOfRange(10, tagEnd) + frameFinal +
                    bytes.copyOfRange(tagEnd, bytes.size)
            } else {
                // Sin etiqueta: ID3v2.3 nueva con solo el USLT.
                val header = ByteArray(10)
                header[0] = 'I'.code.toByte()
                header[1] = 'D'.code.toByte()
                header[2] = '3'.code.toByte()
                header[3] = 3
                header[4] = 0
                writeSyncsafe(header, 6, frame.size)
                out = header + frame + bytes
            }
            val tmp = File(mp3.parentFile, mp3.name + ".letra.tmp")
            tmp.writeBytes(out)
            if (tmp.length() <= bytes.size) {
                tmp.delete()
                return false
            }
            mp3.delete()
            tmp.renameTo(mp3)
        } catch (e: Exception) {
            false
        }
    }

    /** Marco USLT: codificación UTF-8 (0x03), idioma «eng», descriptor vacío. */
    private fun usltFrame(lyrics: String, v24: Boolean): ByteArray {
        val text = lyrics.toByteArray(Charsets.UTF_8)
        val body = ByteArray(1 + 3 + 1 + text.size)
        body[0] = 0x03
        body[1] = 'e'.code.toByte()
        body[2] = 'n'.code.toByte()
        body[3] = 'g'.code.toByte()
        body[4] = 0x00
        text.copyInto(body, 5)
        val frame = ByteArray(10 + body.size)
        "USLT".toByteArray(Charsets.US_ASCII).copyInto(frame, 0)
        if (v24) {
            writeSyncsafe(frame, 4, body.size)
        } else {
            frame[4] = (body.size ushr 24).toByte()
            frame[5] = (body.size ushr 16).toByte()
            frame[6] = (body.size ushr 8).toByte()
            frame[7] = body.size.toByte()
        }
        body.copyInto(frame, 10)
        return frame
    }

    private fun syncsafe(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0x7F) shl 21) or ((b[off + 1].toInt() and 0x7F) shl 14) or
            ((b[off + 2].toInt() and 0x7F) shl 7) or (b[off + 3].toInt() and 0x7F)

    private fun writeSyncsafe(b: ByteArray, off: Int, value: Int) {
        b[off] = ((value ushr 21) and 0x7F).toByte()
        b[off + 1] = ((value ushr 14) and 0x7F).toByte()
        b[off + 2] = ((value ushr 7) and 0x7F).toByte()
        b[off + 3] = (value and 0x7F).toByte()
    }
}
