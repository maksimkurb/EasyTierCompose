package com.easytier.jni

/**
 * Receives the config-server client's apply/delete events.
 *
 * The core invokes [onEvent] on its own worker thread; implementations must
 * return immediately and must not call back into the JNI facade (the FFI
 * rejects JNI calls made from a callback).
 */
fun interface ConfigServerEventCallback {
    fun onEvent(eventJson: String)
}

/**
 * JNI symbol owner retained for the reference libeasytier_android_jni binary.
 * App code uses cc.ptoe.easytier.compose.core.EasyTierJni instead.
 */
object EasyTierJNI {
    init {
        System.loadLibrary("easytier_android_jni")
    }

    @JvmStatic external fun setTunFd(instanceName: String, fd: Int): Int
    @JvmStatic external fun parseConfig(config: String): Int
    @JvmStatic external fun runNetworkInstance(config: String): Int
    @JvmStatic external fun retainNetworkInstance(instanceNames: Array<String>?): Int
    @JvmStatic external fun collectNetworkInfos(maxLength: Int): String?
    @JvmStatic external fun listInstances(maxLength: Int): String?

    /**
     * Starts the core's managed config-server client (singleton).
     *
     * The core owns connect/reconnect, heartbeat and applying the configs the
     * server pushes (it starts and stops network instances itself). Events are
     * delivered to [callback] as JSON. See the core's
     * `management/full/web_client.rs`.
     */
    @JvmStatic
    external fun startConfigServerClient(
        url: String,
        hostname: String?,
        machineId: String,
        secureMode: Boolean,
        callback: ConfigServerEventCallback?,
    ): Int

    /** Stops the config-server client and removes the instances it manages. */
    @JvmStatic external fun stopConfigServerClient(): Int

    /** Whether the config-server client is currently connected. */
    @JvmStatic external fun isConfigServerClientConnected(): Boolean

    /**
     * Status of the config-server client as a JSON object, or null when no client
     * is running. Provided by patches/0003-config-server-client-status.patch:
     *
     * ```
     * {
     *   "connected": true,              // transport to the server is up
     *   "secure": true,                 // that transport is TLS with a verified certificate and host name (wss)
     *   "encrypted": true,              // the RPC session uses the web-secure (Noise) channel
     *   "last_heartbeat_ok_ms": 1764500000000, // epoch ms of the last accepted heartbeat, or null
     *   "last_error": null              // last failure, token removed, or null; cleared by an accepted heartbeat
     * }
     * ```
     */
    @JvmStatic external fun configServerClientStatus(): String?

    @JvmStatic external fun callJsonRpc(
        serviceName: String,
        methodName: String,
        domainName: String?,
        payloadJson: String,
    ): String?
    @JvmStatic external fun getLastError(): String?
}
