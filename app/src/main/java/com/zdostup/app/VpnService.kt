package com.zdostup.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import libv2ray.Libv2ray
import libv2ray.CoreCallbackHandler
import android.util.Log
import java.io.File
import android.content.Context

/**
 * Туннель VPN: Xray-core читает пакеты напрямую из TUN (xray.tun.fd), без tun2socks.
 */
class VpnService : VpnService() {
    private var tun: ParcelFileDescriptor? = null
    private var core: libv2ray.CoreController? = null
    private var worker: Thread? = null

    override fun onCreate() { super.onCreate(); createChannel() }

    private fun createChannel() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CH) == null) {
            nm.createNotificationChannel(NotificationChannel(CH, "VPN", NotificationManager.IMPORTANCE_LOW))
        }
    }

    private fun notification(): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CH)
            .setContentTitle("Защищённый доступ")
            .setContentText("Подключено")
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, notification())
        if (worker?.isAlive == true || core != null) return START_STICKY
        if (intent == null) { stopSelf(); return START_NOT_STICKY }
        val cfg = intent.getStringExtra("config") ?: run { stopSelf(); return START_NOT_STICKY }
        val server = intent.getStringExtra("server") ?: "server"

        val builder = Builder()
            .setSession("Защищённый доступ")
            .setMtu(1500)
            .addAddress("10.0.0.2", 32)
            .addDnsServer("1.1.1.1")
            .addDnsServer("8.8.8.8")
            .addRoute("0.0.0.0", 0)
        try {
            builder.addDisallowedApplication(packageName)
        } catch (e: Exception) { }
        tun = builder.establish()
        if (tun == null) {
            saveError("Не удалось создать VPN-туннель. Проверьте, не включён ли другой VPN.")
            VpnServiceHolder.set(VpnServiceHolder.State.Disconnected("Не удалось создать VPN-туннель"))
            stopSelf(); return START_NOT_STICKY
        }

        VpnServiceHolder.set(VpnServiceHolder.State.Connecting)
        worker = Thread {
            try {
                Libv2ray.initCoreEnv(filesDir.absolutePath, "")
                val callback = object : CoreCallbackHandler {
                    override fun startup(): Long = 0L
                    override fun shutdown(): Long = 0L
                    override fun onEmitStatus(code: Long, message: String?): Long {
                        if (!message.isNullOrBlank()) Log.i("ZD-Xray", "[$code] $message")
                        return 0L
                    }
                }
                val controller = Libv2ray.newCoreController(callback)
                core = controller
                controller.startLoop(cfg, tun!!.fd)
                VpnServiceHolder.set(VpnServiceHolder.State.Connected(server))
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName ?: "Ошибка запуска VPN-ядра"
                saveError(msg)
                VpnServiceHolder.set(VpnServiceHolder.State.Disconnected(msg))
                stopSelf()
            }
        }
        worker?.start()
        return START_STICKY
    }

    override fun onDestroy() {
        try { core?.stopLoop() } catch (e: Exception) { }
        try { tun?.close() } catch (e: Exception) { }
        tun = null; core = null
        VpnServiceHolder.set(VpnServiceHolder.State.Disconnected())
        super.onDestroy()
    }

    override fun onRevoke() { try { core?.stopLoop() } catch (e: Exception) { }; stopSelf() }

    private fun saveError(message: String) {
        getSharedPreferences("zd_diag", Context.MODE_PRIVATE).edit()
            .putString("last_error", message)
            .putLong("last_error_at", System.currentTimeMillis())
            .apply()
    }

    companion object {
        const val CH = "zd_vpn"
        const val NOTIF_ID = 42
    }
}
