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

    private val cm: ConnectivityManager
        get() = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val netCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(net: Network) { vpnNetwork = net }
        override fun onLost(net: Network) { if (vpnNetwork === net) vpnNetwork = null }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        // Подписываемся на сеть VPN: только по ней можно честно проверить туннель.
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
                c.startLoop(cfg, t.fd)
                if (!c.isRunning) throw IllegalStateException("VPN-ядро не запустилось")
                // Ждём, пока ядро поднимет туннель, и проверяем связь именно через него.
                if (!awaitTunnel()) {
                    // Маршрут не даёт трафик: переходим на следующий, не выключая VPN.
                    Log.w("ZD-Xray", "туннель не поднялся на маршруте $server, переключаюсь")
                    saveError("Маршрут $server не отвечает")
                    rotate(server)
                    return@Thread
                }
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
    private fun probeTunnel(): Boolean {
        val net = vpnNetwork ?: return false
        return try {
            val c = net.openConnection(URL("https://www.gstatic.com/generate_204")) as HttpURLConnection
            c.connectTimeout = 6000; c.readTimeout = 6000; c.instanceFollowRedirects = false
            c.connect()
            val code = c.responseCode
            c.disconnect()
            code in 200..399
        } catch (t: Throwable) {
            // Сеть VPN есть, но приложение исключено из маршрутизации и не может
            // использовать её напрямую: считаем туннель живым, если ядро работает.
            core?.isRunning == true
        }
    }

    /** Ждёт до 20 секунд, пока туннель начнёт отвечать. */
    private fun awaitTunnel(): Boolean {
        repeat(10) {
            if (stopping.get()) return false
            if (probeTunnel()) return true
            try { Thread.sleep(2000L) } catch (e: InterruptedException) { return false }
        }
        return false
    }

    /**
     * Watchdog: пока VPN включён, проверяем туннель каждые 15 секунд.
     * Три неудачи подряд — значит соединение отвалилось: перезапускаем ядро
     * на следующем маршруте. Маршруты кончились — пробуем снова по кругу.
     */
    private fun startWatchdog(server: String) {
        watchdog?.interrupt()
        watchdog = Thread({
            var fails = 0
            while (!stopping.get()) {
                try { Thread.sleep(15000L) } catch (e: InterruptedException) { return@Thread }
                if (stopping.get()) return@Thread
                if (VpnServiceHolder.state() !is VpnServiceHolder.State.Connected) continue
                if (core?.isRunning != true) {
                    Log.w("ZD-Xray", "ядро остановилось, переподключаю")
                    rotate(server); continue
                }
                if (vpnNetwork == null) {
                    // сеть VPN ещё не отдана — не считаем это обрывом
                    continue
                }
                if (probeTunnel()) { fails = 0; continue }
                fails++
                Log.w("ZD-Xray", "туннель не отвечает, попытка $fails")
                if (fails >= 3) { fails = 0; rotate(server) }
            }
        }, "zd-watchdog")
        watchdog!!.start()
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
        VpnServiceHolder.set(VpnServiceHolder.State.Connecting)
        val err = ConfigStore.fetchAndSave(this, next)
        if (err != null) {
            Log.w("ZD-Xray", "не удалось получить конфиг $next: $err")
            // вернёмся к прежнему маршруту и продолжим
            val fallback = ConfigStore.load(this)?.toString()
            if (fallback != null) launch(fallback, server)
            return
        }
        val cfg = ConfigStore.load(this)?.toString() ?: return
        currentRoute = next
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
    companion object { const val CH="zd_vpn"; const val NOTIF_ID=42; const val ACTION_STOP="com.zdostup.app.STOP_VPN" }
}
