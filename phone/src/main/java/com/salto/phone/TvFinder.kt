package com.salto.phone

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import com.salto.core.PairingCode
import com.salto.core.Wire

/**
 * Finds TVs running Salto on the local network over mDNS, so the player only ever types the
 * 4-character code — never an IP address. Typing the address by hand stays available as a
 * fallback for networks that block multicast.
 */
class TvFinder(private val context: Context) {

    data class Found(val host: String, val port: Int, val code: String?, val name: String?)

    private var manager: NsdManager? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private var onFound: ((Found) -> Unit)? = null

    val isSearching: Boolean get() = discovery != null

    fun start(callback: (Found) -> Unit) {
        if (discovery != null) return
        onFound = callback
        val nsd = try {
            context.getSystemService(Context.NSD_SERVICE) as NsdManager
        } catch (e: Exception) {
            Log.w(TAG, "no mDNS on this device", e)
            return
        }
        manager = nsd

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                Log.i(TAG, "looking for TVs")
            }

            override fun onServiceFound(info: NsdServiceInfo) {
                if (!info.serviceType.contains("saltotv")) return
                resolve(nsd, info)
            }

            override fun onServiceLost(info: NsdServiceInfo) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "discovery failed: $errorCode")
                discovery = null
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                discovery = null
            }
        }

        try {
            nsd.discoverServices("${Wire.SERVICE_TYPE}.", NsdManager.PROTOCOL_DNS_SD, listener)
            discovery = listener
        } catch (e: Exception) {
            Log.w(TAG, "could not start discovery", e)
        }
    }

    private fun resolve(nsd: NsdManager, info: NsdServiceInfo) {
        try {
            @Suppress("DEPRECATION")
            nsd.resolveService(
                info,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                        Log.w(TAG, "resolve failed: $errorCode")
                    }

                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        val host = resolved.host?.hostAddress ?: return
                        val code = resolved.attributes?.get(Wire.ATTR_CODE)?.let { String(it) }
                        val name = resolved.attributes?.get(Wire.ATTR_NAME)?.let { String(it) }
                        Log.i(TAG, "found TV $name at $host:${resolved.port} code=$code")
                        onFound?.invoke(Found(host, resolved.port, code?.let { PairingCode.normalize(it) }, name))
                    }
                },
            )
        } catch (e: Exception) {
            Log.w(TAG, "resolve threw", e)
        }
    }

    fun stop() {
        val listener = discovery ?: return
        discovery = null
        try {
            manager?.stopServiceDiscovery(listener)
        } catch (e: Exception) {
            Log.w(TAG, "stop discovery", e)
        }
    }

    private companion object {
        const val TAG = "SaltoFinder"
    }
}
