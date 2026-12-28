package com.lj.ficherostudio

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log

/**
 * Advertises the Studio's local Node server (Vite/Express on :3000) over mDNS
 * (`_http._tcp`) so other devices can discover it by name.
 *
 * RECONSTRUCTED from the compiled bytecode (`MdnsAdvertiser.class`,
 * `MdnsAdvertiser$Companion.class`, `MdnsAdvertiser$start$listener$1.class`) found in the
 * Mac's Gradle build output — NOT byte-identical to the original source. String constants and
 * method structure are exact; formatting/whitespace and the precise `path`/`host` attribute
 * values are best-effort.
 */
class MdnsAdvertiser(private val ctx: Context) {

    private val manager: NsdManager =
        ctx.getSystemService(Context.NSD_SERVICE) as NsdManager

    fun start(serviceName: String = "Fichero Studio", port: Int = SERVER_PORT) {
        val info = NsdServiceInfo().apply {
            setServiceName(serviceName)
            setServiceType("_http._tcp.")
            setPort(port)
            // "path" attribute carries a URL-safe slug of the app name (space → '-')
            setAttribute("path", "Fichero-Studio")
            setAttribute("host", "app.local")
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                Log.i(TAG, "mDNS: service registered as ${info.serviceName}")
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.i(TAG, "mDNS: registration failed ($errorCode)")
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {
                Log.i(TAG, "mDNS: service unregistered")
            }

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.i(TAG, "mDNS: unregistration failed ($errorCode)")
            }
        }
        reg = listener
        try {
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            Log.e(TAG, "mDNS: cannot register: ${e.message}")
        }
    }

    fun stop() {
        // manager.unregisterService(listener) — listener kept as a field in the original
        runCatching {
            manager.unregisterService(reg)
        }
    }

    private var reg: NsdManager.RegistrationListener? = null

    companion object {
        private const val TAG = "FicheroMdns"
        const val SERVER_PORT = 3000
    }
}
