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

/**
 * Mantém o GNSS ligado com o app em segundo plano, só enquanto há trilha gravando ou navegação
 * (a Play exige que o serviço nasça de uma ação do usuário e termine junto com ela).
 * Serviço em primeiro plano do tipo `location` + notificação fixa: sem isso, Android 8+
 * corta a localização em background e Android 12+ pode matar o processo.
 */
class GnssTrackingService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            GnssRepository.get(this).onStopRequested?.invoke()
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
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun fgsType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0

    private fun buildNotification() = run {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(CHANNEL_ID) == null) {
            // Fixa e discreta: sem som, sem vibração, sem saltar na tela.
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Rastreamento GNSS", NotificationManager.IMPORTANCE_LOW).apply {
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
            .setContentText("Usando sua localização para gravar a trilha ou navegar")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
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

        /**
         * Chame com o app visível. startService comum, e não startForegroundService: este derruba o app
         * se o serviço for parado antes de virar primeiro plano (tocar "Gravar" e "Parar" rápido).
         */
        fun start(context: Context) {
            try {
                context.startService(Intent(context, GnssTrackingService::class.java))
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
