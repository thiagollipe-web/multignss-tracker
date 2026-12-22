package com.thigas.multignss

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Mantém o GNSS ligado com o app em segundo plano (tela apagada, outro app na frente).
 * Serviço em primeiro plano do tipo `location` + notificação fixa: sem isso, Android 8+
 * corta a localização em background e Android 12+ pode matar o processo.
 */
class GnssTrackingService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val gnss = GnssRepository.get(this)
        // Android 14+ lança SecurityException se o tipo location subir sem a permissão concedida.
        if (!gnss.hasPermission()) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), fgsType())
        } catch (e: RuntimeException) {
            // ForegroundServiceStartNotAllowedException (12+, app em background) ou SecurityException (14+)
            stopSelf()
            return START_NOT_STICKY
        }
        gnss.start()
        // Sem recriação automática: depois de morto, o serviço só volta quando o app abre de novo
        // (Android 12+ não deixa subir serviço de localização a partir do background).
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        GnssRepository.get(this).stop()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun fgsType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0

    private fun buildNotification() = run {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(CHANNEL_ID) == null) {
            // Alta prioridade, mas sem som nem vibração: avisa uma vez e fica fixa.
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Rastreamento GNSS", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Mostra que o GPS segue ativo com o app em segundo plano"
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                },
            )
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), flags,
        )
        val stop = PendingIntent.getService(this, 1, Intent(this, GnssTrackingService::class.java).setAction(ACTION_STOP), flags)
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("MultiGNSS Tracker")
            .setContentText("Rastreando satélites e posição em segundo plano")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .addAction(0, "Parar", stop)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "gnss_tracking"
        private const val NOTIFICATION_ID = 42
        private const val ACTION_STOP = "com.thigas.multignss.STOP_TRACKING"

        /** Chame com o app visível (ON_START): Android 12+ recusa iniciar a partir do background. */
        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, GnssTrackingService::class.java))
            } catch (e: RuntimeException) {
                // Sem serviço: o GNSS ainda funciona com o app aberto via GnssRepository.start()
                GnssRepository.get(context).start()
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, GnssTrackingService::class.java))
        }
    }
}
