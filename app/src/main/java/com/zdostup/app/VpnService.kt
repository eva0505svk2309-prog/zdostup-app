package com.zdostup.app

import android.app.*
import android.content.*
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import libv2ray.*
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

class VpnService : android.net.VpnService() {
    private var tun: ParcelFileDescriptor? = null
    private var core: CoreController? = null
    private var worker: Thread? = null
    private val stopping = AtomicBoolean(false)

    override fun onCreate() { super.onCreate(); createChannel() }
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
        stopping.set(false); VpnServiceHolder.set(VpnServiceHolder.State.Connecting)
        try {
            // Exclude this package so Xray outbound sockets do not loop back into the VPN.
            tun = Builder().setSession("Защищённый доступ").setMtu(1280)
                .addAddress("10.10.0.2", 30).addRoute("0.0.0.0", 0)
                .addAddress("fd00:1:fd00:1::2", 126).addRoute("::", 0)
                .addDnsServer("1.1.1.1").addDnsServer("2606:4700:4700::1111")
                .addDisallowedApplication(packageName)
                .establish()
            if (tun == null) { shutdown("Не удалось создать VPN-туннель"); return START_NOT_STICKY }
        } catch (t: Throwable) { shutdown(t.message ?: "Ошибка VPN-туннеля"); return START_NOT_STICKY }

        worker = Thread({
            // Колбэк создаётся до try: он нужен и при переподключении.
            val callback = object : CoreCallbackHandler {
                override fun startup(): Long = 0L
                override fun shutdown(): Long = 0L
                override fun onEmitStatus(code: Long, message: String?): Long { if (!message.isNullOrBlank()) Log.i("ZD-Xray", "[$code] $message"); return 0L }
            }
            try {
                Libv2ray.initCoreEnv(filesDir.absolutePath, "")
                core = Libv2ray.newCoreController(callback)
                // libv2ray reads the Android TUN directly; keep the owning PFD open until stop.
                core!!.startLoop(cfg, tun!!.fd)
                if (!core!!.isRunning) throw IllegalStateException("VPN-ядро не запустилось")
                // Core startup is not connectivity. Verify real HTTPS through the established VPN.
                var ok = false; var last: Throwable? = null
                repeat(6) {
                    if (stopping.get()) return@repeat
                    try {
                        val c = URL("https://www.gstatic.com/generate_204").openConnection() as HttpURLConnection
                        c.connectTimeout = 6000; c.readTimeout = 6000; c.instanceFollowRedirects = false; c.connect()
                        ok = c.responseCode in 200..399; c.disconnect()
                        if (ok) return@repeat
                    } catch (t: Throwable) { last = t }
                    Thread.sleep(1200)
                }
                if (!ok) throw IllegalStateException("VPN включён, но интернет через сервер не проходит" + (last?.message?.let { ": $it" } ?: ""))
                VpnServiceHolder.set(VpnServiceHolder.State.Connected(server))
                (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_ID, notification("Подключено: $server"))
            } catch (t: Throwable) {
                if (stopping.get()) { shutdown(null); return@Thread }
                val msg = t.message ?: t.javaClass.simpleName
                Log.w("ZD-Xray", "connect failed: $msg — reconnecting")
                // Автореконнект: сеть отвалилась или маршрут не отвечает.
                // Перезапускаем ядро на том же конфиге несколько раз подряд.
                var attempt = 0
                var fresh: String? = null
                while (!stopping.get() && attempt < 3) {
                    attempt++
                    try {
                        Thread.sleep(3000L * attempt)
                        // Старый конфиг мог устареть: клиента снесли на ноде или сменился маршрут.
                        // Забираем свежий конфиг у сервера, иначе реконнект бьётся в тот же UUID.
                        try {
                            val err = ConfigStore.fetchAndSave(applicationContext, null)
                            if (err == null) fresh = ConfigStore.load(applicationContext)?.toString()
                        } catch (e: Throwable) { Log.w("ZD-Xray", "config refresh failed: ${e.message}") }
                        runCatching { core?.stopLoop() }; core = null
                        runCatching { tun?.close() }; tun = null
                        tun = Builder().setSession("Защищённый доступ").setMtu(1280)
                            .addAddress("10.10.0.2", 30).addRoute("0.0.0.0", 0)
                            .addAddress("fd00:1:fd00:1::2", 126).addRoute("::", 0)
                            .addDnsServer("1.1.1.1").addDnsServer("2606:4700:4700::1111")
                            .addDisallowedApplication(packageName)
                            .establish()
                        if (tun == null) { Thread.sleep(3000); continue }
                        val c2 = Libv2ray.newCoreController(callback)
                        core = c2
                        val cfgToUse = fresh ?: cfg
                        c2.startLoop(cfgToUse, tun!!.fd)
                        if (c2.isRunning) {
                            VpnServiceHolder.set(VpnServiceHolder.State.Connected(server))
                            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                                .notify(NOTIF_ID, notification("Подключено: $server"))
                            return@Thread
                        }
                    } catch (t2: Throwable) { Log.w("ZD-Xray", "reconnect attempt $attempt failed: ${t2.message}") }
                }
                shutdown(msg)
            }
        }, "zd-xray")
        worker!!.start(); return START_STICKY
    }

    @Synchronized private fun shutdown(error: String?) {
        if (!stopping.compareAndSet(false, true) && error == null) return
        runCatching { core?.stopLoop() }; core = null
        runCatching { tun?.close() }; tun = null
        saveError(error)
        VpnServiceHolder.set(VpnServiceHolder.State.Disconnected(error))
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }; stopSelf()
    }
    override fun onRevoke() { shutdown("Разрешение VPN отозвано"); super.onRevoke() }
    override fun onDestroy() { shutdown(null); super.onDestroy() }
    private fun saveError(message: String?) { getSharedPreferences("zd_diag", Context.MODE_PRIVATE).edit().putString("last_error", message).putLong("last_error_at", System.currentTimeMillis()).apply() }
    companion object { const val CH="zd_vpn"; const val NOTIF_ID=42; const val ACTION_STOP="com.zdostup.app.STOP_VPN" }
}
