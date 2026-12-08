package com.catclub.tailscale

import android.app.Service
import android.content.Intent
import android.os.IBinder

class TailscaleService : Service() {
    private lateinit var controller: TailscaleEngineController

    private val binder = object : ITailscaleService.Stub() {
        override fun startEngine(startParamsJson: String): String =
            controller.startEngine(startParamsJson)

        override fun stopEngine() =
            controller.stopEngine()

        override fun applyConfig(updateParamsJson: String): String =
            controller.applyConfig(updateParamsJson)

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

        override fun registerCallback(callback: ITailscaleCallback?) =
            controller.registerCallback(callback)

        override fun unregisterCallback(callback: ITailscaleCallback?) =
            controller.unregisterCallback(callback)

        override fun rebind() =
            controller.rebind()

        override fun getVersion(): String =
            controller.getVersion()
    }

    override fun onCreate() {
        super.onCreate()
        controller = TailscaleEngineController(this)
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (this::controller.isInitialized) {
            controller.trimMemory()
        }
    }

    override fun onDestroy() {
        if (this::controller.isInitialized) {
            controller.destroy()
        }
        super.onDestroy()
    }
}
