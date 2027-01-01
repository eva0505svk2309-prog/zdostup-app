package com.zdostup.app

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.bottomnavigation.BottomNavigationView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {
    private val io = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private var container: FrameLayout? = null
    private var startedAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        container = findViewById(R.id.container)
        val nav = findViewById<BottomNavigationView>(R.id.nav)
        nav.setOnNavigationItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_home -> showHome()
                R.id.nav_tools -> showTools()
                R.id.nav_premium -> showSubscription()
                R.id.nav_profile -> showProfile()
            }
            true
        }
        nav.selectedItemId = R.id.nav_home
        handleDeepLink(intent)
        handler.postDelayed(ticker, 1000)
    }

    private fun handleDeepLink(i: Intent?) {
        val token = i?.data?.getQueryParameter("device") ?: i?.getStringExtra("device")
        if (!token.isNullOrEmpty()) {
            ConfigStore.saveDevice(this, token)
            toast("Приложение привязано к аккаунту")
            refreshMeta()
        }
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        setIntent(i)
        handleDeepLink(i)
    }

    // ---------------- экраны ----------------
    private fun inflate(layout: Int): View =
        LayoutInflater.from(this).inflate(layout, container, false)

    private fun showHome() {
        val v = inflate(R.layout.screen_home)
        container?.removeAllViews()
        container?.addView(v)
        val power = v.findViewById<ImageButton>(R.id.power)
        power.setOnClickListener { toggle() }
        updateHome(v)
    }

    override fun onResume() {
        super.onResume()
        handler.postDelayed({ rescueStuckConnecting() }, 2000)
        // Периодическая страховка, пока приложение на экране.
        handler.postDelayed(connectingWatcher, 30000L)
        // Мета-данные подписки обновляем при возврате в приложение: раньше
        // профиль показывал устаревшие «нет доступа / trial / 0 дней», хотя
        // сервер уже выдал бессрочный доступ.
        handler.postDelayed({ refreshMeta() }, 800)
    }

    private val connectingWatcher = object : Runnable {
        override fun run() {
            rescueStuckConnecting()
            handler.postDelayed(this, 30000L)
        }
    }

    private fun updateHome(v: View) {
        val meta = ConfigStore.meta(this)
        val st = VpnServiceHolder.state()
        val timer = v.findViewById<TextView>(R.id.timer)
        val conn = v.findViewById<TextView>(R.id.conn_state)
        val power = v.findViewById<ImageButton>(R.id.power)
        val route = v.findViewById<TextView>(R.id.route_name)
        val ping = v.findViewById<TextView>(R.id.route_ping)
        val until = v.findViewById<TextView>(R.id.sub_until)

        val selected = ConfigStore.selectedRoute(this)
        route.text = selected ?: meta.optString("server", "—").ifEmpty { "—" }
        val ms = meta.optInt("ping", 0)
        ping.text = if (ms > 0) ms.toString() + " мс" else "—"
        // Тап по карточке маршрута открывает ручной выбор сервера.
        v.findViewById<View>(R.id.route_card)?.setOnClickListener { showServerPicker() }
        val days = meta.optInt("days", 0)
        until.text = if (days > 0) "ещё " + days + " дн." else "—"

        // Блок бесплатного доступа и рекламы. Сервер отдаёт state (trial/active/
        // grace/none), ads и ad_free_days — по ним клиент честно показывает,
        // сколько дней осталось бесплатно и когда включается реклама.
        val freeTitle = v.findViewById<TextView>(R.id.free_title)
        val freeDays = v.findViewById<TextView>(R.id.free_days)
        val adsNote = v.findViewById<TextView>(R.id.ads_note)
        val state = meta.optString("state", "")
        val adsOn = meta.optBoolean("ads", false)
        val adFree = meta.optInt("ad_free_days", 4)
        if (freeTitle != null && freeDays != null && adsNote != null) {
            when (state) {
                "trial" -> {
                    freeTitle.text = "Бесплатный доступ"
                    freeDays.text = "Осталось " + days + " дн. без рекламы"
                    adsNote.visibility = View.GONE
                }
                "grace" -> {
                    freeTitle.text = "Доступ продолжается"
                    freeDays.text = "Осталось " + days + " дн."
                    adsNote.text = "Показывается реклама. Оплата убирает её и продлевает доступ."
                    adsNote.visibility = View.VISIBLE
                }
                "active" -> {
                    freeTitle.text = "Подписка активна"
                    freeDays.text = if (days > 0) "Осталось " + days + " дн." else "Бессрочно"
                    adsNote.visibility = View.GONE
                }
                else -> {
                    freeTitle.text = "Доступ не активен"
                    freeDays.text = "Продлите подписку в боте"
                    adsNote.visibility = View.GONE
                }
            }
        }

        when (st) {
            is VpnServiceHolder.State.Connected -> {
                conn.text = "Подключено"
                conn.setTextColor(0xFF3ED598.toInt())
                power.setBackgroundResource(R.drawable.power_on)
                val since = VpnServiceHolder.connectedAt().takeIf { it > 0 } ?: startedAt
                timer.text = formatElapsed(System.currentTimeMillis() - since)
            }
            is VpnServiceHolder.State.Connecting -> {
                conn.text = "Подключение…"
                conn.setTextColor(0xFFFFB020.toInt())
                power.setBackgroundResource(R.drawable.power_on)
            }
            is VpnServiceHolder.State.Disconnected -> {
                conn.text = st.error ?: "Отключено"
                conn.setTextColor(0xFFFFB020.toInt())
                power.setBackgroundResource(R.drawable.power_off)
                timer.text = "00:00:00"
            }
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            val v = container?.getChildAt(0) ?: null
            if (v != null && v.findViewById<TextView>(R.id.timer) != null) updateHome(v)
            handler.postDelayed(this, 1000)
        }
    }

    private fun formatElapsed(ms: Long): String {
        val s = ms / 1000
        return String.format(Locale.US, "%02d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
    }

    private fun showTools() {
        val v = inflate(R.layout.screen_utilities)
        container?.removeAllViews()
        container?.addView(v)
        val bar = v.findViewById<ProgressBar>(R.id.speed_bar)
        val txt = v.findViewById<TextView>(R.id.speed_text)
        val btn = v.findViewById<TextView>(R.id.speed_btn)
        btn.setOnClickListener {
            btn.isEnabled = false
            txt.text = "Измеряем…"
            bar.progress = 0
            io.submit {
                val mbps = measureSpeed()
                runOnUiThread {
                    bar.progress = 100
                    txt.text = "Скорость: " + mbps + " Мбит/с"
                    btn.isEnabled = true
                }
            }
        }
        val splitInfo = v.findViewById<TextView>(R.id.split_info)
        splitInfo.text = SplitTunnel.summary(this)
        v.findViewById<TextView>(R.id.split_btn).setOnClickListener { showSplitApps(splitInfo) }
        v.findViewById<TextView>(R.id.split_mode_btn).setOnClickListener { showSplitMode(splitInfo) }
        val list = v.findViewById<TextView>(R.id.services_list)
        v.findViewById<TextView>(R.id.check_btn).setOnClickListener {
            list.text = "Проверяем…"
            io.submit {
                val res = checkServices()
                runOnUiThread { list.text = res }
            }
        }
    }

    private fun showSplitMode(info: TextView) {
        val modes = arrayOf("Всё через VPN, кроме выбранных", "Через VPN только выбранные")
        val cur = if (SplitTunnel.mode(this) == SplitTunnel.MODE_INCLUDE) 1 else 0
        AlertDialog.Builder(this).setTitle("Режим обхода")
            .setSingleChoiceItems(modes, cur) { d, w ->
                SplitTunnel.setMode(this, if (w == 1) SplitTunnel.MODE_INCLUDE else SplitTunnel.MODE_EXCLUDE)
                info.text = SplitTunnel.summary(this); d.dismiss(); applySplitNow()
            }.setNegativeButton("Закрыть", null).show()
    }

    private fun showSplitApps(info: TextView) {
        toast("Загружаем список приложений…")
        io.submit {
            val apps = SplitTunnel.installed(this)
            val sel = SplitTunnel.selected(this).toMutableSet()
            runOnUiThread {
                if (apps.isEmpty()) { toast("Не удалось получить список приложений"); return@runOnUiThread }
                val labels = apps.map { (if (SplitTunnel.RU_PRESET.containsKey(it.pkg)) "\uD83C\uDDF7\uD83C\uDDFA " else "") + it.label }.toTypedArray()
                val checked = apps.map { sel.contains(it.pkg) }.toBooleanArray()
                val title = if (SplitTunnel.mode(this) == SplitTunnel.MODE_INCLUDE) "Через VPN пойдут отмеченные" else "Мимо VPN пойдут отмеченные"
                AlertDialog.Builder(this).setTitle(title)
                    .setMultiChoiceItems(labels, checked) { _, w, on -> if (on) sel.add(apps[w].pkg) else sel.remove(apps[w].pkg) }
                    .setNeutralButton("Все российские") { _, _ ->
                        sel.addAll(SplitTunnel.RU_PRESET.keys); SplitTunnel.setSelected(this, sel)
                        info.text = SplitTunnel.summary(this); applySplitNow()
                    }
                    .setNegativeButton("Отмена", null)
                    .setPositiveButton("Сохранить") { _, _ ->
                        SplitTunnel.setSelected(this, sel); info.text = SplitTunnel.summary(this); applySplitNow()
                    }.show()
            }
        }
    }

    private fun applySplitNow() {
        val st = VpnServiceHolder.state()
        if (st is VpnServiceHolder.State.Connected || st is VpnServiceHolder.State.Connecting) {
            toast("Применяем: переподключаем VPN…")
                    runCatching { stopService(Intent(this, VpnService::class.java)) }
                    runCatching { startService(Intent(this, VpnService::class.java).setAction(VpnService.ACTION_STOP)) }
            handler.postDelayed({ startVpn(ConfigStore.routes(this)) }, 1500)
        } else toast("Сохранено. Применится при подключении")
    }

    /** Честный замер скорости через туннель.
     *
     * Раньше качался всего 1 МБ и в замер попадали TLS-рукопожатие и разогрев
     * соединения — из-за этого клиент показывал ~3 Мбит/с при реальных ~30.
     * Теперь: 8 МБ, отсчёт начинается после рукопожатия и первых 512 КБ
     * (разогрев), плюс отдельно замеряется задержка до сервера.
     */
    private fun measureSpeed(): Int {
        return try {
            val url = java.net.URL(ConfigStore.apiBase + "/api/speed?download=1&size=8388608")
            val conn = url.openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 15000
            conn.readTimeout = 60000
            conn.connect()
            val buf = conn.inputStream
            val chunk = ByteArray(64 * 1024)
            var total = 0L
            var measured = 0L
            var t0 = 0L
            val warmup = 512L * 1024
            while (true) {
                val n = buf.read(chunk)
                if (n <= 0) break
                total += n
                if (t0 == 0L) {
                    // Первые 512 КБ — прогрев, их в счёт не берём.
                    if (total >= warmup) t0 = System.currentTimeMillis()
                } else {
                    measured += n
                }
            }
            buf.close(); conn.disconnect()
            if (t0 == 0L || measured <= 0) return 0
            val ms = (System.currentTimeMillis() - t0).coerceAtLeast(1)
            val mbps = (measured * 8.0 / 1000.0 / ms).toInt()
            if (mbps <= 0) 0 else mbps.coerceAtMost(999)
        } catch (e: Exception) { 0 }
    }

    /** Задержка до сервера в миллисекундах (3 замера, берём лучший). */
    private fun measurePing(): Long {
        var best = Long.MAX_VALUE
        repeat(3) {
            val t0 = System.currentTimeMillis()
            try {
                val conn = java.net.URL(ConfigStore.apiBase + "/health").openConnection()
                        as java.net.HttpURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                conn.connect()
                conn.inputStream.use { it.read() }
                conn.disconnect()
                val d = System.currentTimeMillis() - t0
                if (d in 1..5000 && d < best) best = d
            } catch (e: Exception) { }
            try { Thread.sleep(150) } catch (e: Exception) { }
        }
        return if (best == Long.MAX_VALUE) 0 else best
    }

    private fun checkServices(): String {
        val svc = listOf(
            "YouTube" to "https://www.youtube.com/generate_204",
            "Google" to "https://www.gstatic.com/generate_204",
            "Telegram" to "https://telegram.org",
            "WhatsApp" to "https://web.whatsapp.com",
            "Instagram" to "https://www.instagram.com",
            "VK" to "https://vk.com",
            "Spotify" to "https://www.spotify.com"
        )
        // Проверяем параллельно: девять запросов подряд по 6 с — это минута ожидания.
        val pool = java.util.concurrent.Executors.newFixedThreadPool(svc.size)
        try {
            val futures = svc.map { (name, url) ->
                pool.submit<String> {
                    var mark = "—"
                    try {
                        val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                        conn.connectTimeout = 4000
                        conn.readTimeout = 4000
                        conn.instanceFollowRedirects = false
                        conn.setRequestProperty("User-Agent", "Mozilla/5.0 Chrome/120")
                        conn.connect()
                        mark = if (conn.responseCode in 200..399) "доступен" else "код " + conn.responseCode
                        conn.disconnect()
                    } catch (e: Exception) { mark = "недоступен" }
                    name + " — " + mark
                }
            }
            return futures.map { it.get() }.joinToString("\n").trim()
        } finally {
            pool.shutdown()
        }
    }

    private fun showSubscription() {
        val v = inflate(R.layout.screen_subscription)
        container?.removeAllViews()
        container?.addView(v)
        val meta = ConfigStore.meta(this)
        val days = meta.optInt("days", 0)
        v.findViewById<TextView>(R.id.sub_status).text = if (days > 0) "Активна" else "Не активна"
        val until = meta.optLong("until", 0L)
        v.findViewById<TextView>(R.id.sub_date).text =
            if (until > 0) SimpleDateFormat("d MMMM yyyy", Locale("ru")).format(Date(until * 1000)) else "—"
        v.findViewById<TextView>(R.id.sub_days).text = days.toString()
        v.findViewById<TextView>(R.id.plan_badge).text = meta.optString("plan", "TRIAL").uppercase(Locale.US)
        v.findViewById<TextView>(R.id.pay_btn).setOnClickListener {
            openUri(ConfigStore.botUrl)
        }
        // Промокод: активация продлевает доступ на срок кода.
        v.findViewById<EditText>(R.id.promo_code).setOnClickListener { }
        v.findViewById<TextView>(R.id.promo_btn).setOnClickListener {
            val code = v.findViewById<EditText>(R.id.promo_code).text?.toString().orEmpty().trim()
            val note = v.findViewById<TextView>(R.id.promo_note)
            if (code.isEmpty()) {
                note.visibility = View.VISIBLE
                note.text = "Введите промокод"
                return@setOnClickListener
            }
            note.visibility = View.VISIBLE
            note.text = "Проверяю…"
            io.submit {
                val err = ConfigStore.redeemPromo(this, code)
                runOnUiThread {
                    if (err == null) {
                        note.text = "Промокод активирован. Доступ продлён."
                        showSubscription()
                    } else {
                        note.text = err
                    }
                }
            }
        }
        v.findViewById<TextView>(R.id.history_btn).setOnClickListener {
            io.submit {
                val pays = ConfigStore.payments(this)
                val txt = if (pays.isEmpty()) "Платежей пока нет"
                else pays.joinToString("\n") { p ->
                    val ts = p.optLong("ts", 0L) * 1000
                    val d = SimpleDateFormat("dd.MM.yyyy", Locale.US).format(Date(ts))
                    d + " · " + p.optString("plan") + " · " + p.optInt("stars") + " ⭐ " + p.optString("status")
                }
                runOnUiThread { AlertDialog.Builder(this).setTitle("История платежей").setMessage(txt).setPositiveButton("Закрыть", null).show() }
            }
        }
    }

    private fun showProfile() {
        val v = inflate(R.layout.screen_profile)
        container?.removeAllViews()
        container?.addView(v)
        val meta = ConfigStore.meta(this)
        val tok = ConfigStore.device(this)
        v.findViewById<TextView>(R.id.device_id).text =
            "ID устройства: " + if (tok.length > 8) tok.substring(0, 4) + "-" + tok.substring(4, 8) + "-" + tok.substring(8, 12) else "—"
        val days = meta.optInt("days", 0)
        v.findViewById<TextView>(R.id.prof_status).text = "Статус: " + if (days > 0) "активна" else "нет доступа"
        val until = meta.optLong("until", 0L)
        v.findViewById<TextView>(R.id.prof_until).text = "Действует до: " +
            if (until > 0) SimpleDateFormat("d MMMM yyyy", Locale("ru")).format(Date(until * 1000)) else "—"
        val planRu = when (meta.optString("plan", "")) {
            "permanent" -> "бессрочный"
            "trial" -> "пробный"
            "" -> "—"
            else -> meta.optString("plan", "—")
        }
        v.findViewById<TextView>(R.id.prof_plan).text = "Тариф: " + planRu
        v.findViewById<TextView>(R.id.m_support).setOnClickListener { openUri(ConfigStore.botUrl) }
        v.findViewById<TextView>(R.id.m_channel).setOnClickListener { openUri(ConfigStore.channelUrl) }
        v.findViewById<TextView>(R.id.m_mira).setOnClickListener { openUri(ConfigStore.miraLink) }
        v.findViewById<TextView>(R.id.m_link).setOnClickListener {
            openUri(ConfigStore.apiBase + "/sub/" + meta.optString("uuid", ""))
        }
        v.findViewById<TextView>(R.id.m_agreement).setOnClickListener { openUri(ConfigStore.apiBase + "/terms") }
        v.findViewById<TextView>(R.id.m_logs).setOnClickListener { showDiagnostics() }
        v.findViewById<TextView>(R.id.m_update).setOnClickListener { checkUpdateManually() }
    }


    // ---------------- ручной выбор сервера ----------------

    /**
     * Диалог выбора сервера: список маршрутов с задержкой. «Автоматически» —
     * сервер сам выбирает лучший, конкретный маршрут закрепляется до упора.
     */
    private fun showServerPicker() {
        val routes = ConfigStore.routesInfo(this)
        if (routes.isEmpty()) {
            toast("Список серверов недоступен, подключитесь и попробуйте снова")
            return
        }
        // Отмеченные галочками серверы: пользователь выбирает вручную, порядок
        // сохраняется — клиент перебирает именно его.
        val checked = BooleanArray(routes.size) { i ->
            val n = routes[i].optString("name")
            val manual = ConfigStore.selectedRoutes(this)
            if (manual.isNotEmpty()) n in manual else n.contains("Amsterdam", true)
        }
        val labels = ArrayList<String>()
        for (i in routes.indices) {
            val r = routes[i]
            val name = r.optString("name", "—")
            val typeRu = when (r.optString("type", "")) {
                "reality" -> "VLESS"; "xhttp" -> "XHTTP"; "mtproto" -> "MTProto"; else -> ""
            }
            val msv = r.optInt("ms", 0)
            val mark = if (msv > 0) "$msv мс" else "нет замера"
            val typePart = if (typeRu.isNotEmpty()) " · $typeRu" else ""
            labels.add(name + typePart + " · " + mark)
        }
        AlertDialog.Builder(this)
            .setTitle("Выбор сервера\nОтметьте нужные — можно несколько")
            .setMultiChoiceItems(labels.toTypedArray(), checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Применить") { _, _ ->
                val picked = ArrayList<String>()
                for (i in routes.indices) if (checked[i]) picked.add(routes[i].optString("name"))
                ConfigStore.setSelectedRoutes(this, picked)
                ConfigStore.setSelectedRoute(this, picked.firstOrNull())
                val st = VpnServiceHolder.state()
                if (st is VpnServiceHolder.State.Connected || st is VpnServiceHolder.State.Connecting ||
                    VpnServiceHolder.serviceActive()) {
                    runCatching {
                        runCatching { stopService(Intent(this, VpnService::class.java)) }
                        runCatching { startService(Intent(this, VpnService::class.java).setAction(VpnService.ACTION_STOP)) }
                    }
                }
                toast(if (picked.isEmpty()) "Сервер выберет маршрут сам" else "Серверы: " + picked.joinToString(", "))
                handler.postDelayed({
                    io.submit {
                        val err = ConfigStore.fetchAndSave(this)
                        runOnUiThread {
                            if (err != null) toast(err) else startVpn(ConfigStore.routes(this))
                        }
                    }
                }, 800)
            }
            .show()
    }

    // ---------------- обновление клиента ----------------

    /** Ручная проверка обновлений: кнопка «Обновить клиент» в профиле. */
    private fun requestNotificationPermission() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
            }
        } catch (e: Exception) { }
    }

    private fun checkUpdateManually() {
        toast("Проверяем обновления…")
        io.execute {
            val rel = AppUpdater.check(this)
            runOnUiThread {
                if (rel == null) {
                    AlertDialog.Builder(this)
                        .setTitle("Проверка не удалась")
                        .setMessage("Не удалось связаться с сервером обновлений. Проверьте интернет и попробуйте ещё раз.")
                        .setPositiveButton("Закрыть", null).show()
                    return@runOnUiThread
                }
                if (!AppUpdater.isUpdateAvailable(this, rel)) {
                    AlertDialog.Builder(this)
                        .setTitle("Обновлений нет")
                        .setMessage("У вас установлена последняя версия (${AppUpdater.currentVersionName(this)}).")
                        .setPositiveButton("ОК", null).show()
                    return@runOnUiThread
                }
                showUpdateDialog(rel)
            }
        }
    }

    /** Диалог обновления: скачивание APK с прогрессом и установка. */
    private fun showUpdateDialog(rel: AppUpdater.Release) {
        val msg = StringBuilder()
        msg.append("Доступна версия ").append(rel.versionName).append(".")
        if (rel.notes.isNotBlank()) msg.append("\n\n").append(rel.notes)
        msg.append("\n\nОбновление занимает несколько секунд.")
        AlertDialog.Builder(this)
            .setTitle("Вышла новая версия")
            .setMessage(msg.toString())
            .setPositiveButton("Обновить") { _, _ -> downloadAndInstall(rel) }
            .setNegativeButton("Позже", null)
            .show()
    }

    /** Скачивает APK в фоне и открывает системный установщик. */
    private fun downloadAndInstall(rel: AppUpdater.Release) {
        val dlg = AlertDialog.Builder(this)
            .setTitle("Скачиваем обновление")
            .setMessage("0%")
            .setCancelable(false)
            .create()
        dlg.show()
        io.execute {
            val file = AppUpdater.download(this, rel.url) { pct ->
                runOnUiThread { dlg.setMessage("$pct%") }
            }
            runOnUiThread {
                if (file == null) {
                    dlg.dismiss()
                    AlertDialog.Builder(this)
                        .setTitle("Не удалось скачать")
                        .setMessage(AppUpdater.lastError.ifBlank { "Ошибка загрузки" })
                        .setPositiveButton("Закрыть", null).show()
                    return@runOnUiThread
                }
                dlg.dismiss()
                if (!AppUpdater.install(this, file)) {
                    AlertDialog.Builder(this)
                        .setTitle("Не удалось открыть установщик")
                        .setMessage(AppUpdater.lastError.ifBlank { "Проверьте разрешения на установку из этого приложения" })
                        .setPositiveButton("Закрыть", null).show()
                }
            }
        }
    }

    /** Фоновая проверка при запуске: уведомляем, если вышла новая версия. */
    private fun checkUpdateInBackground() {
        io.execute {
            val rel = AppUpdater.check(this)
            if (rel != null && AppUpdater.isUpdateAvailable(this, rel)) {
                AppUpdater.notifyUpdate(this, rel.versionName)
            }
        }
    }

    private fun showDiagnostics() {
        val meta = ConfigStore.meta(this)
        val st = VpnServiceHolder.state()
        val txt = buildString {
            append("Версия клиента: ").append(AppUpdater.currentVersionName(this@MainActivity))
                .append(" (").append(AppUpdater.currentVersionCode(this@MainActivity)).append(")\n")
            append("Состояние: ").append(st.javaClass.simpleName).append("\n")
            append("Устройство: ").append(ConfigStore.device(this@MainActivity)).append("\n")
            append("Маршрут: ").append(meta.optString("server", "—")).append("\n")
            append("Задержка: ").append(meta.optInt("ping", 0)).append(" мс\n")
            append("Осталось дней: ").append(meta.optInt("days", 0)).append("\n")
            append("Тариф: ").append(meta.optString("plan", "—")).append("\n")
            append("Конфиг получен: ").append(if (ConfigStore.load(this@MainActivity) != null) "да" else "нет").append("\n")
            val prefs = getSharedPreferences("zd_diag", MODE_PRIVATE)
            val savedError = prefs.getString("last_error", null) ?: VpnServiceHolder.lastError()
            append("Последняя ошибка: ").append(savedError ?: "нет")
        }
        AlertDialog.Builder(this).setTitle("Диагностика").setMessage(txt).setPositiveButton("Закрыть", null).show()
    }

    // ---------------- подключение ----------------
    private fun toggle() {
        val st = VpnServiceHolder.state()
        // Сервис может быть жив, но в состоянии Disconnected (ошибка обрыва) —
        // тогда кнопка его выключает, а не пытается включить поверх.
        if (st is VpnServiceHolder.State.Connected || st is VpnServiceHolder.State.Connecting ||
            VpnServiceHolder.serviceActive()) {
            VpnServiceHolder.set(VpnServiceHolder.State.Disconnected())
                    runCatching { stopService(Intent(this, VpnService::class.java)) }
                    runCatching { startService(Intent(this, VpnService::class.java).setAction(VpnService.ACTION_STOP)) }
            container?.getChildAt(0)?.let { if (it.findViewById<TextView>(R.id.timer) != null) updateHome(it) }
            return
        }
        toast(if (ConfigStore.device(this).isEmpty()) "Готовим первое подключение…" else "Проверяем доступ…")
        io.submit {
            // 1) Получаем список маршрутов и конфиг по умолчанию
            var err = ConfigStore.fetchAndSave(this)
            if (err != null) {
                runOnUiThread { toast(err) }
                return@submit
            }
            val routes = ConfigStore.routes(this)
            runOnUiThread {
                requestNotifyPermission()
                val prep = android.net.VpnService.prepare(this)
                if (prep != null) {
                    AlertDialog.Builder(this)
                        .setTitle("Разрешение VPN")
                        .setMessage("Android может использовать только один VPN одновременно. Если включён Proton VPN или другой VPN, сначала отключите его, затем разрешите подключение «Защищённый доступ».")
                        .setNegativeButton("Отмена", null)
                        .setPositiveButton("Открыть настройки") { _, _ ->
                            try { startActivityForResult(prep, 1001) } catch (e: Exception) { toast("Не удалось открыть системное разрешение VPN") }
                        }.show()
                } else { startVpn(routes) }
            }
        }
    }

    /**
     * Android 13+ не показывает foreground-уведомление без разрешения.
     * Без него сервис выглядит запущенным в фоне, и система может убить
     * его с ForegroundServiceDidNotStartInTimeException. Просим один раз.
     */
    private fun requestNotifyPermission() {
        if (android.os.Build.VERSION.SDK_INT < 33) return
        val granted = androidx.core.content.ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (granted) return
        runCatching {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1002)
        }
    }

    /** Перебирает маршруты: если текущий не даёт трафика, подключаем следующий. */
    private fun startVpn(routes: List<String> = emptyList()) {
        val manual = ConfigStore.selectedRoutes(this)
        val eff = if (manual.isNotEmpty()) manual else routes
        val cfg = ConfigStore.load(this)
        if (cfg == null) { toast("Нет конфигурации"); return }
        startedAt = System.currentTimeMillis()
        val intent = Intent(this, VpnService::class.java).apply {
            putExtra("config", cfg.toString())
            putExtra("server", cfg.optString("server"))
            putExtra("routes", eff.joinToString("|"))
        }
        // Кнопка «Подключиться» нажимается в видимой Activity, значит приложение
        // на переднем плане. В этом случае сервис можно поднять обычным
        // startService(): foreground-уведомление сервис поднимает сам из
        // onCreate, и Android не считает сервис запущенным из фона.
        // Раньше здесь был startForegroundService — на части прошивок
        // (Android 14/15, REDMAGIC) процесс успевали убить до вызова
        // startForeground, и система выдавала
        // ForegroundServiceDidNotStartInTimeException.
        // Поэтому основной путь — startService, а foreground-запуск остаётся
        // запасным (если вдруг обычный запуск запрещён).
        var started = false
        try {
            startService(intent)
            started = true
        } catch (e: Exception) {
            Log.w("ZD-Client", "startService не сработал: " + (e.message ?: e.javaClass.simpleName))
        }
        if (!started) {
            runCatching {
                ContextCompat.startForegroundService(this, Intent(this, VpnService::class.java).apply {
                    putExtra("config", cfg.toString())
                    putExtra("server", cfg.optString("server"))
                    putExtra("routes", eff.joinToString("|"))
                })
            }.onFailure { err -> toast(err.message ?: "Ошибка запуска") }
        }
        // Переключением маршрутов управляет только сервис: второй цикл здесь
        // перезапускал VPN поверх рабочего соединения.
    }

    /** Страховка: если сервис «завис» в состоянии Connecting — перезапускаем подключение. */
    private fun rescueStuckConnecting() {
        val st = VpnServiceHolder.state()
        if (st !is VpnServiceHolder.State.Connecting) return
        if (startedAt == 0L || System.currentTimeMillis() - startedAt < 45000L) return
        io.submit {
            runCatching { ConfigStore.fetchAndSave(this) }
            runOnUiThread {
                if (VpnServiceHolder.state() !is VpnServiceHolder.State.Connecting) return@runOnUiThread
                startedAt = System.currentTimeMillis()
                startVpn(ConfigStore.routes(this))
            }
        }
        // Страховка: если и через 90 секунд всё ещё «Подключение…» — показываем причину,
        // чтобы приложение не висело в вечном ожидании.
        handler.postDelayed({
            val s = VpnServiceHolder.state()
            if (s is VpnServiceHolder.State.Connecting) {
                VpnServiceHolder.set(VpnServiceHolder.State.Disconnected("Подключение не завершилось"))
                toast("Не удалось подключиться: маршрут не отвечает")
            }
        }, 90000L)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1001) {
            if (resultCode == RESULT_OK) startVpn(ConfigStore.routes(this)) else toast("Доступ к VPN не выдан")
        }
    }

    private fun refreshMeta() {
        io.submit {
            ConfigStore.fetchAndSave(this)
            runOnUiThread {
                val top = container?.getChildAt(0)
                if (top != null) {
                    if (top.findViewById<TextView>(R.id.timer) != null) updateHome(top)
                    if (top.findViewById<TextView>(R.id.prof_until) != null) showProfile()
                }
            }
        }
    }

    private fun openUri(url: String) {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: Exception) { toast("Не удалось открыть ссылку") }
    }

    private fun toast(msg: String) {
        runOnUiThread { android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show() }
    }
}
