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
 * VPN-сервис.
 *
 * Механики:
 *  1) Авто-реконнект: watchdog постоянно проверяет туннель и перезапускает ядро
 *     либо переключается на следующий маршрут. Поток watchdog не завершается.
 *  2) Ротация маршрутов: маршруты приходят с сервера, клиент перебирает их по кругу.
 *  3) Состояние никогда не застревает в «Подключение…»: любой исход либо Connected,
 *     либо Disconnected с текстом ошибки.
 */
class VpnService : android.net.VpnService() {
    private var tun: ParcelFileDescriptor? = null
    private var core: CoreController? = null
    private var worker: Thread? = null
    private var watchdog: Thread? = null
    private val stopping = AtomicBoolean(false)
    /** Ротация и реконнект не должны идти в два потока сразу. */
    private val reconnecting = AtomicBoolean(false)
    /** Инициализация нативного ядра — один раз за жизнь процесса. */
    private val coreEnvReady = AtomicBoolean(false)

    private var vpnNetwork: Network? = null
    private var routes: List<String> = emptyList()
    private var currentRoute: String = ""
    /** Последний заведомо рабочий конфиг: запасной вариант, если сервер недоступен. */
    @Volatile private var lastGoodConfig: String? = null
    @Volatile private var lastGoodRoute: String = ""
    @Volatile private var sameRestarts = 0
    @Volatile private var lastDelay = 0L

    /** Адрес сервера текущего маршрута (из конфига), чтобы проверять его напрямую. */
    @Volatile private var serverHost: String = ""
    @Volatile private var serverPort: Int = 443

    private val cm: ConnectivityManager
        get() = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val netCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(net: Network) {
            vpnNetwork = net
            // Появилась сеть — поднимаем соединение, если оно было разорвано.
            if (!stopping.get() && VpnServiceHolder.state() !is VpnServiceHolder.State.Connected) {
                Log.i("ZD-Xray", "сеть появилась, восстанавливаю соединение")
                restartFromScratch(currentRoute.ifBlank { lastGoodRoute })
            }
        }
        override fun onLost(net: Network) {
            if (vpnNetwork === net) vpnNetwork = null
        }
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
        runCatching {
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                .build()
            cm.registerNetworkCallback(req, netCallback)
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
        val cfg = intent?.getStringExtra("config") ?: run { shutdown("Нет конфигурации"); return START_NOT_STICKY }
        val server = intent.getStringExtra("server") ?: "server"
        val r = intent.getStringExtra("routes")
        if (!r.isNullOrBlank()) routes = r.split("|").filter { it.isNotBlank() }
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
                if (!coreEnvReady.get()) {
                    Libv2ray.initCoreEnv(filesDir.absolutePath, "")
                    coreEnvReady.set(true)
                }
                val t = buildTun()
                if (t == null) { shutdown("Не удалось создать VPN-туннель"); return@Thread }
                tun = t
                val c = Libv2ray.newCoreController(callback)
                core = c
                parseServer(cfg)
                c.startLoop(cfg, t.fd)
                if (!c.isRunning) throw IllegalStateException("VPN-ядро не запустилось")
                if (!awaitTunnel()) {
                    Log.w("ZD-Xray", "туннель не поднялся на маршруте $server")
                    saveError("Маршрут $server не отвечает")
                    // Не застреваем: сразу пробуем следующий маршрут, затем выходим с ошибкой.
                    if (!rotate(server)) {
                        shutdown("Маршрут $server не отвечает")
                    }
                    return@Thread
                }
                lastGoodConfig = cfg
                lastGoodRoute = server
                sameRestarts = 0
                VpnServiceHolder.set(VpnServiceHolder.State.Connected(server))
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
        val b = Builder().setSession("Защищённый доступ").setMtu(1280)
            .addAddress("10.10.0.2", 30).addRoute("0.0.0.0", 0)
            .addAddress("fd00:1:fd00:1::2", 126).addRoute("::", 0)
            .addDnsServer("1.1.1.1").addDnsServer("2606:4700:4700::1111")
        SplitTunnel.apply(this, b)
        b.establish()
    } catch (t: Throwable) {
        Log.w("ZD-Xray", "buildTun: " + (t.message ?: t.javaClass.simpleName))
        null
    }

    private fun parseServer(cfg: String) {
        runCatching {
            val o = org.json.JSONObject(cfg).getJSONArray("outbounds").getJSONObject(0)
            val vn = o.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
            serverHost = vn.getString("address"); serverPort = vn.optInt("port", 443)
        }
    }

    /** TCP до ноды: сокет защищён protect(), идёт мимо туннеля. */
    private fun probeNode(): Boolean {
        if (serverHost.isEmpty()) return false
        repeat(3) {
            try {
                java.net.Socket().use { s ->
                    protect(s)
                    val t0 = System.currentTimeMillis()
                    s.connect(java.net.InetSocketAddress(serverHost, serverPort), 4000)
                    lastDelay = System.currentTimeMillis() - t0
                    return true
                }
            } catch (t: Throwable) {
                Log.w("ZD-Xray", "probe node $serverHost:$serverPort: ${t.message}")
            }
        }
        return false
    }

    /**
     * Реальный выход в интернет через туннель: запрос идёт по маршруту VPN.
     * Без protect() — значит, проверяется именно работа туннеля, а не прямая связь.
     */
    private fun probeThroughTunnel(): Boolean {
        for (u in PROBE_URLS) {
            try {
                val conn = URL(u).openConnection() as HttpURLConnection
                conn.connectTimeout = 6000
                conn.readTimeout = 8000
                conn.setRequestProperty("Connection", "close")
                conn.connect()
                val code = conn.responseCode
                conn.disconnect()
                // Любой HTTP-ответ значит, что туннель работает: трафик дошёл до сервера
                // и вернулся. 4xx/5xx — это ответ сайта, а не обрыв туннеля.
                if (code in 100..599) return true
            } catch (t: Throwable) {
                Log.w("ZD-Xray", "probe tunnel $u: ${t.message}")
            }
        }
        return false
    }

    /** Живость туннеля: и нода жива, и интернет через туннель идёт. */
    private fun probeTunnel(): Boolean = probeNode() && probeThroughTunnel()

    /** Ждёт до 30 секунд, пока туннель начнёт отвечать. */
    private fun awaitTunnel(): Boolean {
        repeat(10) {
            if (stopping.get()) return false
            if (probeTunnel()) return true
            try { Thread.sleep(3000L) } catch (e: InterruptedException) { return false }
        }
        return false
    }

    /**
     * Watchdog: работает всё время, пока VPN включён.
     * Проверяет туннель раз в 20 секунд. 3 неудачи подряд (~1 минута) — реконнект:
     * сначала тот же маршрут, затем следующий по кругу. Поток не завершается.
     */
    private fun startWatchdog(server: String) {
        watchdog?.interrupt()
        watchdog = Thread({
            var fails = 0
            while (!stopping.get()) {
                try { Thread.sleep(20000L) } catch (e: InterruptedException) { return@Thread }
                if (stopping.get()) return@Thread
                val st = VpnServiceHolder.state()
                if (st !is VpnServiceHolder.State.Connected) continue
                if (core?.isRunning != true) {
                    Log.w("ZD-Xray", "ядро остановилось, перезапускаю маршрут $server")
                    fails = 0
                    if (!restartSame(server)) {
                        if (!rotate(server)) shutdown("Ядро VPN остановилось")
                    }
                    continue
                }
                if (probeTunnel()) { fails = 0; continue }
                fails++
                Log.w("ZD-Xray", "туннель не отвечает, попытка $fails")
                if (fails >= 3) {
                    fails = 0
                    val ok = if (sameRestarts < 1) { sameRestarts++; restartSame(server) } else { sameRestarts = 0; rotate(server) }
                    if (!ok) {
                        // Ни один маршрут не поднялся — останавливаемся с честной ошибкой,
                        // чтобы пользователь увидел причину, а не вечное «Подключение…».
                        shutdown("Все маршруты недоступны")
                    }
                }
            }
        }, "zd-watchdog")
        watchdog!!.start()
    }

    /** Перезапуск ядра на том же маршруте. true — соединение снова поднято. */
    private fun restartSame(server: String): Boolean {
        if (!reconnecting.compareAndSet(false, true)) return false
        try {
            stopCore()
            VpnServiceHolder.set(VpnServiceHolder.State.Connecting)
            val fetched = ConfigStore.fetchAndSave(this, server)
            val cfg = ConfigStore.load(this)?.toString() ?: lastGoodConfig
            if (cfg == null) { shutdown("Нет конфигурации для переподключения"); return false }
            if (fetched != null) Log.w("ZD-Xray", "конфиг не обновился ($fetched), беру сохранённый")
            launch(cfg, server)
            return true
        } catch (t: Throwable) {
            saveError("restart: " + (t.message ?: t.javaClass.simpleName))
            val cfg = lastGoodConfig
            if (cfg == null) { shutdown("Переподключение не удалось"); return false }
            try { launch(cfg, server); return true } catch (e: Throwable) { shutdown("Переподключение не удалось"); return false }
        } finally { reconnecting.set(false) }
    }

    /** Полный перезапуск с нуля (после потери сети). */
    private fun restartFromScratch(server: String) {
        if (!reconnecting.compareAndSet(false, true)) return
        try {
            stopCore()
            VpnServiceHolder.set(VpnServiceHolder.State.Connecting)
            val target = server.ifBlank { lastGoodRoute }
            val fetched = runCatching { ConfigStore.fetchAndSave(this, target.ifBlank { null }) }.getOrNull()
            val cfg = ConfigStore.load(this)?.toString() ?: lastGoodConfig
            if (cfg == null) { shutdown("Нет конфигурации"); return }
            if (fetched != null) Log.w("ZD-Xray", "сеть появилась, конфиг не обновился ($fetched)")
            launch(cfg, target)
        } catch (t: Throwable) {
            saveError("reconnect: " + (t.message ?: t.javaClass.simpleName))
            shutdown("Не удалось восстановить соединение")
        } finally { reconnecting.set(false) }
    }

    /** Переход на следующий маршрут по кругу. true — есть куда переключиться. */
    private fun rotate(server: String): Boolean {
        if (!reconnecting.compareAndSet(false, true)) return false
        try { return rotateInner(server) } finally { reconnecting.set(false) }
    }

    private fun rotateInner(server: String): Boolean {
        val next = nextRoute() ?: return false
        Log.i("ZD-Xray", "переключаюсь на маршрут $next")
        stopCore()
        VpnServiceHolder.set(VpnServiceHolder.State.Connecting)
        val err = runCatching { ConfigStore.fetchAndSave(this, next) }.getOrElse { it.message ?: "ошибка" }
        if (err != null) {
            Log.w("ZD-Xray", "не удалось получить конфиг $next: $err")
            // Конфиг прежнего маршрута у нас есть — поднимаем его и пробуем дальше по кругу.
            val fallback = lastGoodConfig
            if (fallback != null) {
                try { launch(fallback, server); return true } catch (e: Throwable) { }
            }
            return rotateInner(next)
        }
        val cfg = ConfigStore.load(this)?.toString() ?: lastGoodConfig ?: return false
        currentRoute = next
        sameRestarts = 0
        launch(cfg, next)
        return true
    }

    private fun nextRoute(): String? {
        if (routes.isEmpty()) return null
        val i = routes.indexOf(currentRoute)
        return routes[(i + 1 + routes.size) % routes.size]
    }

    /** Аккуратная остановка ядра: без двойного освобождения нативных ресурсов. */
    private fun stopCore() {
        runCatching { core?.stopLoop() }
        core = null
        runCatching { tun?.close() }
        tun = null
        // Даём нативному ядру освободить ресурсы перед новым запуском.
        try { Thread.sleep(400L) } catch (e: InterruptedException) { }
    }

    @Synchronized private fun shutdown(error: String?) {
        if (!stopping.compareAndSet(false, true) && error == null) return
        watchdog?.interrupt(); watchdog = null
        stopCore()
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
        val PROBE_URLS = listOf("https://cp.cloudflare.com/generate_204", "https://www.gstatic.com/generate_204", "https://www.cloudflare.com/cdn-cgi/trace", "http://cp.cloudflare.com/generate_204", "https://api.ipify.org")
        const val CH="zd_vpn"; const val NOTIF_ID=42; const val ACTION_STOP="com.zdostup.app.STOP_VPN" }
}
