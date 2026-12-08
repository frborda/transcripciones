package com.fer.grabador

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Actualización desde la propia app: consulta un version.json publicado, descarga el APK,
 * lo verifica (SHA-256, paquete y número de versión) y lo instala con PackageInstaller.
 */
object Actualizador {
    data class Info(
        val versionCode: Int,
        val versionName: String,
        val url: String,
        val sha256: String,
        val tamano: Long,
        val notas: String,
    )

    const val F_NADA = ""
    const val F_DESCARGANDO = "descargando"
    const val F_INSTALANDO = "instalando"
    const val F_ERROR = "error"
    const val ACCION_ESTADO = "com.fer.grabador.ESTADO_INSTALACION"

    private const val MAX_BYTES = 200L * 1024 * 1024
    private const val INTERVALO_MS = 6L * 60 * 60 * 1000

    @Volatile var disponible: Info? = null
    @Volatile var fase = F_NADA
    @Volatile var pct = 0
    @Volatile var mensaje = ""

    @Volatile private var consultando = false

    /** elapsedRealtime de la última consulta que respondió 200; 0 = nunca en este proceso. */
    @Volatile private var ultimaConsulta = 0L

    fun habilitado(): Boolean = BuildConfig.UPDATE_URL.isNotEmpty()

    private fun enCurso() = fase == F_DESCARGANDO || fase == F_INSTALANDO

    /**
     * Consulta en un hilo propio. Sin forzar: como mucho una vez cada 6 horas.
     * alTerminar corre en el hilo principal: null = no se pudo consultar;
     * false = no hay nada nuevo; true = hay una versión nueva.
     */
    fun comprobar(ctx: Context, forzar: Boolean, alTerminar: ((Boolean?) -> Unit)? = null) {
        val app = ctx.applicationContext
        val main = Handler(Looper.getMainLooper())
        fun fin(r: Boolean?) {
            if (alTerminar != null) main.post { alTerminar(r) }
        }
        if (!habilitado()) {
            fin(false)
            return
        }
        if (enCurso()) {
            fin(disponible != null)
            return
        }
        if (!forzar) {
            val ultima = ultimaConsulta
            if (ultima != 0L && android.os.SystemClock.elapsedRealtime() - ultima < INTERVALO_MS) {
                fin(disponible != null)
                return
            }
        }
        if (consultando) {
            fin(null)
            return
        }
        consultando = true
        Thread {
            var resultado: Boolean? = null
            try {
                val con = URL(BuildConfig.UPDATE_URL).openConnection() as HttpURLConnection
                try {
                    con.connectTimeout = 10_000
                    con.readTimeout = 10_000
                    con.instanceFollowRedirects = false
                    con.setRequestProperty("Cache-Control", "no-cache")
                    if (con.responseCode == 200) {
                        val texto = con.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
                        val j = JSONObject(texto)
                        val code = j.getInt("versionCode")
                        val name = j.getString("versionName")
                        val apk = j.getString("apk")
                        val sha = j.getString("sha256").trim()
                        val tam = j.optLong("tamano", 0L)
                        val notas = j.optString("notas", "")
                        val base = URL(BuildConfig.UPDATE_URL)
                        val destino = URL(base, apk)
                        val mismoOrigen = destino.protocol == base.protocol &&
                            destino.host.equals(base.host, ignoreCase = true)
                        if (!mismoOrigen) throw IllegalStateException("host distinto")
                        if (code > BuildConfig.VERSION_CODE) {
                            disponible = Info(code, name, destino.toString(), sha, tam, notas)
                            resultado = true
                        } else {
                            disponible = null
                            resultado = false
                        }
                        ultimaConsulta = android.os.SystemClock.elapsedRealtime()
                    }
                } finally {
                    con.disconnect()
                }
            } catch (e: Exception) {
                resultado = null
            }
            consultando = false
            fin(resultado)
        }.start()
    }

    /** Descarga, verifica e instala la versión disponible (hilo propio). */
    fun descargarEInstalar(ctx: Context) {
        val app = ctx.applicationContext
        val info = disponible ?: return
        if (enCurso()) return
        if (RecordService.corriendo || RecordService.probando || RecordService.enviandoArchivo) return
        fase = F_DESCARGANDO
        pct = 0
        mensaje = ""
        Thread {
            var archivo: File? = null
            try {
                val dir = File(app.cacheDir, "actualizacion")
                dir.mkdirs()
                dir.listFiles()?.forEach { it.delete() }
                if (info.tamano > MAX_BYTES) throw IllegalStateException("El archivo publicado es demasiado grande")
                val f = File(dir, "grabador-${info.versionCode}.apk")
                archivo = f
                descargar(info, f)

                val sha = sha256(f)
                if (!sha.equals(info.sha256, ignoreCase = true)) {
                    throw IllegalStateException("El archivo descargado no coincide con el publicado")
                }
                val pi = app.packageManager.getPackageArchiveInfo(f.absolutePath, 0)
                val codigo = if (pi == null) -1L else if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode
                    else @Suppress("DEPRECATION") pi.versionCode.toLong()
                if (pi == null || pi.packageName != app.packageName || codigo <= BuildConfig.VERSION_CODE) {
                    throw IllegalStateException("El archivo publicado no es una versión más nueva de esta app")
                }

                fase = F_INSTALANDO
                instalar(app, f)
            } catch (e: Exception) {
                fase = F_ERROR
                mensaje = if (e is IllegalStateException && !e.message.isNullOrEmpty()) e.message!!
                    else "No se pudo actualizar: ${e.javaClass.simpleName}" +
                        (if (e.message.isNullOrEmpty()) "" else " (${e.message})")
                archivo?.delete()
            }
        }.start()
    }

    private fun descargar(info: Info, destino: File) {
        val con = URL(info.url).openConnection() as HttpURLConnection
        try {
            con.connectTimeout = 15_000
            con.readTimeout = 60_000
            con.instanceFollowRedirects = false
            con.setRequestProperty("Cache-Control", "no-cache")
            if (con.responseCode != 200) {
                throw IllegalStateException("No se pudo descargar (código ${con.responseCode})")
            }
            val largo = con.contentLengthLong
            if (largo > MAX_BYTES) throw IllegalStateException("El archivo publicado es demasiado grande")
            val total = if (largo > 0) largo else info.tamano
            var leido = 0L
            con.inputStream.use { entrada ->
                destino.outputStream().use { salida ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = entrada.read(buf)
                        if (n < 0) break
                        salida.write(buf, 0, n)
                        leido += n
                        if (leido > MAX_BYTES) throw IllegalStateException("El archivo publicado es demasiado grande")
                        if (total > 0) pct = (leido * 100 / total).toInt().coerceIn(0, 100)
                    }
                }
            }
            pct = 100
        } finally {
            con.disconnect()
        }
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { i ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = i.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun instalar(app: Context, f: File) {
        val pinst = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(app.packageName)
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = pinst.createSession(params)
        val sesion = pinst.openSession(id)
        try {
            f.inputStream().use { entrada ->
                sesion.openWrite("base.apk", 0, f.length()).use { salida ->
                    entrada.copyTo(salida)
                    sesion.fsync(salida)
                }
            }
            val intent = Intent(app, ActualizacionReceiver::class.java).setAction(ACCION_ESTADO)
            val pend = PendingIntent.getBroadcast(
                app, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
            sesion.commit(pend.intentSender)
        } catch (e: Exception) {
            sesion.abandon()
            throw e
        } finally {
            sesion.close()
        }
    }

    /** Lo llama el receiver con el resultado del instalador. */
    fun resultadoInstalacion(ok: Boolean, detalle: String) {
        if (ok) {
            fase = F_NADA
            disponible = null
        } else {
            fase = F_ERROR
            mensaje = "No se pudo instalar: $detalle"
        }
    }
}
