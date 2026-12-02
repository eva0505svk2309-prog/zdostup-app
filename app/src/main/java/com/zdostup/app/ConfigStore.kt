package com.zdostup.app

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Конфиг Xray от нашего сервера: сервер сам выбирает лучший маршрут.
 * Токен устройства приходит по ссылке из бота.
 */
object ConfigStore {
    private const val PREFS = "zd_cfg"
    private const val KEY = "config"
    private const val KEY_DEV = "device"

    /** Адрес API: задаётся при сборке (buildConfigField) или ресурсом. */
    var apiBase: String = "https://vpn-bot-production-8de0ead2.up.railway.app"

    fun saveDevice(ctx: Context, token: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_DEV, token).apply()
    }

    fun device(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_DEV, "") ?: ""

    fun fetchAndSave(ctx: Context): String? {
        val tok = device(ctx)
        if (tok.isEmpty()) return "Приложение не привязано к аккаунту"
        val url = "$apiBase/api/client-config?device=$tok"
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 15000
            conn.readTimeout = 20000
            conn.setRequestProperty("Accept", "application/json")
            conn.connect()
            if (conn.responseCode != 200) return "Сервер ответил ${conn.responseCode}"
            val text = conn.inputStream.bufferedReader().readText()
            val obj = JSONObject(text)
            if (!obj.optBoolean("ok", false)) return obj.optString("error", "Ошибка сервера")
            val cfg = obj.getJSONObject("config")
            cfg.put("server", obj.optString("server"))
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY, cfg.toString()).apply()
            null
        } catch (e: Exception) {
            "Нет связи с сервером: ${e.message}"
        }
    }

    fun load(ctx: Context): JSONObject? {
        val s = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null) ?: return null
        return try { JSONObject(s) } catch (e: Exception) { null }
    }
}
