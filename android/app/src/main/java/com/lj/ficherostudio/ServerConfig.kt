package com.lj.ficherostudio

import android.content.Context

/** URL du serveur Fichero Studio (Node) joignable depuis l'appareil. */
object ServerConfig {
    private const val PREFS = "fichero_studio"
    private const val KEY = "server_url"
    private const val DEFAULT = "http://127.0.0.1:3000"

    fun get(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null) ?: DEFAULT

    fun set(ctx: Context, url: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, url).apply()
    }
}
