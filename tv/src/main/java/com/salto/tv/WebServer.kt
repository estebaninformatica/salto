package com.salto.tv

import android.content.res.AssetManager
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import java.io.IOException
import java.io.InputStream
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory

/**
 * Serves the browser client to the phone, over HTTPS, straight from the TV.
 *
 * HTTPS is not optional here: browsers only hand out the camera to a "secure context", so a page
 * served over plain http:// can never see the player. The TV therefore serves everything over TLS
 * using a certificate bundled with the app. That certificate authenticates nothing — it is the
 * same on every install and its key is public — it exists purely to satisfy the secure-context
 * rule and encrypt the hop. The phone will show a warning the first time; the pairing code is what
 * actually establishes that you are talking to *your* TV.
 */
open class WebServer(
    port: Int,
    private val assets: AssetManager,
) : NanoWSD(port) {

    init {
        makeSecure(sslFactory(assets), null)
    }

    override fun serveHttp(session: IHTTPSession): Response {
        val raw = session.uri.substringBefore('?')
        val path = if (raw == "/" || raw.isEmpty()) "/index.html" else raw
        if (path.contains("..")) return notFound()
        val asset = "web${path}"
        return try {
            val stream: InputStream = assets.open(asset)
            newChunkedResponse(Response.Status.OK, mimeOf(path), stream).apply {
                addHeader("Cache-Control", "no-store")
            }
        } catch (e: IOException) {
            Log.w(TAG, "missing asset $asset")
            notFound()
        }
    }

    override fun openWebSocket(handshake: IHTTPSession): WebSocket =
        throw UnsupportedOperationException("subclass must handle sockets")

    private fun notFound(): Response =
        newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "no está")

    companion object {
        private const val TAG = "SaltoWeb"
        const val CERT_ASSET = "salto-lan.p12"
        private val CERT_PASSWORD = "saltolan".toCharArray()

        private fun mimeOf(path: String): String = when (path.substringAfterLast('.', "")) {
            "html" -> "text/html; charset=utf-8"
            "js", "mjs" -> "text/javascript; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            "json" -> "application/json"
            "wasm" -> "application/wasm"
            "task", "bin" -> "application/octet-stream"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            else -> NanoHTTPD.MIME_PLAINTEXT
        }

        private fun sslFactory(assets: AssetManager): javax.net.ssl.SSLServerSocketFactory {
            val store = KeyStore.getInstance("PKCS12")
            assets.open(CERT_ASSET).use { store.load(it, CERT_PASSWORD) }
            val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            keys.init(store, CERT_PASSWORD)
            return makeSSLSocketFactory(store, keys)
        }
    }
}
