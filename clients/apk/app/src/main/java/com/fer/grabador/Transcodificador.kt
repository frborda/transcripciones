package com.fer.grabador

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteOrder

/**
 * Convierte cualquier audio que Android sepa decodificar a AAC-LC mono en uno o
 * varios .m4a (extractor -> decoder -> mezcla a mono -> encoder AAC -> muxer).
 * API síncrona de MediaCodec, todo en el hilo que llama.
 */
object Transcodificador {
    class Cancelado : Exception()
    class Resultado(val partes: List<File>, val durMs: Long)

    private const val MIME_AAC = "audio/mp4a-latm"
    private const val ESPERA_US = 5_000L

    /**
     * Decodifica [origen] (primera pista de audio) y lo recodifica a AAC-LC mono.
     * Escribe dirSalida/<prefijo>_p001.m4a, _p002… cortando cada [maxParteMs].
     * onProgreso recibe 0..100. Lanza Cancelado si [cancelado] da true; cualquier
     * otra excepción = no se pudo convertir (borra lo que haya escrito).
     */
    fun convertir(origen: File, dirSalida: File, prefijo: String, maxParteMs: Long,
                  onProgreso: (Int) -> Unit, cancelado: () -> Boolean): Resultado {
        val maxParteUs = maxParteMs * 1000L
        val ext = MediaExtractor()
        var dec: MediaCodec? = null
        var enc: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var pista = -1
        val escritos = ArrayList<File>()
        var ok = false
        try {
            ext.setDataSource(origen.absolutePath)
            var mime = ""
            var fmtIn: MediaFormat? = null
            for (i in 0 until ext.trackCount) {
                val f = ext.getTrackFormat(i)
                val m = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (m.startsWith("audio/")) { pista = i; mime = m; fmtIn = f; break }
            }
            if (pista < 0 || fmtIn == null) throw IllegalArgumentException("el archivo no tiene audio")
            ext.selectTrack(pista)
            val formatoIn: MediaFormat = fmtIn
            val durPistaUs =
                if (formatoIn.containsKey(MediaFormat.KEY_DURATION)) formatoIn.getLong(MediaFormat.KEY_DURATION) else 0L

            val d = MediaCodec.createDecoderByType(mime)
            dec = d
            d.configure(formatoIn, null, null, 0)
            d.start()

            dir(dirSalida)
            val info = MediaCodec.BufferInfo()
            val infoEnc = MediaCodec.BufferInfo()

            var extEos = false      // el extractor no tiene más muestras
            var decInEos = false    // ya se mandó EOS al decoder
            var decOutEos = false   // el decoder entregó su EOS
            var encInEos = false    // ya se mandó EOS al encoder
            var encOutEos = false   // el encoder entregó su EOS

            // PCM mono 16 bits LE pendiente de pasar al encoder
            var pend = ByteArray(0)
            var pendLen = 0
            var pendPos = 0

            var rate = 0
            var canales = 0
            var muestras = 0L       // muestras mono entregadas al encoder (base del pts)

            var fmtEnc: MediaFormat? = null
            var track = -1
            var inicioParteUs = 0L  // pts (del encoder) del primer paquete de la parte actual
            var ultimoRelUs = 0L
            var nParte = 0
            var ultimoPct = -1

            fun leerFormatoDecoder(f: MediaFormat) {
                if (f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                    f.getInteger(MediaFormat.KEY_PCM_ENCODING) != android.media.AudioFormat.ENCODING_PCM_16BIT) {
                    throw UnsupportedOperationException("formato de audio no soportado (PCM no es de 16 bits)")
                }
                val r = if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        else formatoIn.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                val c = if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        else formatoIn.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                if (c < 1) throw UnsupportedOperationException("formato de audio no soportado (canales)")
                if (enc != null) {
                    if (r != rate || c != canales) {
                        throw UnsupportedOperationException("el audio cambia de frecuencia o canales a mitad de archivo")
                    }
                    return
                }
                if (r > 48000) throw UnsupportedOperationException("frecuencia de muestreo no soportada ($r Hz)")
                rate = r
                canales = c
                val bitrate = when {
                    r >= 32000 -> 64000
                    r >= 22050 -> 48000
                    r >= 16000 -> 32000
                    else -> 24000
                }
                val fe = MediaFormat.createAudioFormat(MIME_AAC, r, 1)
                fe.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                fe.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                val e = MediaCodec.createEncoderByType(MIME_AAC)
                enc = e
                e.configure(fe, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                e.start()
            }

            fun cerrarParte() {
                val m = muxer ?: return
                muxer = null
                try { m.stop() } finally { try { m.release() } catch (_: Exception) {} }
            }

            fun abrirParte(pts: Long) {
                nParte++
                val f = File(dirSalida, prefijo + "_p" + "%03d".format(nParte) + ".m4a")
                val m = MediaMuxer(f.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                escritos.add(f)
                muxer = m
                track = m.addTrack(fmtEnc!!)
                m.start()
                inicioParteUs = pts
                ultimoRelUs = 0L
            }

            fun escribir(b: java.nio.ByteBuffer, bi: MediaCodec.BufferInfo) {
                val pts = bi.presentationTimeUs
                if (muxer == null) {
                    abrirParte(pts)
                } else if (pts - inicioParteUs > maxParteUs) {
                    cerrarParte()
                    abrirParte(pts)
                }
                val rel = maxOf(ultimoRelUs, pts - inicioParteUs)
                ultimoRelUs = rel
                b.position(bi.offset)
                b.limit(bi.offset + bi.size)
                bi.set(bi.offset, bi.size, rel, 0)
                muxer!!.writeSampleData(track, b, bi)
            }

            while (!encOutEos) {
                if (cancelado()) throw Cancelado()

                // 1) extractor -> decoder (todos los buffers libres)
                while (!decInEos) {
                    val i = d.dequeueInputBuffer(0)
                    if (i < 0) break
                    val b = d.getInputBuffer(i)!!
                    b.clear()
                    val n = if (extEos) -1 else ext.readSampleData(b, 0)
                    if (n < 0) {
                        extEos = true
                        d.queueInputBuffer(i, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        decInEos = true
                    } else {
                        val t = ext.sampleTime
                        d.queueInputBuffer(i, 0, n, if (t < 0) 0L else t, 0)
                        if (durPistaUs > 0 && t >= 0) {
                            val pct = (t * 100L / durPistaUs).toInt().coerceIn(0, 100)
                            if (pct != ultimoPct) { ultimoPct = pct; onProgreso(pct) }
                        }
                        if (!ext.advance()) extEos = true
                    }
                }

                // 2) decoder -> PCM mono pendiente (solo si no queda PCM sin pasar)
                if (!decOutEos && pendPos >= pendLen) {
                    val o = d.dequeueOutputBuffer(info, ESPERA_US)
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        leerFormatoDecoder(d.outputFormat)
                    } else if (o >= 0) {
                        try {
                            if (enc == null) leerFormatoDecoder(d.outputFormat)
                            if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                val b = d.getOutputBuffer(o)!!
                                b.position(info.offset)
                                b.limit(info.offset + info.size)
                                val s = b.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                                val frames = s.remaining() / canales
                                if (pend.size < frames * 2) pend = ByteArray(frames * 2)
                                for (f in 0 until frames) {
                                    var suma = 0
                                    for (c in 0 until canales) suma += s.get().toInt()
                                    val v = suma / canales
                                    pend[2 * f] = (v and 0xFF).toByte()
                                    pend[2 * f + 1] = ((v shr 8) and 0xFF).toByte()
                                }
                                pendLen = frames * 2
                                pendPos = 0
                            }
                        } finally {
                            d.releaseOutputBuffer(o, false)
                        }
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) decOutEos = true
                    }
                }

                val e = enc

                // el decoder terminó y nunca hubo PCM: no hay audio utilizable
                if (e == null && decOutEos) throw IllegalArgumentException("el archivo no tiene audio")

                // 3) PCM mono -> encoder (partido al tamaño del buffer de entrada)
                if (e != null && !encInEos) {
                    while (pendPos < pendLen) {
                        val i = e.dequeueInputBuffer(0)
                        if (i < 0) break
                        val b = e.getInputBuffer(i)!!
                        b.clear()
                        val n = minOf(b.capacity(), pendLen - pendPos) and 1.inv()
                        b.put(pend, pendPos, n)
                        val pts = muestras * 1_000_000L / rate
                        e.queueInputBuffer(i, 0, n, pts, 0)
                        muestras += n / 2
                        pendPos += n
                    }
                    if (pendPos >= pendLen && decOutEos && !encInEos) {
                        val i = e.dequeueInputBuffer(0)
                        if (i >= 0) {
                            val pts = muestras * 1_000_000L / rate
                            e.queueInputBuffer(i, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            encInEos = true
                        }
                    }
                }

                // 4) encoder -> muxer
                if (e != null) {
                    var espera = if (encInEos || pendPos < pendLen) ESPERA_US else 0L
                    while (true) {
                        val o = e.dequeueOutputBuffer(infoEnc, espera)
                        if (o == MediaCodec.INFO_TRY_AGAIN_LATER) break
                        espera = 0L
                        if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            fmtEnc = e.outputFormat
                            continue
                        }
                        if (o < 0) continue
                        val banderas = infoEnc.flags
                        try {
                            if ((infoEnc.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) infoEnc.size = 0
                            if (infoEnc.size > 0) {
                                if (fmtEnc == null) fmtEnc = e.outputFormat
                                escribir(e.getOutputBuffer(o)!!, infoEnc)
                            }
                        } finally {
                            e.releaseOutputBuffer(o, false)
                        }
                        if ((banderas and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encOutEos = true
                            break
                        }
                        if (cancelado()) throw Cancelado()
                    }
                }
            }

            cerrarParte()
            if (escritos.isEmpty()) throw IllegalArgumentException("el archivo no tiene audio")
            onProgreso(100)
            ok = true
            return Resultado(escritos.toList(), muestras * 1000L / rate)
        } finally {
            // liberar sin que una excepción de limpieza tape la original
            try { muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { enc?.stop() } catch (_: Exception) {}
            try { enc?.release() } catch (_: Exception) {}
            try { dec?.stop() } catch (_: Exception) {}
            try { dec?.release() } catch (_: Exception) {}
            try { ext.release() } catch (_: Exception) {}
            if (!ok) escritos.forEach { try { it.delete() } catch (_: Exception) {} }
        }
    }

    /** true si el archivo tiene alguna pista de video. Cualquier error = false. */
    fun tieneVideo(f: File): Boolean {
        val x = MediaExtractor()
        return try {
            x.setDataSource(f.absolutePath)
            (0 until x.trackCount).any {
                x.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            }
        } catch (_: Exception) {
            false
        } finally {
            try { x.release() } catch (_: Exception) {}
        }
    }

    private fun dir(d: File) { d.mkdirs() }
}
