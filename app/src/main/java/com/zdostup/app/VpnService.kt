package com.zdostup.app

import android.app.*
import android.content.*
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import libv2ray.*
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * VPN-сервис с двумя механиками:
 *  1) Авто-реконнект: после подключения работает watchdog — он проверяет туннель
 *     через сеть VPN и при обрыве перезапускает ядро, переходя на следующий маршрут.
 *  2) Ротация маршрутов: список маршрутов приходит из сервера, клиент перебирает
 *     их по кругу, пока не найдёт рабочий.
 */
class VpnService : android.net.VpnService() {
    private var tun: ParcelFileDescriptor? = null
    private var core: CoreController? = null
    private var worker: Thread? = null
    private var watchdog: Thread? = null
    private val stopping = AtomicBoolean(false)
    /** Ротация маршрутов не должна идти в два потока сразу. */
    private val reconnecting = AtomicBoolean(false)

    /** Сеть VPN: трафик, привязанный к ней, идёт через туннель, а мимо приложения. */
    private var vpnNetwork: Network? = null
    private var routes: List<String> = emptyList()
    private var currentRoute: String = ""
    @Volatile private var sameRestarts = 0
    @Volatile private var lastDelay = 0L
    /** Поколение watchdog: новый поток инкрементирует счётчик, старый сам засыпает. */
    @Volatile private var watchdogGen = 0
    /** Последний удачный конфиг и маршрут — откат, если сервер временно недоступен. */
    @Volatile private var lastGoodCfg: String? = null
    @Volatile private var lastGoodRoute: String = ""
    /** Туннель поднят и через него реально идёт трафик (проверка через сеть VPN). */
    @Volatile private var tunnelOk = false

    private val cm: ConnectivityManager
        get() = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val netCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(net: Network) { vpnNetwork = net }
        override fun onLost(net: Network) { if (vpnNetwork === net) vpnNetwork = null }
    }

    /** Обычная (не-VPN) сеть: если она пропала и вернулась — туннель надо чинить. */
    private var defaultNetUp = true

    private val defaultNetCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(net: Network) {
            defaultNetUp = true
            // Сеть вернулась: если туннель при этом мёртв — перезапускаем.
            if (!stopping.get() && core?.isRunning == true && !tunnelOk) {
                runCatching { restartSame(currentRoute) }
            }
        }
        override fun onLost(net: Network) { defaultNetUp = false }
    }

    override fun onCreate() {
        super.onCreate()
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { th, ex ->
            runCatching {
                getSharedPreferences("zd_diag", Context.MODE_PRIVATE).edit()
                    .putString("last_error", "Сбой (" + th.name + "): " + (ex.javaClass.simpleName) + " " + (ex.message ?: "") +
                        " @ " + (ex.stackTrace.firstOrNull()?.toString() ?: ""))
                    .putLong("last_error_at", System.currentTimeMillis()).commit()
            }
            prev?.uncaughtException(th, ex)
        }
        createChannel()
        // Подписываемся на сеть VPN: только по ней можно честно проверить туннель.
        runCatching {
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                .build()
            cm.registerNetworkCallback(req, netCallback)
        }
        runCatching {
            val dreq = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .build()
            cm.registerNetworkCallback(dreq, defaultNetCallback)
        }
    }

    private fun createChannel() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CH) == null) nm.createNotificationChannel(NotificationChannel(CH, "VPN", NotificationManager.IMPORTANCE_LOW))
    }
    private fun notification(text: String): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CH).setContentTitle("Защищённый доступ").setContentText(text)
            .setSmallIcon(android.R.drawable.ic_lock_lock).setOngoing(true).setContentIntent(pi).build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { shutdown(null); return START_NOT_STICKY }
        startForeground(NOTIF_ID, notification("Подключение…"))
        if (worker?.isAlive == true || core != null) return START_STICKY
        val cfg = intent?.getStringExtra("config")
            ?: ConfigStore.load(this)?.toString()
            ?: lastGoodCfg
            ?: run { shutdown("Нет конфигурации"); return START_NOT_STICKY }
        val server = intent.getStringExtra("server") ?: "server"
        routes = (intent.getStringExtra("routes") ?: "").split("|").filter { it.isNotBlank() }
        currentRoute = server
        stopping.set(false)
        launch(cfg, server)
        return START_STICKY
    }

    /** Создаёт туннель, стартует ядро и проверяет реальный выход в интернет. */
    private fun launch(cfg: String, server: String) {
        worker = Thread({
            val callback = object : CoreCallbackHandler {
                override fun startup(): Long = 0L
                override fun shutdown(): Long = 0L
                override fun onEmitStatus(code: Long, message: String?): Long {
                    if (!message.isNullOrBlank()) Log.i("ZD-Xray", "[$code] $message")
                    return 0L
                }
            }
            try {
                VpnServiceHolder.set(VpnServiceHolder.State.Connecting)
                Libv2ray.initCoreEnv(filesDir.absolutePath, "")
                val t = buildTun()
                if (t == null) { shutdown("Не удалось создать VPN-туннель"); return@Thread }
                tun = t
                val c = Libv2ray.newCoreController(callback)
                core = c
                parseServer(cfg)
                c.startLoop(cfg, t.fd)
                if (!c.isRunning) throw IllegalStateException("VPN-ядро не запустилось")
                // Ждём, пока ядро поднимет туннель, и проверяем связь именно через него.
                if (!awaitTunnel()) {
                    // Маршрут не даёт трафик: переходим на следующий, не выключая VPN.
                    Log.w("ZD-Xray", "туннель не поднялся на маршруте $server, переключаюсь")
                    saveError("Маршрут $server не отвечает")
                    if (sameRestarts < 1) { sameRestarts++; restartSame(server) } else { sameRestarts = 0; rotate(server) }
                    return@Thread
                }
                lastGoodCfg = cfg; lastGoodRoute = server
                VpnServiceHolder.set(VpnServiceHolder.State.Connected(server))
                Log.i("ZD-Xray", "туннель жив, задержка ${lastDelay} мс")
                (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                    .notify(NOTIF_ID, notification("Подключено: $server"))
                startWatchdog(server)
            } catch (t: Throwable) {
                if (stopping.get()) { shutdown(null); return@Thread }
                val msg = t.message ?: t.javaClass.simpleName
                Log.w("ZD-Xray", "connect failed: $msg")
                saveError(msg)
                shutdown(msg)
            }
        }, "zd-xray")
        worker!!.start()
    }

    private fun buildTun(): ParcelFileDescriptor? = try {
        // SplitTunnel решает, какие приложения идут мимо VPN; наш пакет всегда исключён.
        val b = Builder().setSession("Защищённый доступ").setMtu(1280)
            .addAddress("10.10.0.2", 30).addRoute("0.0.0.0", 0)
            .addAddress("fd00:1:fd00:1::2", 126).addRoute("::", 0)
            .addDnsServer("1.1.1.1").addDnsServer("2606:4700:4700::1111")
        SplitTunnel.apply(this, b)
        b.establish()
    } catch (t: Throwable) { null }

    /**
     * Проверка живости туннеля: запрос идёт через сеть VPN, поэтому проверяется
     * именно туннель, а не прямой интернет устройства.
     */
    /** Адрес сервера текущего маршрута (из конфига), чтобы проверять его напрямую. */
    @Volatile private var serverHost: String = ""
    @Volatile private var serverPort: Int = 443

    private fun parseServer(cfg: String) {
        runCatching {
            val o = org.json.JSONObject(cfg).getJSONArray("outbounds").getJSONObject(0)
            val vn = o.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
            serverHost = vn.getString("address"); serverPort = vn.optInt("port", 443)
        }
    }

    /**
     * Проверка живости: ядро работает и сервер принимает TCP-соединение.
     * Сокет защищён protect(), поэтому идёт мимо туннеля, напрямую к серверу.
     * Никаких вызовов внутрь Go-ядра — они могли ронять приложение.
     */
    private fun probeTunnel(): Boolean {
        if (core?.isRunning != true) return false
        if (serverHost.isEmpty()) return true
        // Слой 1: сервер принимает TCP (сокет защищён protect() — идёт мимо туннеля).
        var nodeAlive = false
        repeat(2) {
            try {
                java.net.Socket().use { s ->
                    protect(s)
                    val t0 = System.currentTimeMillis()
                    s.connect(java.net.InetSocketAddress(serverHost, serverPort), 5000)
                    lastDelay = System.currentTimeMillis() - t0
                    nodeAlive = true
                    break
                }
            } catch (t: Throwable) {
                Log.w("ZD-Xray", "probe $serverHost:$serverPort: ${t.message}")
            }
        }
        if (!nodeAlive) return false
        // Слой 2: через сам туннель должен проходить реальный HTTP-запрос.
        // Без него «живая нода + мёртвое ядро» считались бы исправными.
        return probeThroughTunnel()
    }

    /** HTTP-запрос, привязанный к сети VPN: проверяет туннель, а не интернет устройства. */
    private fun probeThroughTunnel(): Boolean {
        val net = vpnNetwork
        if (net == null) { tunnelOk = false; return false }
        for (url in PROBE_URLS) {
            try {
                val conn = net.openConnection(java.net.URL(url), java.net.Proxy.NO_PROXY) as HttpURLConnection
                conn.connectTimeout = 6000
                conn.readTimeout = 8000
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("Connection", "close")
                val code = conn.responseCode
                conn.disconnect()
                if (code in 200..399) { tunnelOk = true; return true }
            } catch (t: Throwable) {
                Log.w("ZD-Xray", "tunnel probe $url: ${t.message}")
            }
        }
        tunnelOk = false
        return false
    }

    /** Ждёт до 30 секунд, пока туннель начнёт отвечать. */
    private fun awaitTunnel(): Boolean {
        repeat(4) {
            if (stopping.get()) return false
            if (probeTunnel()) return true
            try { Thread.sleep(3000L) } catch (e: InterruptedException) { return false }
        }
        return false
    }

    /**
     * Watchdog: пока VPN включён, проверяем туннель раз в 30 секунд.
     * Сбой засчитывается, только если ядро не ответило ни по одному адресу.
     * 4 сбоя подряд (~2 минуты без связи) — сначала перезапуск на ТОМ ЖЕ маршруте,
     * и только если он снова не ожил — переход на следующий маршрут.
     */
    private fun startWatchdog(server: String) {
        watchdog?.interrupt()
        val gen = ++watchdogGen
        watchdog = Thread({
            var fails = 0
            while (!stopping.get()) {
                if (gen != watchdogGen) return@Thread   // поток заменён новым
                try { Thread.sleep(20000L) } catch (e: InterruptedException) { return@Thread }
                if (stopping.get()) return@Thread
                if (gen != watchdogGen) return@Thread
                if (VpnServiceHolder.state() !is VpnServiceHolder.State.Connected) continue
                if (core?.isRunning != true) {
                    Log.w("ZD-Xray", "ядро остановилось, перезапускаю маршрут $server")
                    runCatching { restartSame(server) }.onFailure { saveError("restart: " + (it.message ?: it.javaClass.simpleName)) }
                    return@Thread
                }
                if (probeTunnel()) { fails = 0; continue }
                fails++
                Log.w("ZD-Xray", "туннель не отвечает, попытка $fails")
                if (fails >= 2) {
                    // Две неудачи подряд — восстанавливаемся сами, без участия пользователя.
                    try {
                        if (sameRestarts < 1) { sameRestarts++; restartSame(server) }
                        else { sameRestarts = 0; rotate(server) }
                    } catch (t: Throwable) { saveError("watchdog: " + (t.message ?: t.javaClass.simpleName)) }
                    return@Thread
                }
            }
        }, "zd-watchdog")
        watchdog!!.start()
    }

    /** Перезапуск ядра на том же маршруте со свежим конфигом. */
    private fun restartSame(server: String) {
        if (!reconnecting.compareAndSet(false, true)) return
        try {
            runCatching { core?.stopLoop() }; core = null
            runCatching { tun?.close() }; tun = null
            tunnelOk = false
            VpnServiceHolder.set(VpnServiceHolder.State.Connecting)
            // Свежий конфиг с сервера; если сеть недоступна — откатываемся на последний рабочий.
            val err = ConfigStore.fetchAndSave(this, server)
            var cfg = ConfigStore.load(this)?.toString()
            if (err != null || cfg == null) {
                Log.w("ZD-Xray", "конфиг не обновился ($err), откат на прошлый рабочий")
                cfg = lastGoodCfg
                if (cfg == null) {
                    saveError("Нет связи с сервером: " + (err ?: "конфиг недоступен"))
                    VpnServiceHolder.set(VpnServiceHolder.State.Disconnected("Нет связи с сервером"))
                    return
                }
            }
            launch(cfg, server)
        } catch (t: Throwable) {
            // Исключение из сети не должно убивать поток: восстанавливаемся на прошлом конфиге.
            saveError("restart: " + (t.message ?: t.javaClass.simpleName))
            val cfg = lastGoodCfg
            if (cfg != null) runCatching { launch(cfg, server) }
            else VpnServiceHolder.set(VpnServiceHolder.State.Disconnected("Ошибка переподключения"))
        } finally { reconnecting.set(false) }
    }

    /** Переход на следующий маршрут по кругу с перезапуском ядра. */
    private fun rotate(server: String) {
        if (!reconnecting.compareAndSet(false, true)) return
        try { rotateInner(server) } finally { reconnecting.set(false) }
    }

    private fun rotateInner(server: String) {
        val next = nextRoute() ?: return
        Log.i("ZD-Xray", "переключаюсь на маршрут $next")
        runCatching { core?.stopLoop() }; core = null
        runCatching { tun?.close() }; tun = null
        tunnelOk = false
        VpnServiceHolder.set(VpnServiceHolder.State.Connecting)
        val err = try { ConfigStore.fetchAndSave(this, next) } catch (t: Throwable) { (t.message ?: "ошибка сети") }
        val cfg = ConfigStore.load(this)?.toString()
        if (err != null || cfg == null) {
            Log.w("ZD-Xray", "не удалось получить конфиг $next: $err")
            // возвращаемся на прежний рабочий конфиг и маршрут, VPN остаётся живым
            val fallback = lastGoodCfg
            if (fallback != null) {
                currentRoute = lastGoodRoute.ifBlank { server }
                launch(fallback, currentRoute)
            } else {
                saveError("Нет связи с сервером: " + (err ?: "конфиг недоступен"))
                VpnServiceHolder.set(VpnServiceHolder.State.Disconnected("Нет связи с сервером"))
            }
            return
        }
        currentRoute = next
        sameRestarts = 0
        launch(cfg, next)
    }

    private fun nextRoute(): String? {
        if (routes.isEmpty()) return null
        val i = routes.indexOf(currentRoute)
        return routes[(i + 1 + routes.size) % routes.size]
    }

    @Synchronized private fun shutdown(error: String?) {
        if (!stopping.compareAndSet(false, true) && error == null) return
        watchdog?.interrupt(); watchdog = null
        runCatching { core?.stopLoop() }; core = null
        runCatching { tun?.close() }; tun = null
        saveError(error)
        VpnServiceHolder.set(VpnServiceHolder.State.Disconnected(error))
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }; stopSelf()
    }
    override fun onRevoke() { shutdown("Разрешение VPN отозвано"); super.onRevoke() }
    override fun onDestroy() { shutdown(null); super.onDestroy() }
    private fun saveError(message: String?) {
        getSharedPreferences("zd_diag", Context.MODE_PRIVATE).edit()
            .putString("last_error", message).putLong("last_error_at", System.currentTimeMillis()).apply()
    }
    companion object {
        val PROBE_URLS = listOf("https://www.gstatic.com/generate_204", "https://cp.cloudflare.com/generate_204", "https://www.google.com/generate_204")
        const val CH="zd_vpn"; const val NOTIF_ID=42; const val ACTION_STOP="com.zdostup.app.STOP_VPN" }
}
