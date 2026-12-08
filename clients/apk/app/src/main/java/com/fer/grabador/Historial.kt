package com.fer.grabador

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Historial local de envíos (reuniones grabadas y archivos de audio): es lo que
 * muestra "Envíos recientes". Solo refleja lo que la app sabe (la subida al chat);
 * el procesamiento en el servidor no se ve desde acá.
 */
object Historial {
    const val TIPO_REUNION = "reunion"
    const val TIPO_ARCHIVO = "archivo"

    const val ENVIADA = "enviada"
    const val SUBIENDO = "subiendo"
    const val FALLO = "fallo"
    const val CANCELADO = "cancelado"

    private const val NAME = "historial"
    private const val KEY = "items"
    private const val MAX = 30

    /** [detalle] es el texto chico bajo el título ("1 parte", "Archivo · 41 MB"). */
    data class Envio(
        val id: String,
        val tipo: String,
        val titulo: String,
        val detalle: String,
        val durMs: Long,
        val estado: String,
        val ts: Long,
    )

    /** Más nuevo primero. */
    @Synchronized
    fun listar(c: Context): List<Envio> {
        val crudo = sp(c).getString(KEY, "[]") ?: "[]"
        return try {
            val arr = JSONArray(crudo)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                Envio(
                    o.optString("id"), o.optString("tipo"), o.optString("titulo"),
                    o.optString("detalle"), o.optLong("durMs"), o.optString("estado"),
                    o.optLong("ts"))
            }.sortedByDescending { it.ts }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Inserta el envío o reemplaza el que tenga el mismo id. */
    @Synchronized
    fun guardar(c: Context, e: Envio) {
        val items = listar(c).filter { it.id != e.id } + e
        escribir(c, items)
    }

    /** Cambia el estado (y opcionalmente el detalle o la duración) de un envío existente. */
    @Synchronized
    fun marcar(c: Context, id: String, estado: String, detalle: String? = null, durMs: Long? = null) {
        val items = listar(c).map {
            if (it.id != id) it
            else it.copy(estado = estado, detalle = detalle ?: it.detalle, durMs = durMs ?: it.durMs)
        }
        escribir(c, items)
    }

    /** Lo que quedó "subiendo" de un proceso que murió pasa a "fallo". Llamar solo
     *  cuando NO hay un envío de archivo en curso. */
    @Synchronized
    fun cerrarHuerfanos(c: Context) {
        val items = listar(c)
        if (items.none { it.estado == SUBIENDO }) return
        escribir(c, items.map { if (it.estado == SUBIENDO) it.copy(estado = FALLO) else it })
    }

    private fun escribir(c: Context, items: List<Envio>) {
        val arr = JSONArray()
        items.sortedByDescending { it.ts }.take(MAX).forEach { e ->
            arr.put(JSONObject()
                .put("id", e.id).put("tipo", e.tipo).put("titulo", e.titulo)
                .put("detalle", e.detalle).put("durMs", e.durMs)
                .put("estado", e.estado).put("ts", e.ts))
        }
        sp(c).edit().putString(KEY, arr.toString()).apply()
    }

    private fun sp(c: Context) = c.getSharedPreferences(NAME, Context.MODE_PRIVATE)
}
