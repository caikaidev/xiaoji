package com.fuji.foundation.websocket

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper

/** 在主线程启停；只观察默认网络，不强制要求公网验证，以兼容车内局域网。 */
class DefaultNetworkMonitor(context: Context) {
    private val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private var callback: ConnectivityManager.NetworkCallback? = null

    fun start(onChanged: (String?) -> Unit, onError: () -> Unit) {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (callback != null) return
        onChanged(null)
        val observer = object : ConnectivityManager.NetworkCallback() {
            private var current: Network? = null
            private var ready = false
            private var blocked = false
            private fun emit() {
                if (callback === this) onChanged(current?.takeIf { ready && !blocked }?.toString())
            }
            override fun onAvailable(network: Network) {
                if (callback !== this) return
                current = network
                ready = false
                blocked = false
                // 等待随后的 capabilities 回调，避免在 onAvailable 内同步查询产生竞态。
            }
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                if (network != current || callback !== this) return
                ready = true
                emit()
            }
            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                if (network != current || callback !== this) return
                this.blocked = blocked
                emit()
            }
            override fun onLost(network: Network) {
                if (network != current || callback !== this) return
                current = null
                ready = false
                emit()
            }
        }
        callback = observer
        try {
            manager.registerDefaultNetworkCallback(observer, Handler(Looper.getMainLooper()))
        } catch (_: RuntimeException) {
            callback = null
            onError()
        }
    }

    fun stop() {
        check(Looper.myLooper() == Looper.getMainLooper())
        val old = callback ?: return
        callback = null
        runCatching { manager.unregisterNetworkCallback(old) }
    }
}
