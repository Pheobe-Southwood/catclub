package com.catclub.tailscale

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.github.kr328.clash.common.compat.getColorCompat
import com.github.kr328.clash.common.compat.pendingIntentFlags
import com.github.kr328.clash.common.compat.startForegroundCompat
import com.github.kr328.clash.common.log.Log

internal class TailscaleService : Service(), TailscaleEngineController.ForegroundHost {
    private lateinit var controller: TailscaleEngineController
    private val mainHandler = Handler(Looper.getMainLooper())

    private var foregroundStarted = false
    private var engineActive = false
    private var destroying = false

    private val startTimeout = Runnable {
        if (!engineActive && !destroying) {
            Log.w("TailscaleService did not receive startEngine within 15s; stopping")
            demoteForeground()
            stopSelf()
        }
    }

    private val binder = object : ITailscaleService.Stub() {
        override fun startEngine(startParamsJson: String, managed: Boolean, ownerToken: IBinder?): String =
            controller.startEngine(startParamsJson, managed, ownerToken)

        override fun stopEngine(reason: String, managed: Boolean) =
            controller.stopEngine(reason, managed)

        override fun applyConfig(updateParamsJson: String, managed: Boolean): String =
            controller.applyConfig(updateParamsJson, managed)

        override fun startLoginInteractive(): String =
            controller.startLoginInteractive()

        override fun loginWithAuthKey(authKey: String, controlUrl: String): String =
            controller.loginWithAuthKey(authKey, controlUrl)

        override fun logout(): String =
            controller.logout()

        override fun getStatusJson(includePeers: Boolean): String =
            controller.getStatusJson(includePeers)

        override fun setVpnProtector(protector: IVpnProtector?) =
            controller.setVpnProtector(protector)

        override fun clearVpnProtector(protector: IVpnProtector?) =
            controller.clearVpnProtector(protector)

        override fun registerCallback(callback: ITailscaleCallback?) =
            controller.registerCallback(callback)

        override fun unregisterCallback(callback: ITailscaleCallback?) =
            controller.unregisterCallback(callback)

        override fun rebind() =
            controller.rebind()

        override fun getVersion(): String =
            controller.getVersion()

        override fun getDiagnosticsJson(): String =
            controller.getDiagnosticsJson()

        override fun debugKillProcess() =
            controller.debugKillProcess()
    }

    override fun onCreate() {
        super.onCreate()
        controller = TailscaleEngineController(this, this)
        createNotificationChannel()
        Log.i("TailscaleService created: pid=${android.os.Process.myPid()}")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        mainHandler.removeCallbacks(startTimeout)
        val active = engineActive
        if (!promoteForeground(if (active) R.string.tailscale_service_running else R.string.tailscale_service_starting)) {
            stopSelf()
            return Service.START_NOT_STICKY
        }
        if (!active) {
            mainHandler.postDelayed(startTimeout, 15_000L)
        }
        return Service.START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onUnbind(intent: Intent?): Boolean {
        Log.i("TailscaleService unbound")
        return super.onUnbind(intent)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (this::controller.isInitialized) {
            controller.trimMemory(level)
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        Log.w("TailscaleService low memory; relying on Go runtime GC")
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.i("TailscaleService task removed")
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        destroying = true
        mainHandler.removeCallbacks(startTimeout)
        if (this::controller.isInitialized) {
            controller.destroy()
        }
        demoteForeground()
        Log.i("TailscaleService destroyed: pid=${android.os.Process.myPid()}")
        super.onDestroy()
    }

    override fun onEngineForegroundChanged(active: Boolean) {
        mainHandler.post {
            if (destroying) return@post
            engineActive = active
            controller.setForeground(active)
            mainHandler.removeCallbacks(startTimeout)
            if (active) {
                promoteForeground(R.string.tailscale_service_running)
            } else {
                demoteForeground()
                stopSelf()
            }
        }
    }

    override fun onOwnerDied() {
        mainHandler.post {
            if (destroying) return@post
            engineActive = false
            mainHandler.removeCallbacks(startTimeout)
            demoteForeground()
            stopSelf()
        }
    }

    private fun promoteForeground(textRes: Int): Boolean {
        return try {
            val notification = buildNotification(textRes)
            startForegroundCompat(R.id.nf_tailscale_status, notification)
            controller.setForeground(true)
            foregroundStarted = true
            true
        } catch (e: Exception) {
            Log.w("startForeground for Tailscale failed: ${e.message}", e)
            controller.setForeground(false)
            foregroundStarted = false
            false
        }
    }

    private fun demoteForeground() {
        if (foregroundStarted) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(Service.STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
            foregroundStarted = false
        }
        if (this::controller.isInitialized) {
            controller.setForeground(false)
        }
    }

    private fun buildNotification(textRes: Int): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tailscale_notification)
            .setColor(getColorCompat(R.color.color_tailscale))
            .setContentTitle(getText(R.string.tailscale_service_title))
            .setContentText(getText(textRes))
            .setContentIntent(buildContentIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun buildContentIntent(): PendingIntent {
        val intent = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setPackage(packageName)
        intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_SINGLE_TOP or
            Intent.FLAG_ACTIVITY_CLEAR_TOP
        return PendingIntent.getActivity(
            this,
            R.id.nf_tailscale_status,
            intent,
            pendingIntentFlags(PendingIntent.FLAG_UPDATE_CURRENT)
        )
    }

    private fun createNotificationChannel() {
        NotificationManagerCompat.from(this).createNotificationChannel(
            NotificationChannelCompat.Builder(
                CHANNEL_ID,
                NotificationManagerCompat.IMPORTANCE_LOW
            )
                .setName(getText(R.string.tailscale_service_channel_name))
                .setDescription(getText(R.string.tailscale_service_channel_description).toString())
                .build()
        )
    }

    companion object {
        private const val CHANNEL_ID = "tailscale_status_channel"
    }
}
