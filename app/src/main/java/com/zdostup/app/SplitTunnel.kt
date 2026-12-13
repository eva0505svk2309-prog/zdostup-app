package com.zdostup.app

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService

/** Раздельное туннелирование: какие приложения идут мимо VPN (или только через VPN). */
object SplitTunnel {
    const val MODE_EXCLUDE = "exclude"   // всё через VPN, кроме выбранных
    const val MODE_INCLUDE = "include"   // через VPN только выбранные
    private const val PREF = "zd_split"

    /** Российские приложения, которые не работают или ограничены при включённом VPN. */
    val RU_PRESET = linkedMapOf(
        "ru.oneme.app" to "MAX",
        "com.vkontakte.android" to "ВКонтакте",
        "com.vk.im" to "VK Мессенджер",
        "com.vk.vkvideo" to "VK Видео",
        "ru.vk.store" to "RuStore",
        "ru.mail.mailapp" to "Почта Mail",
        "ru.rostel" to "Госуслуги",
        "ru.sberbankmobile" to "СберБанк",
        "com.idamob.tinkoff.android" to "Т-Банк",
        "ru.alfabank.mobile.android" to "Альфа-Банк",
        "ru.vtb24.mobilebanking.android" to "ВТБ",
        "ru.yandex.searchplugin" to "Яндекс",
        "ru.yandex.taxi" to "Яндекс Go",
        "ru.yandex.yandexmaps" to "Яндекс Карты",
        "ru.ozon.app.android" to "Ozon",
        "com.wildberries.ru" to "Wildberries",
        "com.avito.android" to "Авито",
        "ru.kinopoisk" to "Кинопоиск"
    )

    private fun p(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
    fun mode(ctx: Context): String = p(ctx).getString("mode", MODE_EXCLUDE) ?: MODE_EXCLUDE
    fun setMode(ctx: Context, m: String) = p(ctx).edit().putString("mode", m).apply()
    fun selected(ctx: Context): Set<String> {
        val sp = p(ctx)
        if (!sp.getBoolean("init", false)) {   // первый запуск: российские приложения сразу мимо VPN
            sp.edit().putBoolean("init", true).putStringSet("apps", RU_PRESET.keys.toSet()).apply()
        }
        return sp.getStringSet("apps", emptySet())?.toSet() ?: emptySet()
    }
    fun setSelected(ctx: Context, s: Set<String>) = p(ctx).edit().putStringSet("apps", s.toSet()).apply()

    data class App(val pkg: String, val label: String)

    /** Установленные приложения с иконкой в лаунчере; сначала российские из пресета. */
    fun installed(ctx: Context): List<App> {
        val pm = ctx.packageManager
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val all = pm.queryIntentActivities(i, 0)
            .map { App(it.activityInfo.packageName, it.loadLabel(pm).toString()) }
            .filter { it.pkg != ctx.packageName }
            .distinctBy { it.pkg }
        val (ru, other) = all.partition { RU_PRESET.containsKey(it.pkg) }
        return ru.sortedBy { it.label.lowercase() } + other.sortedBy { it.label.lowercase() }
    }

    fun isInstalled(ctx: Context, pkg: String) = try { ctx.packageManager.getPackageInfo(pkg, 0); true } catch (e: PackageManager.NameNotFoundException) { false }

    /** Применяет выбор к Builder туннеля. Неустановленные пакеты пропускаются. */
    fun apply(ctx: Context, b: VpnService.Builder): VpnService.Builder {
        val apps = selected(ctx).filter { isInstalled(ctx, it) }
        // Режим «только выбранные»: идём через список исключений, а не через allow-list.
        // Так наш пакет всегда остаётся вне туннеля — иначе Xray зацикливается сам на себя.
        if (mode(ctx) == MODE_INCLUDE) {
            runCatching { b.addDisallowedApplication(ctx.packageName) }
            val sel = apps.toMutableSet()
            installed(ctx).forEach { a ->
                if (!sel.contains(a.pkg) && a.pkg != ctx.packageName) {
                    runCatching { b.addDisallowedApplication(a.pkg) }
                }
            }
        } else {
            runCatching { b.addDisallowedApplication(ctx.packageName) }
            apps.forEach { runCatching { b.addDisallowedApplication(it) } }
        }
        return b
    }

    fun summary(ctx: Context): String {
        val n = selected(ctx).count { isInstalled(ctx, it) }
        return if (mode(ctx) == MODE_INCLUDE) "Через VPN только выбранные: $n" else "Мимо VPN: $n прил."
    }
}
