package dev.budskeys

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Обновление приложения из релизов GitHub: узнаём последний релиз, скачиваем APK
 * и отдаём системному установщику (пользователь подтверждает установку).
 */
object Updater {
    private const val API = "https://api.github.com/repos/murikbmx/buds_air_6_pro-/releases/latest"
    private const val PREF_CHECKED = "update_checked_at"
    private const val PREF_TAG = "update_tag"
    private const val PREF_URL = "update_url"
    private const val CHECK_EVERY = 12 * 60 * 60 * 1000L

    data class Release(val version: String, val apkUrl: String)

    fun currentVersion(context: Context): String =
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0"

    /** 1.0.10 > 1.0.9: сравниваем по числам. */
    fun newer(a: String, b: String): Boolean {
        val x = a.trimStart('v').split('.').map { it.toIntOrNull() ?: 0 }
        val y = b.trimStart('v').split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return false
    }

    /** Последний известный релиз новее установленной версии или null. Ходит в сеть не чаще раза в 12 ч, если не force. */
    fun check(context: Context, force: Boolean): Release? {
        val prefs = context.getSharedPreferences("buds", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (force || now - prefs.getLong(PREF_CHECKED, 0) > CHECK_EVERY) {
            val r = fetch() ?: if (force) throw java.io.IOException("нет связи с GitHub") else null
            if (r != null) {
                prefs.edit().putLong(PREF_CHECKED, now).putString(PREF_TAG, r.version).putString(PREF_URL, r.apkUrl).apply()
            }
        }
        val tag = prefs.getString(PREF_TAG, null) ?: return null
        val url = prefs.getString(PREF_URL, null) ?: return null
        return if (newer(tag, currentVersion(context))) Release(tag.trimStart('v'), url) else null
    }

    private fun fetch(): Release? = try {
        val c = URL(API).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000; c.readTimeout = 10_000
        c.setRequestProperty("Accept", "application/vnd.github+json")
        val body = c.inputStream.bufferedReader().use { it.readText() }
        val j = JSONObject(body)
        val assets = j.getJSONArray("assets")
        var url: String? = null
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            if (a.getString("name").endsWith(".apk")) { url = a.getString("browser_download_url"); break }
        }
        url?.let { Release(j.getString("tag_name"), it) }
    } catch (e: Exception) {
        android.util.Log.w("BudsUpdate", "проверка не удалась", e)
        null
    }

    /** Скачивает APK и запускает установку. progress(0..100). Вызывать не из главного потока. */
    fun install(context: Context, release: Release, progress: (Int) -> Unit) {
        var c = URL(release.apkUrl).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 30_000
        c.instanceFollowRedirects = true
        // GitHub отдаёт файл через перенаправление на другой адрес
        var hops = 0
        while (c.responseCode in 300..399 && hops++ < 5) {
            val next = c.getHeaderField("Location")
            c.disconnect()
            c = URL(URL(release.apkUrl), next).openConnection() as HttpURLConnection
            c.connectTimeout = 15_000; c.readTimeout = 30_000
        }
        if (c.responseCode != 200) throw java.io.IOException("ответ сервера ${c.responseCode}")
        val total = c.contentLengthLong
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(context.packageName)
        if (total > 0) params.setSize(total)
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            c.inputStream.use { input ->
                session.openWrite("app.apk", 0, total).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) progress((done * 100 / total).toInt())
                    }
                    session.fsync(out)
                }
            }
            val pi = PendingIntent.getBroadcast(
                context, id, Intent(context, InstallReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            session.commit(pi.intentSender)
        }
    }

    /** Результат установки: просим подтверждение у пользователя или сообщаем об ошибке. */
    class InstallReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                    context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                PackageInstaller.STATUS_SUCCESS -> {}
                else -> {
                    val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""
                    Toast.makeText(context, "Обновление не установилось. $msg", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}
