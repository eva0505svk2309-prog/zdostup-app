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
    private const val KEY_ROUTE = "selected_route"
    private const val KEY_ROUTES = "selected_routes"

    /** Адрес API: основной домен + запасной (railway). Мобильная сеть часто
     *  плохо отвечает на up.railway.app — поэтому основной домен первый. */
    const val apiBase = "https://vpn.domstareishin.ru"
    const val apiFallback = "https://vpn-bot-production-8de0ead2.up.railway.app"
    const val botUrl = "https://t.me/zashishchenny_dostup_bot"
    const val channelUrl = "https://t.me/zashishchenny_dostup_official"

    /** Партнёрка: ИИ-ассистент Mira. Бонус VPN за переход по ссылке. */
    const val miraLink = "https://t.me/mira?start=ref_5170284114"

    fun saveDevice(ctx: Context, token: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_DEV, token).apply()
    }

    fun device(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_DEV, "") ?: ""

    /** Обёртка: пробует основной домен, при неудаче — запасной адрес. */
    private fun getBoth(path: String): JSONObject? {
        var err: Exception? = null
        for (base in listOf(apiBase, apiFallback)) {
            try {
                val r = get(null, base + path)
                if (r != null) return r
            } catch (e: Exception) { err = e }
        }
        if (err != null) throw err
        return null
    }

    private fun get(ctx: Context?, url: String): JSONObject? {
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
        // Reality-транспорт: ядро клиента (AndroidLibXrayLite) знает только
        // "tcp". Если сервер пришлёт "raw" или "xtls-rprx-vision" в flow,
        // клиент поднимает туннель и сразу его роняет. Приводим к "tcp"
        // и убираем flow на стороне клиента — так работает всегда.
        try {
            val outs = cfg.getJSONArray("outbounds")
            for (i in 0 until outs.length()) {
                val o = outs.getJSONObject(i)
                val st = o.optJSONObject("streamSettings") ?: continue
                if (st.optString("network", "tcp") != "tcp") st.put("network", "tcp")
                st.remove("flow")
            }
        } catch (e: Exception) { }
        // Маршруты для перебора: клиент умеет только vless/reality.
        // В лёгком ядре нет транспорта xhttp, такой маршрут клиент не
        // поднимает и зависает на нём вместо того, чтобы взять рабочий.
        val info = obj.optJSONArray("routes_info")
        val reality = ArrayList<String>()
        if (info != null) {
            for (i in 0 until info.length()) {
                val row = info.optJSONObject(i) ?: continue
                if (row.optString("type") == "reality") {
                    val n = row.optString("name")
                    if (n.isNotBlank()) reality.add(n)
                }
            }
        }
        // Амстердам — первый маршрут: он стабильнее остальных.
        val manual = selectedRoutes(ctx)
        val ordered = ArrayList<String>()
        if (manual.isNotEmpty()) {
            for (m in manual) if (reality.contains(m)) ordered.add(m)
        } else {
            reality.filter { it.contains("Amsterdam", true) }.forEach { ordered.add(it) }
            reality.filter { !it.contains("Amsterdam", true) }.forEach { ordered.add(it) }
        }
        if (ordered.isNotEmpty()) obj.put("routes", org.json.JSONArray(ordered))
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY, cfg.toString()).putString(KEY_META, obj.toString()).apply()
    }

    /** Обновляет конфиг; при первом запуске получает временный маршрут напрямую.
     *  route — имя конкретного маршрута, если клиент перебирает их по очереди. */
    fun fetchAndSave(ctx: Context, route: String? = null): String? {
        var tok = device(ctx)
        if (tok.isEmpty()) {
            try {
                val first = getBoth("/api/client-bootstrap?install=${installId(ctx)}")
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
            // Ручной выбор имеет приоритет: если пользователь закрепил маршрут,
            // просим именно его, а не «лучший» по мнению сервера.
            val wanted = route ?: selectedRoute(ctx)
            val routeParam = if (wanted.isNullOrEmpty()) "" else
                "&route=" + URLEncoder.encode(wanted, "UTF-8")
            val obj = getBoth("/api/client-config?device=$enc$routeParam")
                ?: return "Сервер недоступен"
            if (!obj.optBoolean("ok", false)) {
                val err = obj.optString("error", "Ошибка сервера")
                // Сервер больше не знает наш ключ устройства (например, его удалила
                // очистка). Не оставляем клиент без доступа: сбрасываем ключ и
                // сразу получаем новый первичным подключением.
                if (err.contains("unknown device", true)) {
                    saveDevice(ctx, "")
                    return fetchAndSave(ctx, route)
                }
                return err
            }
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

    /** Выбранный вручную маршрут: пусто — сервер выбирает сам. */
    fun selectedRoute(ctx: Context): String? {
        val v = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_ROUTE, "") ?: ""
        return v.ifBlank { null }
    }

    /** Маршруты, отмеченные пользователем галочками (в выбранном порядке). */
    fun selectedRoutes(ctx: Context): List<String> {
        val v = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_ROUTES, "") ?: ""
        if (v.isBlank()) return emptyList()
        return v.split("\u0001").filter { it.isNotBlank() }
    }

    fun setSelectedRoutes(ctx: Context, routes: List<String>) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_ROUTES, routes.joinToString("\u0001")).apply()
    }

    fun setSelectedRoute(ctx: Context, route: String?) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_ROUTE, route ?: "").apply()
    }

    /** Маршруты с задержками — для ручного выбора сервера в приложении. */
    fun routesInfo(ctx: Context): List<JSONObject> {
        val arr = meta(ctx).optJSONArray("routes_info") ?: return emptyList()
        return (0 until arr.length()).map { arr.getJSONObject(it) }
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
