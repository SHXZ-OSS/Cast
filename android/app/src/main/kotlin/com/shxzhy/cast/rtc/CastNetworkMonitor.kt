package com.shxzhy.cast.rtc

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build

// 监听默认网络与 IP/路由切换，并在投屏期间持有低延迟 Wi-Fi 锁以减少漫游与休眠丢包
internal class CastNetworkMonitor(
    context: Context,
    private val onNetworkRestored: (forceIceRestart: Boolean) -> Unit,
) {
    private val appContext = context.applicationContext
    private val lock = Any()
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var activeNetworkHandle: Long? = null
    private var hadNetworkLoss = false
    private var activeLinkAddresses: Set<String> = emptySet()

    fun start() {
        registerNetworkCallback()
        acquireWifiLock()
    }

    fun stop() {
        unregisterNetworkCallback()
        releaseWifiLock()
    }

    private fun registerNetworkCallback() {
        synchronized(lock) {
            if (networkCallback != null) return
            val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return
            resetStateLocked()
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    handleNetworkAvailable(network.networkHandle)
                }

                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    handleLinkPropertiesChanged(network.networkHandle, linkProperties)
                }

                override fun onLost(network: Network) {
                    handleNetworkLost(network.networkHandle)
                }
            }
            val registered = runCatching {
                cm.registerDefaultNetworkCallback(callback)
                true
            }.getOrDefault(false)
            if (registered) {
                networkCallback = callback
            }
        }
    }

    private fun unregisterNetworkCallback() {
        val callback = synchronized(lock) {
            val existing = networkCallback
            networkCallback = null
            resetStateLocked()
            existing
        } ?: return
        val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { cm.unregisterNetworkCallback(callback) }
    }

    private fun handleNetworkAvailable(networkHandle: Long) {
        val triggerForceRestart = synchronized(lock) {
            val previous = activeNetworkHandle
            if (previous == null) {
                activeNetworkHandle = networkHandle
                hadNetworkLoss = false
                return
            }
            val switched = hadNetworkLoss || previous != networkHandle
            activeNetworkHandle = networkHandle
            hadNetworkLoss = false
            if (switched) {
                activeLinkAddresses = emptySet()
            }
            switched
        }
        onNetworkRestored(triggerForceRestart)
    }

    private fun handleLinkPropertiesChanged(networkHandle: Long, linkProperties: LinkProperties) {
        val addresses = linkProperties.linkAddresses
            .mapNotNull { it.address.hostAddress }
            .toSet()
        val addressesChanged = synchronized(lock) {
            val current = activeNetworkHandle
            if (current == null) {
                activeNetworkHandle = networkHandle
                activeLinkAddresses = addresses
                return
            }
            if (current != networkHandle) return
            if (activeLinkAddresses.isEmpty()) {
                activeLinkAddresses = addresses
                return
            }
            val changed = addresses.isNotEmpty() && addresses != activeLinkAddresses
            if (changed) {
                activeLinkAddresses = addresses
            }
            changed
        }
        if (addressesChanged) {
            onNetworkRestored(true)
        }
    }

    private fun handleNetworkLost(networkHandle: Long) {
        synchronized(lock) {
            if (activeNetworkHandle == null || activeNetworkHandle == networkHandle) {
                hadNetworkLoss = true
                activeLinkAddresses = emptySet()
            }
        }
    }

    private fun acquireWifiLock() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        synchronized(lock) {
            val existing = wifiLock
            if (existing?.isHeld == true) return
            val manager = appContext.getSystemService(WifiManager::class.java) ?: return
            runCatching {
                val created = existing ?: manager.createWifiLock(
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY,
                    WIFI_LOCK_TAG,
                ).apply {
                    setReferenceCounted(false)
                }
                wifiLock = created
                created.acquire()
            }
        }
    }

    private fun releaseWifiLock() {
        synchronized(lock) {
            val existing = wifiLock
            wifiLock = null
            if (existing?.isHeld == true) {
                runCatching { existing.release() }
            }
        }
    }

    private fun resetStateLocked() {
        activeNetworkHandle = null
        hadNetworkLoss = false
        activeLinkAddresses = emptySet()
    }

    companion object {
        private const val WIFI_LOCK_TAG = "Cast:LowLatencyWifi"
    }
}
