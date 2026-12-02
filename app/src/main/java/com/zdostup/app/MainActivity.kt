package com.zdostup.app

import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {
    private lateinit var btn: Button
    private lateinit var status: TextView
    private val io = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status)
        btn = findViewById(R.id.btn)
        btn.setOnClickListener { onMainButton() }
        // Токен приходит из deep link: https://<host>/app#device=<token>
        intent?.data?.getQueryParameter("device")?.let { ConfigStore.saveDevice(this, it) }
        intent?.getStringExtra("device")?.let { ConfigStore.saveDevice(this, it) }
        render(VpnServiceHolder.state())
    }

    private fun render(st: VpnServiceHolder.State) {
        when (st) {
            is VpnServiceHolder.State.Connected -> {
                btn.text = "Отключить"
                status.text = "Подключено\n" + st.server
            }
            is VpnServiceHolder.State.Connecting -> {
                btn.text = "Отключить"
                status.text = "Подключение…"
            }
            is VpnServiceHolder.State.Disconnected -> {
                btn.text = "Подключить"
                status.text = st.error ?: "Не подключено"
            }
        }
    }

    private fun onMainButton() {
        val st = VpnServiceHolder.state()
        if (st is VpnServiceHolder.State.Connected || st is VpnServiceHolder.State.Connecting) {
            stopService(Intent(this, VpnService::class.java))
            render(VpnServiceHolder.State.Disconnected())
            return
        }
        if (ConfigStore.device(this).isEmpty()) {
            render(VpnServiceHolder.State.Disconnected("Откройте ссылку подключения из бота — она привяжет приложение к вашему аккаунту"))
            return
        }
        btn.isEnabled = false
        status.text = "Проверяем доступ…"
        io.submit {
            val err = ConfigStore.fetchAndSave(this)
            runOnUiThread {
                btn.isEnabled = true
                if (err != null) {
                    render(VpnServiceHolder.State.Disconnected(err))
                    Toast.makeText(this, err, Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                val prep = VpnService.prepare(this)
                if (prep != null) {
                    try { startActivityForResult(prep, 1001) } catch (e: Exception) {
                        render(VpnServiceHolder.State.Disconnected("Не удалось запросить доступ к VPN"))
                    }
                } else {
                    startVpn()
                }
            }
        }
    }

    private fun startVpn() {
        val cfg = ConfigStore.load(this)
        if (cfg == null) { render(VpnServiceHolder.State.Disconnected("Нет конфигурации")); return }
        try {
            ContextCompat.startForegroundService(this, Intent(this, VpnService::class.java).apply {
                putExtra("config", cfg.toString())
                putExtra("server", cfg.optString("server"))
            })
            render(VpnServiceHolder.State.Connecting)
        } catch (e: Exception) {
            render(VpnServiceHolder.State.Disconnected(e.message ?: "Ошибка запуска"))
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1001) {
            if (resultCode == RESULT_OK) startVpn() else render(VpnServiceHolder.State.Disconnected("Доступ к VPN не выдан"))
        }
    }

    override fun onResume() { super.onResume(); render(VpnServiceHolder.state()) }
}
