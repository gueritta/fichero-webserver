package com.lj.ficherostudio

import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Relaie les appels `/api/` du studio vers le serveur Node de Fichero Studio.
 *
 * `shouldInterceptRequest` s'exécute sur un thread réseau : on peut donc faire
 * l'appel synchrone ici. On renvoie la réponse telle quelle (status, headers de type,
 * corps), en évitant la mise en cache pour que la scène / les assets restent frais.
 */
object ApiProxy {

    fun forward(ctx: Context, request: WebResourceRequest): WebResourceResponse? {
        val base = ServerConfig.get(ctx).trimEnd('/')
        val path = request.url.path ?: return null
        val query = request.url.query?.let { "?$it" } ?: ""
        val target = buildString {
            append(base)
            append(path)
            append(query)
        }

        return try {
            val conn = (URL(target).openConnection() as HttpURLConnection).apply {
                requestMethod = request.method
                connectTimeout = 4000
                readTimeout = 15000
                instanceFollowRedirects = true
            }

            if (request.method != "GET" && request.method != "HEAD") {
                conn.doOutput = true
            }

            val responseCode = conn.responseCode
            val stream = if (responseCode in 200..299) conn.inputStream else (conn.errorStream ?: ByteArrayInputStream(ByteArray(0)))
            val body = stream.readBytes()
            val contentType = conn.contentType ?: "application/json"
            val mime = contentType.substringBefore(';').trim()
            val charset = contentType.substringAfter("charset=", "utf-8").substringBefore(';').trim()

            val headers = mutableMapOf(
                "Cache-Control" to "no-store",
                "Access-Control-Allow-Origin" to "*",
            )
            WebResourceResponse(mime, charset, responseCode, responseCode.toString(), headers, ByteArrayInputStream(body))
        } catch (e: Exception) {
            // Serveur injoignable : on répond un JSON d'erreur pour que l'UI dégrade proprement.
            val body = "{\"error\":\"fichero studio server unreachable: ${e.message?.replace("\"", "'")}\"}".toByteArray()
            WebResourceResponse("application/json", "utf-8", 502, "Bad Gateway", mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(body))
        }
    }
}
