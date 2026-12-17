package com.localllm.server

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.localllm.MainActivity
import com.localllm.R
import com.localllm.data.SettingsStore
import com.localllm.llm.LocalLlmEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

/**
 * Usługa pierwszego planu utrzymująca serwer HTTP przy życiu także po zgaszeniu ekranu.
 * Serwer korzysta ze wspólnego silnika modelu (LocalLlmEngine), więc działa niezależnie od ekranu czatu.
 */
class LocalServerService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var server: LocalApiServer? = null
    @Volatile private var currentPort: Int = 8080
    @Volatile private var currentApiKey: String = ""
    @Volatile private var starting: Boolean = false

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LocalLLM:server").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        val settings = SettingsStore(this).load()
        if (intent == null && !settings.serverEnabled) {
            stopSelf()
            return START_NOT_STICKY
        }

        val port = intent?.getIntExtra(EXTRA_PORT, settings.serverPort)
            ?.coerceIn(1024, 65535) ?: settings.serverPort.coerceIn(1024, 65535)
        val key = intent?.getStringExtra(EXTRA_API_KEY) ?: settings.serverApiKey

        startForegroundCompat(buildNotification("Uruchamianie serwera..."))

        if (server != null && port == currentPort && key == currentApiKey) {
            updateNotification()
            return START_STICKY
        }
        if (starting && port == currentPort && key == currentApiKey) {
            return START_STICKY
        }

        currentPort = port
        currentApiKey = key
        starting = true
        val old = server
        server = null
        old?.stop()

        serviceScope.launch {
            val newServer = LocalApiServer(
                context = applicationContext,
                port = port,
                apiKey = key,
                onModelLoaded = { modelName ->
                    LocalServerController.updateModel(modelName)
                    updateNotification()
                },
            )
            val started = newServer.start()
            starting = false
            if (!started) {
                val message = newServer.lastError ?: "nie udało się uruchomić serwera"
                LocalServerController.update(
                    ServerState(
                        running = false,
                        port = port,
                        urls = emptyList(),
                        error = message,
                    ),
                )
                stopSelf()
                return@launch
            }

            server = newServer
            val urls = lanUrls(newServer.boundPort)
            LocalServerController.update(
                ServerState(
                    running = true,
                    port = newServer.boundPort,
                    urls = urls,
                    model = LocalLlmEngine.loaded.value?.name,
                    error = null,
                ),
            )
            updateNotification()
        }

        return START_STICKY
    }

    override fun onDestroy() {
        val old = server
        server = null
        old?.stop()
        serviceScope.cancel()
        runCatching { wakeLock?.release() }
        wakeLock = null
        val previous = LocalServerController.state.value
        LocalServerController.update(
            previous.copy(running = false, urls = emptyList(), model = null),
        )
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification() {
        val state = LocalServerController.state.value
        val text = when {
            !state.running -> "Uruchamianie serwera..."
            state.urls.isNotEmpty() -> "API: ${state.urls.first()}"
            else -> "Serwer działa na porcie ${state.port}"
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, LocalServerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_server)
            .setContentTitle("Serwer LLM działa w LAN")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setSilent(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Zatrzymaj", stopIntent)
            .build()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Serwer LAN",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Powiadomienie o działającym lokalnym serwerze modelu"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun lanUrls(port: Int): List<String> {
        val urls = linkedSetOf<String>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            for (network in Collections.list(interfaces)) {
                if (!network.isUp || network.isLoopback) continue
                for (address in Collections.list(network.inetAddresses)) {
                    if (address is Inet4Address && !address.isLoopbackAddress && !address.isLinkLocalAddress) {
                        urls.add("http://${address.hostAddress}:$port/v1")
                    }
                }
            }
        }
        if (urls.isEmpty()) {
            urls.add("http://127.0.0.1:$port/v1")
        }
        return urls.toList()
    }

    companion object {
        const val ACTION_START = "com.localllm.server.START"
        const val ACTION_STOP = "com.localllm.server.STOP"
        const val EXTRA_PORT = "port"
        const val EXTRA_API_KEY = "api_key"

        private const val CHANNEL_ID = "localllm_server"
        private const val NOTIFICATION_ID = 4210
    }
}
