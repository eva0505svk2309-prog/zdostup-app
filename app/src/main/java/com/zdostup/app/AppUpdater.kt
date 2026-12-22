package com.zdostup.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Проверка обновлений клиента и установка новой версии прямо из приложения.
 * Сервер отдаёт текущую версию на /api/app-version.
 */
object AppUpdater {

    private const val CHANNEL = "app_update"

    data class Release(
        val versionCode: Int,
        val versionName: String,
        val url: String,
        val notes: String,
        val mandatory: Boolean
    )

    /** Текущая версия установленного клиента. */
    fun currentVersionCode(ctx: Context): Int =
        try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionCode
        } catch (e: Exception) {
            0
        }

    fun currentVersionName(ctx: Context): String =
        try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "—"
        } catch (e: Exception) {
            "—"
        }

    /** Спрашивает сервер о последней версии. null — сервер недоступен или ответа нет. */
    fun check(ctx: Context): Release? {
        return try {
            val conn = URL("${ConfigStore.apiBase}/api/app-version?pkg=${ctx.packageName}&vc=${currentVersionCode(ctx)}").openConnection() as HttpURLConnection
            conn.connectTimeout = 20000
            conn.readTimeout = 30000
            conn.setRequestProperty("Accept", "application/json")
            conn.connect()
            if (conn.responseCode != 200) return null
            val obj = JSONObject(conn.inputStream.bufferedReader().readText())
            if (!obj.optBoolean("ok", false)) return null
            Release(
                versionCode = obj.optInt("version_code", 0),
                versionName = obj.optString("version_name", ""),
                url = obj.optString("url", ""),
                notes = obj.optString("notes", ""),
                mandatory = obj.optBoolean("mandatory", false)
            )
        } catch (e: Exception) {
            null
        }
    }

    /** Нужно ли обновление: сервер отдаёт версию новее установленной. */
    fun isUpdateAvailable(ctx: Context, r: Release): Boolean =
        r.versionCode > currentVersionCode(ctx)

    /**
     * Скачивает APK во внутренний кэш приложения.
     * Возвращает файл или null при ошибке; текст ошибки — в lastError.
     */
    var lastError: String = ""


    /** Запасные адреса APK: если основной не отвечает — берём следующий. */
    private val FALLBACK_SOURCES = listOf(
        "https://vpn.domstareishin.ru/api/apk",
        "https://vpn-bot-production-8de0ead2.up.railway.app/api/apk"
    )
    /** Скачивает файл с докачкой: при обрыве продолжаем с последнего полученного байта. */
    private fun fetchOnce(url: String, out: File, onProgress: ((Int) -> Unit)?): Boolean {
        val have = if (out.exists()) out.length() else 0L
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 30000
        conn.readTimeout = 60000
        conn.setRequestProperty("Accept", "application/vnd.android.package-archive")
        if (have > 0) conn.setRequestProperty("Range", "bytes=$have-")
        conn.connect()
        val code = conn.responseCode
        if (code != 200 && code != 206) {
            conn.disconnect()
            throw Exception("Сервер не отдал файл (код $code)")
        }
        val append = code == 206 && have > 0
        val total = conn.contentLength + (if (append) have else 0L)
        var got = if (append) have else 0L
        conn.inputStream.use { inp ->
            out.outputStream().use { os ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    os.write(buf, 0, n)
                    got += n
                    if (total > 0) onProgress?.invoke(((got * 100) / total).toInt())
                }
            }
        }
        conn.disconnect()
        if (total > 0 && got < total) throw Exception("Файл докачался не полностью")
        return true
    }

    fun download(ctx: Context, url: String, onProgress: ((Int) -> Unit)? = null): File? {
        lastError = ""
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        val out = File(dir, "zashishchenny-dostup.apk")
        val sources = listOf(url) + FALLBACK_SOURCES
        for (src in sources) {
            repeat(4) { attempt ->
                try {
                    fetchOnce(src, out, onProgress)
                    return out
                } catch (e: Exception) {
                    lastError = "Не удалось скачать: " + (e.message ?: "нет связи")
                }
            }
        }
        out.delete()
        return null
    }

    /** Запускает системный установщик на скачанный APK. */
    /** Android 8+: разрешено ли нам ставить APK. Если нет — открываем экран разрешения. */
    fun ensureInstallAllowed(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        if (ctx.packageManager.canRequestPackageInstalls()) return true
        try {
            ctx.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + ctx.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) { }
        lastError = "Разрешите установку из этого приложения и нажмите «Обновить» ещё раз"
        return false
    }

    fun install(ctx: Context, apk: File): Boolean {
        if (!ensureInstallAllowed(ctx)) return false
        return try {
            val uri: Uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", apk)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
            true
        } catch (e: Exception) {
            lastError = "Не удалось открыть установщик: " + (e.message ?: "")
            false
        }
    }

    /** Уведомление «вышла новая версия». */
    fun notifyUpdate(ctx: Context, versionName: String) {
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(CHANNEL, "Обновления клиента", NotificationManager.IMPORTANCE_DEFAULT)
                nm.createNotificationChannel(ch)
            }
            val open = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
            val pi = PendingIntent.getActivity(
                ctx, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("Вышла новая версия")
                .setContentText("Клиент $versionName доступен для обновления")
                .setStyle(NotificationCompat.BigTextStyle().bigText("Клиент $versionName доступен для обновления. Откройте приложение и нажмите «Обновить»."))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(1001, n)
        } catch (e: Exception) {
            // уведомление — необязательный шаг, молча пропускаем
        }
    }
}
