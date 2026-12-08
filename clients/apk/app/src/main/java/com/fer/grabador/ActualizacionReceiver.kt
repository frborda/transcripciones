package com.fer.grabador

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.core.app.NotificationCompat
import androidx.core.content.IntentCompat
import java.io.File

/** Resultado del instalador y aviso al terminar de actualizarse. */
class ActualizacionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Actualizador.ACCION_ESTADO -> estado(context, intent)
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                avisar(context)
                try {
                    File(context.cacheDir, "actualizacion").listFiles()?.forEach { it.delete() }
                } catch (e: Exception) {
                    // el APK descargado queda; no afecta
                }
            }
        }
    }

    private fun estado(context: Context, intent: Intent) {
        val st = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (st) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val i = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                if (i != null) {
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    try {
                        context.startActivity(i)
                    } catch (e: Exception) {
                        Actualizador.resultadoInstalacion(false, e.javaClass.simpleName)
                    }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> Actualizador.resultadoInstalacion(true, "")
            else -> {
                val m = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                Actualizador.resultadoInstalacion(false, if (m.isNullOrEmpty()) st.toString() else m)
            }
        }
    }

    private fun avisar(context: Context) {
        try {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel("avisos", "Avisos", NotificationManager.IMPORTANCE_DEFAULT))
            val pi = PendingIntent.getActivity(
                context, 10, Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val n = NotificationCompat.Builder(context, "avisos")
                .setContentTitle("Grabador actualizado")
                .setContentText("Versión ${BuildConfig.VERSION_NAME} instalada. Tocá para abrir.")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            nm.notify(4100, n)
        } catch (e: Exception) {
            // sin permiso de notificaciones: nada que hacer
        }
    }
}
