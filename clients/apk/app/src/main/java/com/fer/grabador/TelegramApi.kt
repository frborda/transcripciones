package com.fer.grabador

import org.json.JSONObject
import java.io.DataOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/** Cliente mínimo de la Bot API de Telegram (sin dependencias externas). */
object TelegramApi {

    private fun api(token: String, metodo: String) =
        URL("${BuildConfig.API_BASE}/bot$token/$metodo")

    /** Código HTTP de la respuesta (200 = OK), o -1 si falló la red/conexión.
     *  Devolver el código deja que el llamador distinga un error permanente
     *  (4xx: token/chat/tamaño) de uno transitorio (red, 5xx, 429). */
    fun sendMessage(token: String, chatId: String, texto: String): Int {
        val con = api(token, "sendMessage").openConnection() as HttpURLConnection
        return try {
            con.requestMethod = "POST"
            con.doOutput = true
            con.connectTimeout = 15000
            con.readTimeout = 30000
            con.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
            val body = "chat_id=" + URLEncoder.encode(chatId, "UTF-8") +
                    "&text=" + URLEncoder.encode(texto, "UTF-8")
            con.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            con.responseCode
        } catch (e: Exception) {
            -1
        } finally {
            con.disconnect()
        }
    }

    /** Devuelto por [sendDocument] si el llamador canceló la subida. */
    const val CANCELADO = -2

    /** MIME según la extensión del nombre. */
    fun mimeDe(nombre: String): String =
        when (nombre.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
            "m4a", "mp4", "m4b", "aac" -> "audio/mp4"
            "mp3" -> "audio/mpeg"
            "ogg", "oga", "opus" -> "audio/ogg"
            "wav" -> "audio/wav"
            "flac" -> "audio/flac"
            "webm" -> "audio/webm"
            "3gp", "amr" -> "audio/3gpp"
            else -> "audio/mpeg"
        }

    private fun limpiarNombre(n: String) =
        n.replace('"', '_').replace('\\', '_').replace('/', '_')
            .replace('\r', '_').replace('\n', '_')

    /** Sube [archivo] como documento. Devuelve el código HTTP, -1 si falló la red
     *  o [CANCELADO] si [cancelado] dio true (se corta la conexión). */
    fun sendDocument(token: String, chatId: String, archivo: File,
                     nombre: String = archivo.name,
                     mime: String = "audio/mp4",
                     onProgreso: ((enviados: Long, total: Long) -> Unit)? = null,
                     cancelado: (() -> Boolean)? = null): Int {
        val boundary = "----grabador" + System.currentTimeMillis()
        val con = api(token, "sendDocument").openConnection() as HttpURLConnection
        var corte = false
        return try {
            con.requestMethod = "POST"
            con.doOutput = true
            con.connectTimeout = 20000
            con.readTimeout = 300000
            con.setChunkedStreamingMode(64 * 1024)
            con.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            val total = archivo.length()
            DataOutputStream(con.outputStream).use { out ->
                fun txt(t: String) = out.write(t.toByteArray(Charsets.UTF_8))
                txt("--$boundary\r\n")
                txt("Content-Disposition: form-data; name=\"chat_id\"\r\n\r\n")
                txt(chatId)
                txt("\r\n--$boundary\r\n")
                txt("Content-Disposition: form-data; name=\"document\"; filename=\"${limpiarNombre(nombre)}\"\r\n")
                txt("Content-Type: $mime\r\n\r\n")
                archivo.inputStream().use { inp ->
                    val buf = ByteArray(64 * 1024)
                    var enviados = 0L
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        enviados += n
                        onProgreso?.invoke(enviados, total)
                        if (cancelado?.invoke() == true) { corte = true; con.disconnect(); break }
                    }
                }
                if (!corte) txt("\r\n--$boundary--\r\n")
            }
            if (corte) CANCELADO else con.responseCode
        } catch (e: Exception) {
            if (corte || cancelado?.invoke() == true) CANCELADO else -1
        } finally {
            con.disconnect()
        }
    }

    /** chat_id del último mensaje que recibió el bot (mandale algo al bot antes de tocar Detectar). */
    fun detectarChatId(token: String): String? {
        val con = api(token, "getUpdates").openConnection() as HttpURLConnection
        return try {
            con.connectTimeout = 15000
            con.readTimeout = 30000
            val json = con.inputStream.bufferedReader().readText()
            val res = JSONObject(json).getJSONArray("result")
            if (res.length() == 0) return null
            res.getJSONObject(res.length() - 1)
                .optJSONObject("message")
                ?.getJSONObject("chat")
                ?.getLong("id")
                ?.toString()
        } catch (e: Exception) {
            null
        } finally {
            con.disconnect()
        }
    }
}
