package com.fer.grabador

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat

/**
 * Barra de 4 etapas en forma de flecha (Listo, Grabando, Subiendo, Enviado).
 * Punta de 10 dp a la derecha, muesca de 10 dp a la izquierda y 7 dp de
 * superposición entre pasos, como el clip-path de las maquetas.
 */
class BarraEtapas @JvmOverloads constructor(
    ctx: Context, attrs: AttributeSet? = null
) : View(ctx, attrs) {

    private val rotulos = arrayOf("Listo", "Grabando", "Subiendo", "Enviado")
    private val dp = resources.displayMetrics.density

    private val colFondoActual = ContextCompat.getColor(ctx, R.color.etapa_actual)
    private val colFondoInactivo = ContextCompat.getColor(ctx, R.color.etapa_inactiva)
    private val colTextoActual = ContextCompat.getColor(ctx, R.color.texto)
    private val colTextoInactivo = ContextCompat.getColor(ctx, R.color.texto_sec)

    private val pintura = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val texto = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 13f * resources.displayMetrics.scaledDensity
    }
    private val medio = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val normal = Typeface.create("sans-serif", Typeface.NORMAL)
    private val ruta = Path()

    var etapa: Int = 0
        set(v) {
            val n = v.coerceIn(0, 3)
            if (n != field) {
                field = n
                actualizarDescripcion()
                invalidate()
            }
        }

    init { actualizarDescripcion() }

    private fun actualizarDescripcion() {
        contentDescription = "Estado: ${rotulos[etapa]}"
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val n = rotulos.size
        val punta = 10f * dp
        val solape = 7f * dp
        val h = height.toFloat()
        val w = (width + (n - 1) * solape) / n
        val fm = texto.fontMetrics
        val baseY = h / 2f - (fm.ascent + fm.descent) / 2f

        for (i in 0 until n) {
            val x0 = i * (w - solape)
            ruta.reset()
            ruta.moveTo(x0, 0f)
            if (i < n - 1) {
                ruta.lineTo(x0 + w - punta, 0f)
                ruta.lineTo(x0 + w, h / 2f)
                ruta.lineTo(x0 + w - punta, h)
            } else {
                ruta.lineTo(x0 + w, 0f)
                ruta.lineTo(x0 + w, h)
            }
            ruta.lineTo(x0, h)
            if (i > 0) ruta.lineTo(x0 + punta, h / 2f)
            ruta.close()

            val actual = i == etapa
            pintura.color = if (actual) colFondoActual else colFondoInactivo
            canvas.drawPath(ruta, pintura)

            texto.color = if (actual) colTextoActual else colTextoInactivo
            texto.typeface = if (actual) medio else normal
            canvas.drawText(rotulos[i], x0 + w / 2f, baseY, texto)
        }
    }
}
