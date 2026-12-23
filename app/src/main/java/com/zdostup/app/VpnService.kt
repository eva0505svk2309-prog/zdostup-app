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
 *  1) Авто-реконнект: supervisor постоянно проверяет туннель и перезапускает ядро
 *     либо переключается на следующий маршрут. Поток supervisor не завершается
 *     и никогда сам не выключает VPN: любой обрыв чинится автоматически.
 *  2) Ротация маршрутов: маршруты приходят с сервера, клиент перебирает их по кругу.
 *  3) Состояние никогда не застревает в «Подключение…»: любой исход либо Connected,
 *     либо Disconnected с текстом ошибки.
 */
class VpnService : android.net.VpnService() {
    private var tun: ParcelFileDescriptor? = null
    private var core: CoreController? = null
    private var worker: Thread? = null
    private var supervisor: Thread? = null
    private val stopping = AtomicBoolean(false)
    /**
     * Переподключения не должны идти в два потока сразу.
     *
     * Раньше здесь стоял общий AtomicBoolean: restartSame() занимал его, а внутри
     * звал rotate(), который этот же флаг уже не мог взять. Из-за этого при
     * первом же обрыве ядро само выключалось с ошибкой «Все маршруты недоступны»,
     * и туннель приходилось перевключать вручную. Теперь флаг защищает только
     * одну попытку supervisor-потока, а вложенные вызовы идут свободно.
     */
    private val reconnectBusy = AtomicBoolean(false)
    /** Секрет для сериализации операций с ядром (tun/core). */
    private val coreLock = Any()
    /**
     * Поколение попытки подключения. Каждый запуск ядра получает свой номер,
     * и поток прошлой попытки не может больше менять состояние: иначе старый
     * поток, дождавшись неудачи, помечал свежее соединение как «Отключено».
     */
    @Volatile private var generation = 0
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
        // Android 14 требует, чтобы сервис, запущенный через
        // startForegroundService(), поднял уведомление в первые секунды.
        // Делаем это ПЕРВЫМ действием и в try/catch: любая мелочь не должна
        // прерывать создание сервиса до вызова startForeground.
        runCatching { createChannel() }
        promoteForeground("Подключение…")
        VpnServiceHolder.setServiceActive(true)
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { th, ex ->
            runCatching {
                getSharedPreferences("zd_diag", Context.MODE_PRIVATE).edit()
                    .putString("last_error", "Сбой (" + th.name + "): " + (ex.javaClass.simpleName) + " " + (ex.message ?: "") +
                        " @ " + (ex.stackTrace.firstOrNull()?.toString() ?: "")).commit()
            }
            prev?.uncaughtException(th, ex)
        }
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

    /**
     * Поднимает foreground-уведомление.
     *
     * На Android 14 у сервиса объявлен foregroundServiceType=specialUse,
     * и startForeground() без указания типа бросает исключение. Если
     * уведомление не поднялось, сервис всё равно считается foreground'ом —
     * иначе Android убьёт его с ForegroundServiceDidNotStartInTimeException.
     */
    private fun promoteForeground(text: String) {
        // На разных прошивках (Android 14/15, REDMAGIC) вызов startForeground
        // с типом specialUse иногда бросает исключение — тогда система считает,
        // что foreground не поднят, и убивает сервис с
        // ForegroundServiceDidNotStartInTimeException. Поэтому пробуем
        // несколько способов и обязательно пишем результат в диагностику.
        val notif = notification(text)
        val attempts = ArrayList<String>()
        var ok = false
        fun attempt(name: String, block: () -> Unit) {
            if (ok) return
            try { block(); ok = true; attempts.add(name + ": ok") }
            catch (t: Throwable) { attempts.add(name + ": " + (t.message ?: t.javaClass.simpleName)) }
        }
        // 1) тип из манифеста (specialUse) через ServiceCompat — самый совместимый путь
        attempt("compat") {
            androidx.core.app.ServiceCompat.startForeground(this, NOTIF_ID, notif, 0)
        }
        // 2) обычный вызов без типа
        attempt("plain") { startForeground(NOTIF_ID, notif) }
        // 3) явный тип specialUse
        attempt("specialUse") {
            startForeground(NOTIF_ID, notif,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        }
        if (!ok) {
            Log.w("ZD-Xray", "foreground failed: " + attempts.joinToString(" | "))
            saveError("Не удалось поднять уведомление VPN: " + attempts.joinToString(" | "))
        } else {
            Log.i("ZD-Xray", "foreground ok: " + attempts.joinToString(" | "))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android 12+ требует startForeground() в первые 5 секунд после
        // startForegroundService(), иначе сервис убивается с
        // ForegroundServiceDidNotStartInTimeException. Поэтому уведомление
        // поднимаем ДО любой обработки запроса — включая ACTION_STOP.
        promoteForeground("Подключение…")
        if (intent?.action == ACTION_STOP) { shutdown(null); return START_NOT_STICKY }
        if (worker?.isAlive == true || core != null) return START_STICKY
        val cfg = intent?.getStringExtra("config") ?: run { shutdown("Нет конфигурации"); return START_NOT_STICKY }
        val server = intent.getStringExtra("server") ?: "server"
        val r = intent.getStringExtra("routes")
        if (!r.isNullOrBlank()) routes = r.split("|").filter { it.isNotBlank() }
        currentRoute = server
        stopping.set(false)
        startSupervisor(server)
        launch(cfg, server)
        return START_STICKY
    }

    /** Создаёт туннель, стартует ядро и проверяет реальный выход в интернет. */
    private fun launch(cfg: String, server: String) {
        val gen = ++generation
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
                if (t == null) {
                    // Не выключаем VPN: supervisor повторит попытку через 15 секунд.
                    saveError("Не удалось создать VPN-туннель")
                    VpnServiceHolder.set(VpnServiceHolder.State.Disconnected("Не удалось создать VPN-туннель"))
                    return@Thread
                }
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
                    if (gen != generation) return@Thread
                    if (!rotate(server)) {
                        // Маршрутов больше нет — не выключаем VPN: supervisor
                        // повторит попытку через 15 секунд.
                        Log.w("ZD-Xray", "следующий маршрут недоступен, оставляю туннель включённым")
                        saveError("Маршруты временно недоступны, повторяю автоматически")
                    }
                    return@Thread
                }
                if (gen != generation || stopping.get()) return@Thread
                lastGoodConfig = cfg
                lastGoodRoute = server
                sameRestarts = 0
                VpnServiceHolder.set(VpnServiceHolder.State.Connected(server))
                // Успешное соединение стирает прежнюю ошибку: иначе в диагностике
                // навсегда висит «Разрешение VPN отозвано» от прошлой попытки.
                clearError()
                (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                    .notify(NOTIF_ID, notification("Подключено: $server"))
            } catch (t: Throwable) {
                if (stopping.get()) { shutdown(null); return@Thread }
                if (gen != generation) return@Thread
                val msg = t.message ?: t.javaClass.simpleName
                Log.w("ZD-Xray", "connect failed: $msg")
                saveError(msg)
                // Раньше здесь был shutdown(msg) — из-за этого любой сбой при
                // подключении окончательно выключал VPN и требовал ручного
                // перевключения. Теперь показываем ошибку и оставляем туннель
                // включённым: supervisor сам повторит попытку.
                VpnServiceHolder.set(VpnServiceHolder.State.Disconnected(msg))
                (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                    .notify(NOTIF_ID, notification("Переподключение: $server"))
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
            val network = o.optJSONObject("streamSettings")?.optString("network", "tcp") ?: "tcp"
            // Лёгкое ядро клиента умеет только vless/reality (network=raw).
            // Если сервер прислал другой транспорт, адрес ноды для проверки
            // живости не берём: иначе проба стучится не туда и маршрут
            // выглядит мёртвым, хотя трафик мог бы идти.
            // Ядро клиента знает только "tcp" (в libgojni.so есть json:"tcp",
            // а json:"raw" отсутствует), поэтому принимаем оба написания.
            if (network != "tcp" && network != "raw") {
                Log.w("ZD-Xray", "транспорт $network не поддерживается клиентом, пропускаю")
                serverHost = ""; serverPort = 0
                return@runCatching
            }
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
     * Supervisor: работает всё время, пока VPN включён.
     *
     * Две задачи:
     *  1) Пока туннель в состоянии Connected — проверять его и переподключать при обрыве.
     *  2) Если зависли в «Подключение…» — повторить попытку, а не выключать VPN.
     *
     * Ключевое отличие от прежнего watchdog: он НИКОГДА не выключает ядро сам.
     * Любая неудача заканчивается либо новым подключением, либо ожиданием
     * следующей попытки. Раньше неудачная ротация приводила к shutdown(),
     * и туннель приходилось перевключать вручную раз в час-два.
     */
    private fun startSupervisor(server: String) {
        supervisor?.interrupt()
        supervisor = Thread({
            var fails = 0
            var stuck = 0
            while (!stopping.get()) {
                try { Thread.sleep(15000L) } catch (e: InterruptedException) { return@Thread }
                if (stopping.get()) return@Thread
                val st = VpnServiceHolder.state()
                if (st is VpnServiceHolder.State.Connected) {
                    stuck = 0
                    if (core?.isRunning == true && probeTunnel()) { fails = 0; continue }
                    fails++
                    Log.w("ZD-Xray", "туннель не отвечает, неудачных проверок: $fails")
                    // Три неудачи подряд (~45 секунд) — переподключаемся.
                    if (fails < 3) continue
                    fails = 0
                    if (!reconnect(server)) {
                        Log.w("ZD-Xray", "переподключение не удалось, пробую другой маршрут")
                        if (!rotate(server)) saveError("Маршруты временно недоступны, пробую снова")
                    }
                    continue
                }
                // Не Connected: либо зависли в «Подключение…», либо ядро упало.
                stuck++
                if (stuck < 2) continue
                stuck = 0
                Log.w("ZD-Xray", "состояние $st, пробую переподключиться")
                if (!reconnect(server)) {
                    if (!rotate(server)) saveError("Маршруты временно недоступны, пробую снова")
                }
            }
        }, "zd-supervisor")
        supervisor!!.start()
    }

    /**
     * Переподключение на текущем маршруте: свежий конфиг и новый туннель.
     * Возвращает false, если подняться не удалось — VPN при этом остаётся включён.
     */
    private fun reconnect(server: String): Boolean {
        if (!reconnectBusy.compareAndSet(false, true)) return false
        try {
            return synchronized(coreLock) {
                stopCore()
                VpnServiceHolder.set(VpnServiceHolder.State.Connecting)
                val target = server.ifBlank { lastGoodRoute }
                val fetched = runCatching { ConfigStore.fetchAndSave(this, target.ifBlank { null }) }.getOrNull()
                val cfg = ConfigStore.load(this)?.toString() ?: lastGoodConfig
                if (cfg == null) { saveError("Нет конфигурации для переподключения"); return@synchronized false }
                if (fetched != null) Log.w("ZD-Xray", "конфиг не обновился ($fetched), беру сохранённый")
                launch(cfg, target)
                true
            }
        } catch (t: Throwable) {
            saveError("reconnect: " + (t.message ?: t.javaClass.simpleName))
            val cfg = lastGoodConfig
            if (cfg == null) return false
            return try { launch(cfg, server); true } catch (e: Throwable) { false }
        } finally { reconnectBusy.set(false) }
    }

    /** Полный перезапуск с нуля (после потери сети). */
    private fun restartFromScratch(server: String) {
        val cfg = lastGoodConfig
        if (cfg == null) { shutdown("Нет конфигурации"); return }
        synchronized(coreLock) {
            stopCore()
            VpnServiceHolder.set(VpnServiceHolder.State.Connecting)
            try { launch(cfg, server.ifBlank { lastGoodRoute }) }
            catch (t: Throwable) { saveError("reconnect: " + (t.message ?: t.javaClass.simpleName)) }
        }
    }

    /** Переход на следующий маршрут по кругу. true — есть куда переключиться. */
    private fun rotate(server: String): Boolean = synchronized(coreLock) { rotateLocked(server) }

    private fun rotateLocked(server: String): Boolean {
        val next = nextRoute() ?: return false
        Log.i("ZD-Xray", "переключаюсь на маршрут $next")
        return try {
            stopCore()
            VpnServiceHolder.set(VpnServiceHolder.State.Connecting)
            val err = runCatching { ConfigStore.fetchAndSave(this, next) }.getOrElse { it.message ?: "ошибка" }
            if (err != null) {
                Log.w("ZD-Xray", "не удалось получить конфиг $next: $err")
                // Конфиг прежнего маршрута у нас есть — поднимаем его.
                val fallback = lastGoodConfig
                if (fallback != null) {
                    try { launch(fallback, server); return true } catch (e: Throwable) { }
                }
                return false
            }
            val cfg = ConfigStore.load(this)?.toString() ?: lastGoodConfig ?: return false
            currentRoute = next
            sameRestarts = 0
            launch(cfg, next)
            true
        } catch (t: Throwable) {
            saveError("rotate: " + (t.message ?: t.javaClass.simpleName))
            false
        }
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
        supervisor?.interrupt(); supervisor = null
        stopCore()
        saveError(error)
        VpnServiceHolder.set(VpnServiceHolder.State.Disconnected(error))
        // Уведомление снимаем ПОСЛЕ stopSelf: иначе система считает, что
        // сервис, запущенный через startForegroundService, не поднял
        // foreground, и бьёт ForegroundServiceDidNotStartInTimeException.
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching { stopSelf() }
    }
    override fun onRevoke() { shutdown("Разрешение VPN отозвано"); super.onRevoke() }
    override fun onDestroy() { shutdown(null); VpnServiceHolder.setServiceActive(false); super.onDestroy() }
    /** Стирает сохранённую ошибку: соединение снова работает. */
    private fun clearError() {
        getSharedPreferences("zd_diag", Context.MODE_PRIVATE).edit()
            .remove("last_error").remove("last_error_at").apply()
    }

    private fun saveError(message: String?) {
        getSharedPreferences("zd_diag", Context.MODE_PRIVATE).edit()
            .putString("last_error", message).putLong("last_error_at", System.currentTimeMillis()).apply()
    }
    companion object {
        val PROBE_URLS = listOf("https://cp.cloudflare.com/generate_204", "https://www.gstatic.com/generate_204", "https://www.cloudflare.com/cdn-cgi/trace", "http://cp.cloudflare.com/generate_204", "https://api.ipify.org")
        const val CH="zd_vpn"; const val NOTIF_ID=42; const val ACTION_STOP="com.zdostup.app.STOP_VPN" }
}
