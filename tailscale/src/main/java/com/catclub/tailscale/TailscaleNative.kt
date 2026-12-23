package com.catclub.tailscale

import androidx.annotation.Keep

@Keep
object TailscaleNative {
    @Volatile
    var protectSocketDelegate: ((Int) -> Boolean)? = null

    @Volatile
    var bindSocketDelegate: ((Int) -> Boolean)? = null

    @Volatile
    var nativeEventDelegate: ((String) -> Unit)? = null

    @Volatile
    var getInterfacesDelegate: (() -> String)? = null

    init {
        System.loadLibrary("cattsjni")
    }

    @Keep
    @JvmStatic
    fun onProtectSocket(fd: Int): Boolean {
        return protectSocketDelegate?.invoke(fd) ?: false
    }

    @Keep
    @JvmStatic
    fun onBindSocket(fd: Int): Boolean {
        return bindSocketDelegate?.invoke(fd) ?: true
    }

    @Keep
    @JvmStatic
    fun onNativeEvent(json: String) {
        nativeEventDelegate?.invoke(json)
    }

    @Keep
    @JvmStatic
    fun onGetInterfaces(): String {
        return getInterfacesDelegate?.invoke() ?: "[]"
    }

    external fun nativeStart(paramsJson: String): String
    external fun nativeStop()
    external fun nativeApplyConfig(paramsJson: String): String
    external fun nativeStartLoginInteractive(): String
    external fun nativeLoginWithAuthKey(authKey: String, controlUrl: String): String
    external fun nativeLogout(): String
    external fun nativeGetStatus(includePeers: Boolean): String
    external fun nativeUpdateNetwork(
        ifname: String,
        gateway: String,
        dnsCsv: String,
        networkChanged: Boolean,
    )
    external fun nativeRebind()
    external fun nativeFreeMemory()
    external fun nativeVersion(): String
}
