package com.zdostup.app

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Конфиг Xray от нашего сервера: сервер сам выбирает лучший маршрут.
 * Токен устройства приходит по ссылке из бота.
 */
object ConfigStore {
    private const val PREFS = "zd_cfg"
    private const val KEY = "config"
    private const val KEY_DEV = "device"
    private const val KEY_META = "meta"
    private const val KEY_INSTALL = "install_id"

    /** Адрес API: задаётся при сборке. */
    const val apiBase = "https://vpn-bot-production-8de0ead2.up.railway.app"
    const val botUrl = "https://t.me/zashishchenny_dostup_bot"
    const val channelUrl = "https://t.me/zashishchenny_dostup_official"

    fun saveDevice(ctx: Context, token: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_DEV, token).apply()
    }

    fun device(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_DEV, "") ?: ""

    private fun get(ctx: Context, url: String): JSONObject? {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 20000
        conn.setRequestProperty("Accept", "application/json")
        conn.connect()
        if (conn.responseCode != 200) return null
        return JSONObject(conn.inputStream.bufferedReader().readText())
    }

    private fun installId(ctx: Context): String {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val saved = p.getString(KEY_INSTALL, "") ?: ""
        if (saved.matches(Regex("[a-f0-9]{32,64}"))) return saved
        val fresh = java.util.UUID.randomUUID().toString().replace("-", "")
        p.edit().putString(KEY_INSTALL, fresh).apply()
        return fresh
    }

    private fun saveConfig(ctx: Context, obj: JSONObject) {
        val cfg = obj.getJSONObject("config")
        cfg.put("server", obj.optString("server"))
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY, cfg.toString()).putString(KEY_META, obj.toString()).apply()
    }

    /** Обновляет конфиг; при первом запуске получает временный маршрут напрямую. */
    fun fetchAndSave(ctx: Context): String? {
        var tok = device(ctx)
        if (tok.isEmpty()) {
            try {
                val first = get(ctx, "$apiBase/api/client-bootstrap?install=${installId(ctx)}")
                    ?: return "Сервер первичного подключения недоступен"
                if (!first.optBoolean("ok", false)) return first.optString("error", "Ошибка первичного подключения")
                tok = first.optString("device", "")
                if (tok.isEmpty()) return "Сервер не выдал ключ устройства"
                saveDevice(ctx, tok); saveConfig(ctx, first)
                return null
            } catch (e: Exception) {
                return "Нет связи с сервером: " + (e.message ?: "")
            }
        }
        return try {
            val enc = URLEncoder.encode(tok, "UTF-8")
            val obj = get(ctx, "$apiBase/api/client-config?device=$enc")
                ?: return "Сервер недоступен"
            if (!obj.optBoolean("ok", false)) return obj.optString("error", "Ошибка сервера")
            saveConfig(ctx, obj)
            null
        } catch (e: Exception) {
            "Нет связи с сервером: " + (e.message ?: "")
        }
    }

    fun load(ctx: Context): JSONObject? {
        val s = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null) ?: return null
        return try { JSONObject(s) } catch (e: Exception) { null }
    }

    fun meta(ctx: Context): JSONObject {
        val s = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_META, null) ?: return JSONObject()
        return try { JSONObject(s) } catch (e: Exception) { JSONObject() }
    }

    /** История платежей: список map-представлений. */
    fun payments(ctx: Context): List<JSONObject> {
        val tok = device(ctx)
        if (tok.isEmpty()) return emptyList()
        return try {
            val enc = URLEncoder.encode(tok, "UTF-8")
            val obj = get(ctx, "$apiBase/api/payments/history?device=$enc") ?: return emptyList()
            val arr = obj.optJSONArray("payments") ?: return emptyList()
            (0 until arr.length()).map { arr.getJSONObject(it) }
        } catch (e: Exception) { emptyList() }
    }
}
