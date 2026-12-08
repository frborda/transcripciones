package com.fer.grabador

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.provider.OpenableColumns
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.media.VolumeProviderCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue

/**
 * Servicio en primer plano: graba con la pantalla apagada/bloqueada.
 *
 * La captura la hace CapturaAudio (AudioRecord + encoder AAC propio): las partes
 * rotan SIN perder audio (solo cambia el archivo de salida) y el corte automático
 * lo decide un VAD neuronal (Silero) que detecta el FIN de una frase hablada, no
 * una simple caída de energía. Una parte sin habla no se sube (se aparta).
 *
 * - INICIAR: manda "inicio" por el bot y arranca la captura.
 * - CORTAR (manual, por volumen o automático en la primera pausa tras el
 *   intervalo): cierra la parte y sigue grabando en la siguiente, sin hueco.
 * - FINALIZAR: cierra y sube lo pendiente, manda "fin" y vuelve al reposo.
 *
 * Las subidas van en una cola FIFO con reintentos: el "fin" siempre sale
 * después de la última parte.
 */
class RecordService : Service(), CapturaAudio.Listener {

    companion object {
        const val ACTION_START = "com.fer.grabador.START"
        const val ACTION_CUT = "com.fer.grabador.CUT"
        const val ACTION_FINISH = "com.fer.grabador.FINISH"
        const val ACTION_SHOW = "com.fer.grabador.SHOW"    // notificación persistente (reposo)
        const val ACTION_EXIT = "com.fer.grabador.EXIT"    // salir: cierra app y notificación
        const val ACTION_TEST = "com.fer.grabador.TEST"    // prueba de mic (no graba ni sube)
        const val ACTION_EQ_AUTO = "com.fer.grabador.EQ_AUTO"  // busca la mejor EQ (toggle)
        // enviar un archivo de audio ya grabado: el Intent lleva el Uri en `data`
        // (con FLAG_GRANT_READ_URI_PERMISSION) y EXTRA_NOMBRE / EXTRA_DUR_MS
        const val ACTION_SEND_FILE = "com.fer.grabador.SEND_FILE"
        const val ACTION_CANCEL_FILE = "com.fer.grabador.CANCEL_FILE"
        const val EXTRA_NOMBRE = "nombre"
        const val EXTRA_DUR_MS = "dur_ms"
        const val BC_SALIR = "com.fer.grabador.BC_SALIR"   // broadcast para cerrar la Activity
        const val CANAL = "grabacion"
        // extensiones que el servidor conserva; el resto se convierte a .m4a
        private val EXT_SERVIDOR = setOf("m4a", "mp3", "wav", "ogg", "oga", "opus",
            "aac", "flac", "mp4", "webm", "m4b")

        // 300 ms de "sin voz" (VAD suavizado) bastan para cortar: el suavizado de la
        // probabilidad (~200 ms de caída) ya cubre los cierres internos de una
        // palabra, así que esto corta en el hueco ENTRE palabras/frases sin esperar
        // un silencio largo. La rotación no pierde audio (solo cambia el archivo),
        // por lo que cortar en un hueco corto no cuesta nada.
        const val PAUSA_CORTE_MS = 300
        const val MAX_ESPERA_MS = 30_000L  // si no hay pausa tras el intervalo, cortar igual
        const val TOPE_PARTE_MS = 45 * 60 * 1000L  // tope duro por parte (evita el 413 de Telegram)
        const val HABLA_MIN_MS = 1500L     // una parte con menos habla que esto NO se sube

        // auto-EQ: histéresis y habla mínima por curva (frames de 32 ms de HABLA)
        const val MARGEN_EQ = 3            // puntos para destronar al líder
        const val HABLA_CURVA = 90         // por curva (~3 s de habla real)
        const val HABLA_CONFIRMA = 150     // en la confirmación final (~5 s)

        @Volatile var corriendo = false
        @Volatile var estado = "detenido"

        // estado en vivo para la pantalla (la Activity lo lee cada segundo)
        @Volatile var sesionId = ""
        @Volatile var parteN = 0
        @Volatile var pendientesN = 0
        @Volatile var tParte = 0L
        @Volatile var tTotal = 0L
        @Volatile var subiendoAhora = ""
        @Volatile var grabandoArchivo = ""
        @Volatile var nivelN = 0           // nivel SNR 0..100 (señal sobre el ruido)
        @Volatile var hablaN = false       // el VAD detecta habla ahora
        @Volatile var vadN = false         // true = VAD neuronal activo (no energía)
        @Volatile var probando = false     // modo prueba de micrófono (no graba nada)
        @Volatile var nsN = false          // supresión de ruido del DSP activa
        @Volatile var dbCrudoN = -90       // nivel crudo del mic (dBFS), para la prueba
        @Volatile var ganN = 1.0           // ganancia digital aplicada, para la prueba
        @Volatile var probN = 0f           // probabilidad de voz de Silero (en vivo)
        @Volatile var calidadN = -1        // claridad de la voz 0..100 (-1 sin datos)
        @Volatile var eqAutoEstado = ""    // progreso del auto-EQ ("" = apagado)
        @Volatile var finalizandoN = false // Finalizar tocado: se sube lo pendiente

        // envío de un archivo de audio (sin grabar): estado en vivo para la pantalla
        const val FASE_COPIANDO = "copiando"
        const val FASE_CONVIRTIENDO = "convirtiendo"
        const val FASE_SUBIENDO = "subiendo"
        @Volatile var enviandoArchivo = false
        @Volatile var envioNombre = ""
        @Volatile var envioFase = ""        // una de las FASE_*
        @Volatile var envioPct = 0          // 0..100 de la fase actual
        @Volatile var envioDetalle = ""     // p. ej. "25 de 41 MB" o "parte 2 de 5"
        @Volatile var envioCancelable = true
    }

    private sealed class Trabajo {
        class Audio(val f: File) : Trabajo()
        class Texto(val t: String) : Trabajo()
        object Fin : Trabajo()
    }

    private var captura: CapturaAudio? = null
    @Volatile private var parte = 0            // lo leen uploader y el hilo de captura
    private var sesion = ""
    @Volatile private var finalizando = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var mediaSession: MediaSessionCompat? = null
    private var ultimoCorteVol = 0L
    private val handler = Handler(Looper.getMainLooper())
    private val cola = LinkedBlockingQueue<Trabajo>()
    private var uploader: Thread? = null
    @Volatile private var uploaderActivo = false

    // --- máquina de corte (la alimenta onFrame, en el hilo de captura) ---
    @Volatile private var armado = false       // el intervalo venció: cortar en la próxima pausa
    @Volatile private var armadoDesde = 0L
    private var bajosMs = 0                    // ms seguidos sin habla (solo hilo de captura)
    private var tapadoMs = 0
    private var satMs = 0
    @Volatile private var avisoDado = false    // un aviso (tapado/saturado) por parte
    @Volatile private var cortePedido = false  // evita duplicar el post de un corte

    // al vencer el intervalo no se corta de una: se ARMA y el VAD elige la pausa
    private val corteAuto = Runnable {
        if (corriendo && !finalizando) {
            bajosMs = 0
            armadoDesde = SystemClock.elapsedRealtime()
            armado = true
            estado = "grabando parte $parte (corta en la próxima pausa)"
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> if (enviandoArchivo) estado = "hay un envío de archivo en curso"
                            else iniciar()
            ACTION_CUT -> if (corriendo && !finalizando) {
                rotar()
                reprogramarAuto()
            }
            ACTION_FINISH -> finalizar()
            ACTION_SHOW -> if (!corriendo && !probando && !enviandoArchivo) mostrarIdle()
            ACTION_EXIT -> salir()
            ACTION_TEST -> if (enviandoArchivo) estado = "hay un envío de archivo en curso"
                           else if (probando) detenerTest(null)
                           else if (!corriendo) empezarTest()
            ACTION_EQ_AUTO -> if (!enviandoArchivo) toggleEqAuto()
            ACTION_SEND_FILE -> enviarArchivo(intent)
            ACTION_CANCEL_FILE -> cancelarEnvio = true
            // intent null = el sistema reinició el servicio (START_STICKY) tras matarlo:
            // si había una grabación en curso, retomarla; si no, quedarse en reposo
            else -> if (enviandoArchivo) { /* envío en curso: no tocar */ }
                    else if (!corriendo && Prefs.sesionActiva(this).isNotEmpty()) iniciar()
                    else if (!corriendo) mostrarIdle()
        }
        return START_STICKY
    }

    /** Notificación persistente en reposo (sin grabar): acciones Iniciar / Salir. */
    private fun mostrarIdle() {
        crearCanal()
        if (estado == "detenido") estado = "listo para grabar"
        val n = notif(estado)
        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(1, n)
        }
    }

    /** Salir: cierra la Activity (broadcast), saca la notificación y apaga el servicio. */
    private fun salir() {
        if (enviandoArchivo) {
            estado = "envío en curso: esperá o cancelalo"
            notificar(estado)
            return
        }
        if (probando) {  // cerrar la prueba primero, después salir
            detenerTest { salir() }
            return
        }
        if (corriendo) {
            estado = if (finalizando) "subiendo lo pendiente: esperá para salir"
                     else "grabación en curso: finalizá antes de salir"
            notificar(estado)
            return
        }
        sendBroadcast(Intent(BC_SALIR).setPackage(packageName))
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ---------- ecualización automática: prueba curvas y fija la mejor ----------
    //
    // FASE 1 recorre la curva ACTUAL + 7 presets (búsqueda gruesa); FASE 2
    // refina la ganadora banda por banda de a ±3 dB; FASE 3 es una
    // CONFIRMACIÓN contra plano con medición larga: si la ganadora no le gana
    // claramente a plano en la revancha, queda plano (nunca se fija una curva
    // que no demuestre valor).
    //
    // La métrica es la CONFIANZA de Silero sobre el habla (confianzaVoz), no el
    // índice de claridad: la parte SNR de la claridad usa el piso de ruido
    // adaptativo, que tarda en re-aprenderse tras cada cambio de curva y le
    // regala puntaje a las curvas que amplifican. La confianza es justa (la
    // entrada del VAD va normalizada y no depende del piso).
    //
    // Contra el ruido de medición (cada curva se mide sobre habla DISTINTA):
    // margen de +3 para destronar al líder, ≥90 frames de habla por curva
    // (150 en la confirmación) y la ganadora de cada fase se RE-mide al abrir
    // la siguiente como línea de base fresca.

    private data class Curva(val g: Float, val m: Float, val p: Float) {
        // corto: va en el estado de la tarjeta (el diálogo de EQ muestra el detalle)
        override fun toString() = "g%+.1f m%+.1f p%+.1f".format(g, m, p)
    }

    private val eqPresets = listOf(
        Curva(0f, 0f, 0f),      // plano
        Curva(-8f, 0f, 0f),     // anti-retumbe
        Curva(0f, -6f, 0f),     // anti-caja (eco de sala)
        Curva(0f, 0f, 6f),      // presencia
        Curva(-4f, -4f, 6f),    // voz lejana
        Curva(-6f, -3f, 3f),    // sala viva
        Curva(0f, -3f, 9f),     // máxima inteligibilidad
    )

    @Volatile private var eqFase = 0          // 0 = apagado; 1..3 = buscando
    private var eqCandidatas = listOf<Curva>()
    private var eqIdx = 0
    private var eqMejor = Curva(0f, 0f, 0f)
    private var eqMejorScore = -1
    private var eqCandidataDesde = 0L
    private var eqInicioAuto = 0L

    private val eqTick = object : Runnable {
        override fun run() {
            pasoEqAuto()
            if (eqFase > 0) handler.postDelayed(this, 500)
        }
    }

    private fun toggleEqAuto() {
        if (eqFase > 0) { terminarEqAuto(); return }  // segundo toque: fija la mejor ya
        if (!corriendo && !probando) empezarTest()
        if (captura == null) return  // sin permiso de mic: empezarTest ya avisó
        if (probando) {  // darle aire a la búsqueda completa (~2 min hablando)
            handler.removeCallbacks(testTimeout)
            handler.postDelayed(testTimeout, 300_000)
        }
        eqInicioAuto = SystemClock.elapsedRealtime()
        // la curva ACTUAL compite: si lo que había era mejor que todos los
        // presets, el auto no la empeora
        val actual = Curva(Ajustes.eqGraves, Ajustes.eqMedios, Ajustes.eqPresencia)
        eqMejor = actual
        eqMejorScore = -1
        eqFase = 1
        eqCandidatas = (listOf(actual) + eqPresets).distinct()
        eqIdx = 0
        aplicarCandidata(eqCandidatas[0])
        handler.removeCallbacks(eqTick)
        handler.postDelayed(eqTick, 500)
    }

    private fun aplicarCandidata(c: Curva) {
        Ajustes.eqGraves = c.g
        Ajustes.eqMedios = c.m
        Ajustes.eqPresencia = c.p
        captura?.reiniciarCalidad()
        eqCandidataDesde = SystemClock.elapsedRealtime()
    }

    private fun pasoEqAuto() {
        if (eqFase <= 0) return
        val c = captura
        val ahora = SystemClock.elapsedRealtime()
        // la captura se cerró (fin de prueba/grabación) o pasaron 6 min: cerrar
        if (c == null || ahora - eqInicioAuto > 6 * 60_000L) {
            terminarEqAuto(); return
        }
        if (!c.usandoVad) {  // sin Silero no hay métrica de confianza que valga
            handler.removeCallbacks(eqTick)
            eqFase = 0
            eqAutoEstado = ""
            estado = "EQ auto cancelada: el VAD neuronal no está activo"
            return
        }
        val nec = if (eqFase == 3) HABLA_CONFIRMA else HABLA_CURVA
        val muestras = c.muestrasVozCal
        eqAutoEstado = "EQ auto F$eqFase/3 · curva ${eqIdx + 1}/${eqCandidatas.size}" +
                " · habla ${muestras.coerceAtMost(nec)}/$nec"
        val score = c.confianzaVoz
        if (score < 0 || muestras < nec || ahora - eqCandidataDesde < 3500) return
        // candidata medida: destronar solo con margen (el habla cambia entre
        // curvas; sin histéresis la búsqueda persigue ruido de medición)
        if (eqMejorScore < 0 || score > eqMejorScore + MARGEN_EQ) {
            eqMejorScore = score
            eqMejor = eqCandidatas[eqIdx]
        }
        eqIdx++
        if (eqIdx < eqCandidatas.size) {
            aplicarCandidata(eqCandidatas[eqIdx])
            return
        }
        when (eqFase) {
            1 -> { eqFase = 2; eqCandidatas = vecinos(eqMejor, 3f) }
            // confirmación: plano primero (línea de base) y la ganadora debe
            // ganarle por margen en una medición LARGA; si no, queda plano
            2 -> { eqFase = 3; eqCandidatas = listOf(Curva(0f, 0f, 0f), eqMejor).distinct() }
            else -> { terminarEqAuto(); return }
        }
        eqIdx = 0
        eqMejorScore = -1  // re-medir la línea de base con habla fresca
        aplicarCandidata(eqCandidatas[0])
    }

    /** La ganadora misma + cada banda ±paso (hill-climb de una pasada). */
    private fun vecinos(c: Curva, paso: Float): List<Curva> {
        fun cl(v: Float) = v.coerceIn(-12f, 12f)
        return listOf(
            c,
            c.copy(g = cl(c.g - paso)), c.copy(g = cl(c.g + paso)),
            c.copy(m = cl(c.m - paso)), c.copy(m = cl(c.m + paso)),
            c.copy(p = cl(c.p - paso)), c.copy(p = cl(c.p + paso)),
        ).distinct()
    }

    /** Fija la mejor curva encontrada (o deja la actual si no se midió nada). */
    private fun terminarEqAuto() {
        handler.removeCallbacks(eqTick)
        eqFase = 0
        eqAutoEstado = ""
        aplicarCandidata(eqMejor)
        Prefs.setEq(this, eqMejor.g, eqMejor.m, eqMejor.p)
        estado = if (eqMejorScore >= 0) "EQ fija: $eqMejor · claridad $eqMejorScore"
                 else "EQ sin cambios: no hubo habla para medir"
    }

    // ---------- modo prueba: barra y detección en vivo, sin grabar ni subir ----------

    private val testTimeout = Runnable { if (probando) detenerTest(null) }

    private fun empezarTest() {
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.RECORD_AUDIO)
            != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            estado = "falta permiso de micrófono: tocá Iniciar una vez para pedirlo"
            mostrarIdle()
            return
        }
        probando = true
        Ajustes.cargar(this)
        crearCanal()
        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(1, notif("Prueba de micrófono"),
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(1, notif("Prueba de micrófono"))
        }
        val vad = try { VadSilero(this) } catch (e: Exception) { null }
        estado = if (vad != null) "🎙 prueba: hablá y mirá la barra (VAD activo)"
                 else "🎙 prueba: hablá y mirá la barra (VAD no cargó: energía)"
        calidadN = -1
        captura = CapturaAudio(fuenteElegida(), vad, Prefs.ns(this), Prefs.eco(this), this)
            .also { it.iniciar(File(cacheDir, "test.m4a")) }
        handler.postDelayed(testTimeout, 120_000)  // apagado solo a los 2 min
    }

    @Volatile private var cerrandoTest = false

    private fun detenerTest(continuar: (() -> Unit)?) {
        if (cerrandoTest) return  // ya hay un cierre en curso (doble toque)
        cerrandoTest = true
        handler.removeCallbacks(testTimeout)
        Thread {
            // 'probando' queda en true HASTA cerrar la captura: el onParteCerrada
            // del cierre debe verlo activo para descartar el archivo de prueba
            val capTest = captura
            try { capTest?.detener() } catch (_: Exception) {}
            probando = false
            if (captura === capTest) captura = null  // no pisar una captura nueva
            // conservar la ÚLTIMA prueba para poder ESCUCHAR lo que oyó la app
            // (diagnóstico clave: si ahí no está tu voz, el problema es la
            // captura del equipo, no el detector)
            try {
                val t = File(cacheDir, "test.m4a")
                if (t.exists()) {
                    val dir = File(getExternalFilesDir(null), "grabaciones").apply { mkdirs() }
                    val destino = File(dir, "prueba_mic.m4a")
                    destino.delete()
                    t.copyTo(destino, overwrite = true)
                    t.delete()
                }
            } catch (_: Exception) { File(cacheDir, "test.m4a").delete() }
            nivelN = 0
            hablaN = false
            handler.post {
                cerrandoTest = false
                if (continuar != null) continuar()
                else { estado = "listo para grabar"; mostrarIdle() }
            }
        }.apply { isDaemon = true }.start()
    }

    /** Fuente de audio según preferencias y soporte del equipo.
     *  MIC por defecto: en el S22 Ultra VOICE_RECOGNITION entrega la voz a ~-36 dBFS
     *  (inaudible, VAD ciego); MIC usa el AGC del fabricante y llega a niveles sanos. */
    private fun fuenteElegida(): Int {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val soportaCruda =
            am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        return if (Prefs.cruda(this) && soportaCruda) MediaRecorder.AudioSource.UNPROCESSED
               else MediaRecorder.AudioSource.MIC
    }

    // ---------- ciclo de vida de la grabación ----------

    private fun iniciar() {
        if (corriendo) return
        if (probando) {  // cerrar la prueba primero y arrancar de verdad después
            detenerTest { iniciar() }
            return
        }
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.RECORD_AUDIO)
            != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            estado = "falta permiso de micrófono: abrí la app"
            mostrarIdle()
            return
        }
        corriendo = true
        finalizando = false
        finalizandoN = false
        durReunionMs = 0L
        Ajustes.cargar(this)  // por si el servicio arranca sin pasar por la Activity
        crearCanal()
        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(1, notif("Grabando..."), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(1, notif("Grabando..."))
        }
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "grabador:rec")
            .apply { acquire(12 * 3600 * 1000L) }
        arrancarUploader()
        armarBotonVolumen()

        val previa = Prefs.sesionActiva(this)
        val reciente = previa.isNotEmpty() &&
                ultimaActividad(previa) > System.currentTimeMillis() - 6 * 3600_000L

        // la app murió DESPUÉS de tocar Finalizar: NO grabar más, solo cerrar
        if (reciente && Prefs.estaFinalizando(this)) {
            sesion = previa
            parte = Prefs.parteActual(this)
            sesionId = sesion
            tTotal = System.currentTimeMillis()
            finalizando = true
            finalizandoN = true
            reencolarPendientes(sesion)
            cola.put(Trabajo.Texto("fin"))
            cola.put(Trabajo.Fin)
            pendientesN = pendientes()
            estado = "reanudando cierre: subiendo lo pendiente..."
            notificar(estado)
            return
        }

        if (reciente) {
            sesion = previa
            parte = Prefs.parteActual(this)
            reencolarPendientes(sesion)
            estado = "grabación retomada (parte ${parte + 1})"
        } else {
            archivarHuerfanas()
            sesion = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            parte = 0
            cola.put(Trabajo.Texto("inicio"))
            estado = "grabando (parte 1)"
        }
        sesionId = sesion
        tTotal = System.currentTimeMillis()
        empezarCaptura()
        programarAuto()
    }

    /** Crea el motor de captura (fuente + VAD) y arranca la primera parte. */
    private fun empezarCaptura() {
        parte++
        val f = File(dirGrab(), "reunion_${sesion}_p" + "%03d".format(parte) + ".m4a")
        // VAD neuronal; si no carga, CapturaAudio cae al detector de energía
        val vad = try { VadSilero(this) } catch (e: Exception) { null }
        if (vad == null) estado = "grabando (corte por energía: VAD no disponible)"

        armado = false
        cortePedido = false
        avisoDado = false
        bajosMs = 0; tapadoMs = 0; satMs = 0
        calidadN = -1
        captura = CapturaAudio(fuenteElegida(), vad, Prefs.ns(this), Prefs.eco(this), this).also { it.iniciar(f) }
        parteN = parte
        tParte = System.currentTimeMillis()
        grabandoArchivo = f.name
        Prefs.marcarSesion(this, sesion, parte)
    }

    /** Cierra la parte actual y sigue en la siguiente, sin hueco de audio. */
    private fun rotar() {
        val cap = captura ?: return
        parte++
        val f = File(dirGrab(), "reunion_${sesion}_p" + "%03d".format(parte) + ".m4a")
        armado = false
        cortePedido = false
        avisoDado = false
        cap.rotar(f)
        parteN = parte
        tParte = System.currentTimeMillis()
        grabandoArchivo = f.name
        Prefs.marcarSesion(this, sesion, parte)
        vibrar()
        estado = "grabando (parte $parte)"
        notificar("Grabando parte $parte — ${pendientes()} subida(s) pendiente(s)")
    }

    private fun finalizar() {
        if (!corriendo || finalizando) return
        finalizando = true
        durReunionMs = System.currentTimeMillis() - tTotal
        finalizandoN = true
        Prefs.marcarFinalizando(this, true)  // sobrevive a que el SO mate el proceso
        handler.removeCallbacks(corteAuto)
        armado = false
        estado = "cerrando la grabación..."
        notificar(estado)
        // detener() espera al hilo de captura: fuera del main thread
        Thread {
            try { captura?.detener() } catch (_: Exception) {}
            captura = null
            grabandoArchivo = ""
            cola.put(Trabajo.Texto("fin"))
            cola.put(Trabajo.Fin)
            pendientesN = pendientes()
            estado = "subiendo lo pendiente (${pendientes()} restante(s))..."
            notificar(estado)
        }.apply { isDaemon = true }.start()
    }

    // ---------- callbacks del motor de captura (hilo de captura) ----------

    @Volatile private var vozHasta = 0L  // retención del indicador de voz (LED legible)

    override fun onFrame(nivel: Int, esVoz: Boolean, silencioso: Boolean, saturado: Boolean) {
        nivelN = nivel
        // el LED con frames de 32 ms parpadearía invisible: retener 400 ms tras voz
        val ahora = System.currentTimeMillis()
        if (esVoz) vozHasta = ahora + 400
        hablaN = ahora < vozHasta
        captura?.let { c ->
            vadN = c.usandoVad
            nsN = c.nsActivo
            dbCrudoN = c.dbCrudo
            ganN = c.gananciaActual
            probN = c.probVoz
            calidadN = c.calidadVoz
            // el sistema nos silenció el mic (otra app lo tiene): avisar YA —
            // es la causa típica de "detección en cero" al grabar la pantalla
            if (c.micSilenciado && !estado.startsWith("⚠ mic")) {
                estado = "⚠ mic silenciado por otra app (¿grabador de pantalla?)"
            } else if (!c.micSilenciado && estado.startsWith("⚠ mic")) {
                estado = if (probando) "🎙 prueba: hablá y mirá la barra"
                         else "grabando parte $parte"
            }
        }
        if (!corriendo || finalizando) return

        // tope duro por parte
        if (!cortePedido && System.currentTimeMillis() - tParte >= TOPE_PARTE_MS) {
            cortePedido = true
            handler.post { if (corriendo && !finalizando) { rotar(); reprogramarAuto() } }
            return
        }
        // corte armado: decide SOLO el VAD (con el umbral del slider). La condición
        // extra de energía-en-el-piso exigía silencio ABSOLUTO y el ruido de sala
        // bloqueaba el corte para siempre; el objetivo real es no cortar en medio
        // de una palabra, y eso lo garantiza el VAD + 1,5 s de pausa (ninguna
        // palabra tiene huecos internos de ese tamaño). Tope de espera de 30 s.
        if (armado && !cortePedido) {
            if (esVoz) bajosMs = 0 else bajosMs += 32
            val vencio = SystemClock.elapsedRealtime() - armadoDesde > MAX_ESPERA_MS
            if (bajosMs >= PAUSA_CORTE_MS || vencio) {
                cortePedido = true
                handler.post { if (corriendo && !finalizando) { rotar(); reprogramarAuto() } }
            }
        }
        // diagnóstico con el PCM real: mic tapado / saturación (un aviso por parte)
        if (nivel <= 1) tapadoMs += 32 else tapadoMs = 0
        if (saturado) satMs += 32 else if (satMs > 0) satMs -= 8
        if (!avisoDado) {
            if (tapadoMs >= 10_000) {
                avisoDado = true
                estado = "⚠ no entra audio: ¿micrófono tapado?"
                handler.post { notificar(estado) }
            } else if (satMs >= 2_000) {
                avisoDado = true
                estado = "⚠ el audio satura: alejá el teléfono de la fuente"
                handler.post { notificar(estado) }
            }
        }
    }

    override fun onParteCerrada(parte: CapturaAudio.ParteCerrada) {
        // modo prueba: nada se conserva ni se sube. El chequeo por CARPETA es el
        // decisivo: el archivo de prueba vive en cacheDir (las partes reales en
        // grabaciones/), así que no depende del timing del flag 'probando' — que
        // ya era false cuando el cierre del test llegaba acá y el test.m4a se
        // encolaba, se borraba, y el uploader quedaba reintentando un fantasma
        // que frenaba TODA la cola.
        if (probando || parte.file.absolutePath.startsWith(cacheDir.absolutePath)) {
            parte.file.delete()
            return
        }
        // una parte casi sin habla no se sube: se aparta (menos datos y menos GPU).
        // DOBLE condición: sin habla según el VAD *y* nivel medio realmente bajo —
        // si el detector quedara ciego (señal baja, modelo caído), la parte se sube
        // igual: perder audio real es mucho peor que subir un silencio.
        if (parte.hablaMs < HABLA_MIN_MS && parte.durMs > 10_000 && parte.nivelMedio < 12) {
            val destino = File(parte.file.parentFile, "silencio_" + parte.file.name)
            parte.file.renameTo(destino)
            pendientesN = pendientes()
            return
        }
        if (parte.file.length() > 2000) {
            cola.put(Trabajo.Audio(parte.file))
            arrancarUploader()  // auto-reparación: si el hilo de subidas murió, revive
        } else {
            parte.file.delete()  // vacía/corrupta: que no la reencole una retoma
        }
        pendientesN = pendientes()
    }

    override fun onError(msg: String) {
        if (probando) {
            estado = "ERROR en la prueba: $msg"
            handler.post { detenerTest(null) }
            return
        }
        estado = "ERROR captura: $msg (reintentando)"
        handler.post {
            notificar(estado)
            captura = null
            parte--   // el intento fallido no consume número de parte
            if (corriendo && !finalizando) {
                handler.postDelayed({
                    if (corriendo && captura == null && !finalizando) empezarCaptura()
                }, 4000)
            }
        }
    }

    // ---------- helpers de sesión / archivos ----------

    private fun ultimaActividad(ses: String): Long =
        dirGrab().listFiles { f -> f.name.contains(ses) }
            ?.maxOfOrNull { it.lastModified() } ?: 0L

    /** Reenvía (en orden) las partes de la sesión que quedaron sin subir. */
    private fun reencolarPendientes(ses: String) {
        dirGrab().listFiles { f -> f.name.startsWith("reunion_${ses}_p") && f.name.endsWith(".m4a") }
            ?.sortedBy { it.name }
            ?.forEach { cola.put(Trabajo.Audio(it)) }
    }

    /** Partes de sesiones viejas: se apartan (no van a una reunión nueva). */
    private fun archivarHuerfanas() {
        val huer = File(dirGrab(), "huerfanas").apply { mkdirs() }
        dirGrab().listFiles { f ->
            f.isFile && (f.name.startsWith("reunion_") || f.name.startsWith("silencio_"))
        }?.forEach { it.renameTo(File(huer, it.name)) }
    }

    private fun dirGrab() = File(getExternalFilesDir(null), "grabaciones").apply { mkdirs() }

    /**
     * MediaSession con volumen "remoto": mientras se graba, BAJAR VOLUMEN con la
     * pantalla bloqueada = cortar y enviar (vibra como confirmación).
     */
    private fun armarBotonVolumen() {
        val ms = MediaSessionCompat(this, "grabador")
        ms.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setState(PlaybackStateCompat.STATE_PLAYING, 0, 1f)
                .build())
        ms.setPlaybackToRemote(object :
            VolumeProviderCompat(VOLUME_CONTROL_RELATIVE, 100, 50) {
            override fun onAdjustVolume(direction: Int) {
                if (direction >= 0) return
                val ahora = SystemClock.elapsedRealtime()
                if (ahora - ultimoCorteVol < 3000) return   // anti-rebote (auto-repeat)
                ultimoCorteVol = ahora
                handler.post {
                    if (corriendo && !finalizando) {
                        rotar()
                        reprogramarAuto()
                    }
                }
            }
        })
        ms.isActive = true
        mediaSession = ms
    }

    private fun vibrar(ms: Long = 150) {
        try {
            val v = if (Build.VERSION.SDK_INT >= 31) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (e: Exception) {
        }
    }

    private fun pendientes() = cola.count { it is Trabajo.Audio }

    // ---------- cola de subidas (FIFO, con reintentos) ----------

    // un 4xx (salvo 429 rate-limit) no se arregla reintentando: token/chat malos o
    // archivo demasiado grande. Reintentar eterno solo bloquea la cola y el "fin".
    private fun esPermanente(code: Int) = code in 400..499 && code != 429

    private fun arrancarUploader() {
        // guard por VIDA REAL del hilo (no por flag): si el hilo murió por lo que
        // fuera, el próximo llamado lo revive y la cola nunca queda huérfana.
        if (uploader?.isAlive == true) return
        uploaderActivo = true
        uploader = Thread {
            while (uploaderActivo) {
                val t = try { cola.take() } catch (e: InterruptedException) { break }
                try {
                    // credenciales FRESCAS por trabajo: si el usuario corrige la config
                    // con subidas pendientes, se usan al siguiente intento
                    val token = Prefs.token(this)
                    val chat = Prefs.chatId(this)
                    when (t) {
                        is Trabajo.Audio -> {
                            subiendoAhora = t.f.name
                            var intento = 0
                            var permanente = false
                            while (uploaderActivo) {
                                val code = TelegramApi.sendDocument(token, chat, t.f)
                                if (code == 200) break
                                if (esPermanente(code)) { permanente = true; break }
                                intento++
                                val detalle = if (code == -1) "sin red" else "HTTP $code"
                                estado = "reintento $intento ($detalle) — ${t.f.name}"
                                Thread.sleep(if (intento > 12) 60_000L else 5_000L * intento)
                            }
                            if (permanente) {
                                t.f.renameTo(File(t.f.parentFile, "fallo_" + t.f.name))
                                estado = "ERROR al subir ${t.f.name}: revisá token, chat id o tamaño"
                                notificar(estado)
                            } else {
                                t.f.renameTo(File(t.f.parentFile, "ok_" + t.f.name))
                            }
                            subiendoAhora = ""
                            pendientesN = pendientes()
                            if (!permanente) {
                                if (!finalizando) {
                                    estado = "grabando (parte $parte)"
                                } else {
                                    val resta = pendientes()
                                    estado = if (resta > 0) "subiendo lo pendiente ($resta restante(s))..."
                                             else "última parte enviada, avisando a la PC..."
                                    notificar(estado)
                                }
                            }
                        }
                        is Trabajo.Texto -> {
                            var intento = 0
                            while (uploaderActivo) {
                                val code = TelegramApi.sendMessage(token, chat, t.t)
                                if (code == 200 || esPermanente(code)) break
                                intento++
                                Thread.sleep(if (intento > 12) 60_000L else 5_000L * intento)
                            }
                        }
                        is Trabajo.Fin -> {
                            handler.post { terminarServicio() }
                            return@Thread
                        }
                    }
                } catch (e: InterruptedException) {
                    break
                } catch (e: Exception) {
                    // el hilo de subidas NUNCA muere en silencio: reencolar y seguir
                    estado = "ERROR subiendo: ${e.message ?: e.javaClass.simpleName} (reintento)"
                    if (t is Trabajo.Audio && t.f.exists()) cola.put(t)
                    try { Thread.sleep(5000) } catch (ie: InterruptedException) { break }
                }
            }
        }.apply { isDaemon = true }
        uploader!!.start()
    }

    // ---------- historial de la reunión ----------

    private fun guardarHistorialReunion() {
        if (sesion.isEmpty()) return
        try {
            val ahora = System.currentTimeMillis()
            val fecha = try {
                SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).parse(sesion)
            } catch (e: Exception) { null }
            val titulo = if (fecha != null)
                "Reunión · " + SimpleDateFormat("dd/MM HH:mm", Locale.US).format(fecha)
            else "Reunión"
            val dir = dirGrab()
            val ok = dir.listFiles { f -> f.name.startsWith("ok_reunion_${sesion}_p") }?.size ?: 0
            val fallo = (dir.listFiles { f -> f.name.startsWith("fallo_reunion_${sesion}_p") }?.size ?: 0) > 0
            Historial.guardar(this, Historial.Envio(
                id = "reunion_$sesion",
                tipo = Historial.TIPO_REUNION,
                titulo = titulo,
                detalle = if (ok == 1) "1 parte" else "$ok partes",
                durMs = if (durReunionMs > 0) durReunionMs else 0L,
                estado = if (fallo) Historial.FALLO else Historial.ENVIADA,
                ts = ahora))
        } catch (e: Exception) {
            // el historial es informativo: nunca debe frenar el cierre
        }
    }

    // ---------- envío de un archivo de audio ya existente ----------

    private var durReunionMs = 0L
    @Volatile private var cancelarEnvio = false
    @Volatile private var destruido = false
    private var envioHilo: Thread? = null
    private var wakeEnvio: PowerManager.WakeLock? = null
    private var ultimoAvisoEnvio = 0L

    /** Actualiza el estado y, como mucho una vez por segundo, la notificación. */
    private fun avanceEnvio(texto: String) {
        estado = texto
        val ahora = SystemClock.elapsedRealtime()
        if (ahora - ultimoAvisoEnvio >= 1000) {
            ultimoAvisoEnvio = ahora
            try { notificar(texto) } catch (e: Exception) { }
        }
    }

    private fun mb(bytes: Long) = (bytes / 1_048_576L).coerceAtLeast(0)

    /** Megabytes para mostrar: un decimal si son menos de 10 MB, si no entero redondeado. */
    private fun fmtMb(bytes: Long): String {
        val m = maxOf(0L, bytes) / 1_048_576.0
        return if (m < 10.0) String.format(Locale.getDefault(), "%.1f", m)
        else Math.round(m).toString()
    }

    private fun nombreBase(nombre: String): String {
        val sin = nombre.substringBeforeLast('.', nombre)
        val limpio = sin.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(40)
        return limpio.ifEmpty { "audio" }
    }

    private fun borrarCarpeta(d: File) {
        d.listFiles()?.forEach { try { it.deleteRecursively() } catch (e: Exception) { } }
    }

    /** Sube un documento con reintentos. Devuelve 200, CANCELADO o un código permanente. */
    private fun subirConReintentos(token: String, chat: String, f: File, nombreDoc: String,
                                   mime: String, cancelable: Boolean,
                                   progreso: (Long, Long) -> Unit): Int {
        var intento = 0
        while (true) {
            if (cancelable) envioCancelable = true
            val code = TelegramApi.sendDocument(token, chat, f, nombreDoc, mime, progreso,
                if (cancelable) { { cancelarEnvio } } else null)
            if (code == 200 || code == TelegramApi.CANCELADO || esPermanente(code)) return code
            intento++
            avanceEnvio("enviando archivo: reintento $intento (" +
                    (if (code == -1) "sin red" else "HTTP $code") + ")")
            val espera = if (intento > 12) 60 else 5 * intento
            for (i in 0 until espera) {
                if (cancelable && cancelarEnvio) return TelegramApi.CANCELADO
                Thread.sleep(1000)
            }
        }
    }

    /** Manda un texto con reintentos. Devuelve 200 o un código permanente. */
    private fun textoConReintentos(token: String, chat: String, texto: String,
                                   cancelable: Boolean = false): Int {
        var intento = 0
        while (true) {
            if (cancelable && cancelarEnvio) return TelegramApi.CANCELADO
            val code = TelegramApi.sendMessage(token, chat, texto)
            if (code == 200 || esPermanente(code)) return code
            intento++
            val espera = if (intento > 12) 60 else 5 * intento
            for (i in 0 until espera) {
                if (cancelable && cancelarEnvio) return TelegramApi.CANCELADO
                Thread.sleep(1000)
            }
        }
    }

    private fun tamanoDe(uri: android.net.Uri): Long {
        if (uri.scheme == "file") {
            return try { File(uri.path ?: return 0L).length() } catch (e: Exception) { 0L }
        }
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L
            } ?: 0L
        } catch (e: Exception) { 0L }
    }

    private fun enviarArchivo(intent: Intent) {
        if (corriendo || probando || enviandoArchivo) return
        val uri = intent.data
        if (uri == null) { mostrarIdle(); return }
        val nombre = intent.getStringExtra(EXTRA_NOMBRE)?.takeIf { it.isNotBlank() } ?: "audio.m4a"
        val durMs = intent.getLongExtra(EXTRA_DUR_MS, 0L)
        val token = Prefs.token(this)
        val chat = Prefs.chatId(this)
        if (token.isBlank() || chat.isBlank()) {
            estado = "ERROR: falta configurar el bot y el chat"
            mostrarIdle()
            return
        }
        val entrada = try {
            contentResolver.openInputStream(uri)
        } catch (e: Exception) { null }
        if (entrada == null) {
            estado = "ERROR al enviar el archivo: no se pudo abrir"
            mostrarIdle()
            return
        }
        val total = tamanoDe(uri)
        val tipoVideo = try {
            contentResolver.getType(uri)?.startsWith("video/") == true
        } catch (e: Exception) { false }

        enviandoArchivo = true
        cancelarEnvio = false
        envioNombre = nombre
        envioFase = FASE_COPIANDO
        envioPct = 0
        envioDetalle = ""
        envioCancelable = true
        estado = "enviando archivo: preparando"
        crearCanal()
        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(1, notif("Enviando archivo…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(1, notif("Enviando archivo…"))
        }
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeEnvio = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "grabador:envio")
            .apply { acquire(6 * 3600 * 1000L) }

        val dir = File(getExternalFilesDir(null), "archivos")
        val idH = "archivo_${System.currentTimeMillis()}"

        envioHilo = Thread {
            var resultado = Historial.FALLO
            var motivo = "error desconocido"
            var durFinal: Long? = null
            try {
                dir.mkdirs()
                borrarCarpeta(dir)
                Historial.guardar(this, Historial.Envio(
                    id = idH, tipo = Historial.TIPO_ARCHIVO, titulo = nombre,
                    detalle = "Archivo", durMs = durMs, estado = Historial.SUBIENDO,
                    ts = System.currentTimeMillis()))

                // --- copiar ---
                val ext = nombre.substringAfterLast('.', "").lowercase(Locale.ROOT)
                    .filter { it.isLetterOrDigit() }.take(8).ifEmpty { "m4a" }
                val original = File(dir, "original.$ext")
                try {
                    entrada.use { inp ->
                        original.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            var copiados = 0L
                            while (true) {
                                val n = inp.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                copiados += n
                                if (total > 0) envioPct = (copiados * 100 / total).toInt().coerceIn(0, 100)
                                envioDetalle = "${fmtMb(copiados)} de ${if (total > 0) fmtMb(total) else "?"} MB"
                                avanceEnvio("enviando archivo: copiando $envioPct %")
                                if (cancelarEnvio) throw Transcodificador.Cancelado()
                            }
                        }
                    }
                } catch (e: Transcodificador.Cancelado) {
                    throw e
                } catch (e: java.io.IOException) {
                    val m = (e.message ?: "").lowercase(Locale.ROOT)
                    throw IllegalStateException(
                        if (m.contains("space") || m.contains("enospc")) "sin espacio"
                        else "no se pudo leer el archivo")
                }
                val tam = original.length()
                val esVideo = tipoVideo || Transcodificador.tieneVideo(original)
                Historial.marcar(this, idH, Historial.SUBIENDO,
                    detalle = "Archivo · ${fmtMb(tam)} MB")

                // --- decidir: enviar tal cual o convertir ---
                val extReal = nombre.substringAfterLast('.', "").lowercase(Locale.ROOT)
                val chico = tam <= BuildConfig.LIMITE_ARCHIVO_BYTES
                val hayQueConvertir = !chico || esVideo || extReal !in EXT_SERVIDOR
                var convertidas: Transcodificador.Resultado? = null
                val base = nombreBase(nombre)
                if (hayQueConvertir) {
                    envioFase = FASE_CONVIRTIENDO
                    envioPct = 0
                    envioDetalle = ""
                    try {
                        convertidas = Transcodificador.convertir(original, dir, base,
                            BuildConfig.MAX_PARTE_MIN * 60_000L,
                            { pct ->
                                envioPct = pct
                                avanceEnvio("enviando archivo: convirtiendo $pct %")
                            }, { cancelarEnvio })
                    } catch (e: Transcodificador.Cancelado) {
                        throw e
                    } catch (e: Exception) {
                        // partes a medio escribir fuera (el conversor ya borra las suyas)
                        dir.listFiles { f -> f.name.startsWith(base + "_p") }?.forEach { it.delete() }
                        if (!chico) {
                            val m = (e.message ?: "").lowercase(Locale.ROOT)
                            throw IllegalStateException(
                                if (e is IllegalArgumentException) "sin audio"
                                else if (m.contains("space") || m.contains("enospc")) "sin espacio"
                                else "formato no soportado")
                        }
                        // archivo chico: se manda el original tal cual
                    }
                }
                val partes: List<File>
                val nombreUnico: String
                val mimeUnico: String
                if (convertidas != null) {
                    original.delete()
                    if (durMs <= 0L) durFinal = convertidas.durMs
                    partes = convertidas.partes
                    nombreUnico = "$base.m4a"
                    mimeUnico = "audio/mp4"
                } else {
                    partes = listOf(original)
                    nombreUnico = nombre
                    mimeUnico = TelegramApi.mimeDe(nombre)
                }
                if (cancelarEnvio) throw Transcodificador.Cancelado()

                envioFase = FASE_SUBIENDO
                envioPct = 0
                if (partes.size == 1) {
                    // --- un solo documento ---
                    val f = partes[0]
                    val code = subirConReintentos(token, chat, f, nombreUnico, mimeUnico, true) { env, tot ->
                        if (tot > 0) envioPct = (env * 100 / tot).toInt().coerceIn(0, 99)
                        if (tot > 0 && env >= tot) {
                            envioCancelable = false
                            envioDetalle = "Esperando la confirmación de Telegram"
                        } else {
                            envioDetalle = "${fmtMb(env)} de ${fmtMb(tot)} MB"
                        }
                        avanceEnvio("enviando archivo: subiendo $envioPct %")
                    }
                    if (code == 200) envioPct = 100
                    when {
                        code == 200 -> resultado = Historial.ENVIADA
                        code == TelegramApi.CANCELADO -> throw Transcodificador.Cancelado()
                        else -> motivo = "HTTP $code (revisá token, chat o tamaño)"
                    }
                } else {
                    // --- por partes: inicio, partes en orden, fin ---
                    val codeIni = textoConReintentos(token, chat, "inicio", true)
                    if (codeIni == TelegramApi.CANCELADO) throw Transcodificador.Cancelado()
                    if (codeIni != 200) {
                        motivo = "HTTP $codeIni (revisá token o chat)"
                    } else {
                        envioCancelable = false
                        var algunFallo = false
                        try {
                            val totalBytes = partes.sumOf { it.length() }.coerceAtLeast(1L)
                            var acum = 0L
                            partes.forEachIndexed { i, f ->
                                envioDetalle = "parte ${i + 1} de ${partes.size}"
                                val ya = acum
                                val code = subirConReintentos(token, chat, f, f.name, "audio/mp4", false) { env, _ ->
                                    envioPct = ((ya + env) * 100 / totalBytes).toInt().coerceIn(0, 100)
                                    avanceEnvio("enviando archivo: subiendo $envioPct %")
                                }
                                if (code != 200) {
                                    algunFallo = true
                                    motivo = "HTTP $code en la parte ${i + 1}"
                                }
                                acum += f.length()
                                f.delete()
                            }
                        } finally {
                            // el servidor no debe quedar con la sesión abierta
                            try { textoConReintentos(token, chat, "fin") } catch (e: Exception) { }
                        }
                        if (!algunFallo) resultado = Historial.ENVIADA
                    }
                }
            } catch (e: Transcodificador.Cancelado) {
                resultado = Historial.CANCELADO
                motivo = ""
            } catch (e: IllegalStateException) {
                motivo = e.message ?: "error"
            } catch (e: Exception) {
                motivo = e.message ?: e.javaClass.simpleName
            } finally {
                try { borrarCarpeta(dir) } catch (e: Exception) { }
                try { Historial.marcar(this, idH, resultado, durMs = durFinal) } catch (e: Exception) { }
                estado = when (resultado) {
                    Historial.ENVIADA -> "listo: archivo enviado, la PC está procesando"
                    Historial.CANCELADO -> "envío cancelado"
                    else -> "ERROR al enviar el archivo: $motivo"
                }
                enviandoArchivo = false
                envioFase = ""
                envioCancelable = true
                try { wakeEnvio?.release() } catch (e: Exception) { }
                wakeEnvio = null
                if (resultado == Historial.ENVIADA) vibrar(400)
                if (!destruido) handler.post { mostrarIdle() }
            }
        }.apply { isDaemon = true }
        envioHilo!!.start()
    }

    private fun terminarServicio() {
        estado = "listo: todo enviado, la PC está procesando"
        corriendo = false
        uploaderActivo = false
        nivelN = 0
        finalizandoN = false
        guardarHistorialReunion()
        Prefs.limpiarSesion(this)
        mediaSession?.release()
        mediaSession = null
        vibrar(400)
        try { wakeLock?.release() } catch (e: Exception) { }
        // la notificación persiste (con Iniciar/Salir): solo Salir la quita
        mostrarIdle()
    }

    // ---------- timer automático y notificación ----------

    private fun programarAuto() {
        if (Prefs.auto(this)) {
            handler.postDelayed(corteAuto, Prefs.intervaloSeg(this) * 1000L)
        }
    }

    private fun reprogramarAuto() {
        handler.removeCallbacks(corteAuto)
        programarAuto()
    }

    private fun crearCanal() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CANAL, "Grabación", NotificationManager.IMPORTANCE_LOW))
    }

    private fun notif(texto: String): Notification {
        val piApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val b = NotificationCompat.Builder(this, CANAL)
            .setContentTitle("Grabador de reuniones")
            .setContentText(texto)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(piApp)
        if (enviandoArchivo) {
            // enviando un archivo: sin acciones (la pantalla tiene el botón Cancelar)
        } else if (corriendo) {
            // grabando: Finalizar (abre la app con confirmación) + Cortar
            val piFin = PendingIntent.getActivity(
                this, 2,
                Intent(this, MainActivity::class.java)
                    .putExtra("confirmar_fin", true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val piCortar = PendingIntent.getService(
                this, 1, Intent(this, RecordService::class.java).setAction(ACTION_CUT),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            b.addAction(0, "⏹ Finalizar", piFin)
            b.addAction(0, "✂ Cortar", piCortar)
        } else {
            // reposo (sin iniciar o ya finalizada): Iniciar + Salir (con confirmación)
            val piIniciar = PendingIntent.getService(
                this, 3, Intent(this, RecordService::class.java).setAction(ACTION_START),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val piSalir = PendingIntent.getActivity(
                this, 4,
                Intent(this, MainActivity::class.java)
                    .putExtra("confirmar_salir", true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            b.addAction(0, "▶ Iniciar", piIniciar)
            b.addAction(0, "✖ Salir", piSalir)
        }
        return b.build()
    }

    private fun notificar(t: String) {
        getSystemService(NotificationManager::class.java).notify(1, notif(t))
    }

    override fun onDestroy() {
        handler.removeCallbacks(corteAuto)
        handler.removeCallbacks(testTimeout)
        handler.removeCallbacks(eqTick)
        eqFase = 0
        eqAutoEstado = ""
        probando = false
        finalizandoN = false
        destruido = true
        if (enviandoArchivo) {        // cortar el envío de archivo en curso
            cancelarEnvio = true
            envioHilo?.interrupt()
        }
        uploaderActivo = false        // frenar el hilo de subidas (evita hilos huérfanos)
        uploader?.interrupt()
        captura?.abortar()
        captura = null
        mediaSession?.release()
        mediaSession = null
        try { wakeLock?.release() } catch (e: Exception) { }
        corriendo = false
        super.onDestroy()
    }
}
