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
    private const val PREFS = "zd_cfg_next"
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
        // Мобильная сеть и LTE-соты иногда отдают таймаут на первом запросе:
        // делаем две попытки с паузой, чтобы не выглядеть как «сервер недоступен».
        var lastError: Exception? = null
        repeat(2) { attempt ->
            try {
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.connectTimeout = 30000
                conn.readTimeout = 60000
                conn.setRequestProperty("Accept", "application/json")
                conn.connect()
                if (conn.responseCode != 200) return null
                return JSONObject(conn.inputStream.bufferedReader().readText())
            } catch (e: Exception) {
                lastError = e
                if (attempt == 0) Thread.sleep(1500)
            }
        }
        throw lastError ?: java.io.IOException("timeout")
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

    /** Обновляет конфиг; при первом запуске получает временный маршрут напрямую.
     *  route — имя конкретного маршрута, если клиент перебирает их по очереди. */
    fun fetchAndSave(ctx: Context, route: String? = null): String? {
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
                return friendly(e)
            }
        }
        return try {
            val enc = URLEncoder.encode(tok, "UTF-8")
            val routeParam = if (route.isNullOrEmpty()) "" else
                "&route=" + URLEncoder.encode(route, "UTF-8")
            val obj = get(ctx, "$apiBase/api/client-config?device=$enc$routeParam")
                ?: return "Сервер недоступен"
            if (!obj.optBoolean("ok", false)) return obj.optString("error", "Ошибка сервера")
            saveConfig(ctx, obj)
            null
        } catch (e: Exception) {
            "Нет связи с сервером: " + (e.message ?: "")
        }
    }

    private fun friendly(e: Exception): String {
        val m = (e.message ?: "").lowercase()
        val detail = when {
            m.contains("timeout") -> "сервер не ответил вовремя"
            m.contains("unknownhost") -> "не удалось определить адрес сервера"
            m.contains("ssl") || m.contains("certificate") -> "ошибка защищённого соединения"
            else -> m.ifBlank { "соединение прервано" }
        }
        return "Нет связи с сервером: " + detail + ". Проверьте интернет и попробуйте ещё раз."
    }

    fun load(ctx: Context): JSONObject? {
        val s = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null) ?: return null
        return try { JSONObject(s) } catch (e: Exception) { null }
    }

    /** Список маршрутов, которые сервер отдаёт для перебора. */
    fun routes(ctx: Context): List<String> {
        val arr = meta(ctx).optJSONArray("routes") ?: return emptyList()
        return (0 until arr.length()).map { arr.getString(it) }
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

    /** Активация промокода: сервер продлевает доступ этому устройству.
     *  Возвращает null при успехе, иначе — текст ошибки. */
    fun redeemPromo(ctx: Context, code: String): String? {
        val tok = device(ctx)
        if (tok.isEmpty()) return "Сначала подключитесь — устройство ещё не зарегистрировано"
        return try {
            val enc = URLEncoder.encode(tok, "UTF-8")
            val body = JSONObject()
                .put("device", tok)
                .put("code", code.trim())
            val conn = URL("$apiBase/api/promo/redeem").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 30000
            conn.readTimeout = 60000
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("Accept", "application/json")
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val codeResp = conn.responseCode
            val text = (if (codeResp in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            val obj = try { JSONObject(text) } catch (e: Exception) { JSONObject() }
            if (obj.optBoolean("ok", false)) {
                // Сервер продлил доступ — обновляем локальный конфиг и метаданные.
                fetchAndSave(ctx)
                null
            } else {
                obj.optString("error", "Промокод не активирован")
            }
        } catch (e: Exception) {
            friendly(e)
        }
    }
}
