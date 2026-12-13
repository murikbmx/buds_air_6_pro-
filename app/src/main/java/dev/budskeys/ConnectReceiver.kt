package dev.budskeys

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.app.Notification
import kotlin.concurrent.thread

/** При подключении наушников показывает уведомление с зарядом (и предупреждение при низком). */
class ConnectReceiver : BroadcastReceiver() {

    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != BluetoothDevice.ACTION_ACL_CONNECTED) return
        val dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
        if (!(dev.name ?: "").contains("Buds Air6", true)) return
        val prefs = context.getSharedPreferences("buds", Context.MODE_PRIVATE)
        if (!prefs.getBoolean(PREF_ENABLED, true)) return
        if (Buds.appOpen) return // приложение открыто и само показывает заряд
        val pending = goAsync()
        thread {
            try {
                Thread.sleep(4000) // дать наушникам установить профили
                var bat: Buds.Battery? = null
                Buds.session(context) { s ->
                    bat = s.battery()
                    s.noise()?.let { prefs.edit().putInt(NoiseTileService.PREF_LAST, it).apply() }
                }
                bat?.let { notify(context, it) }
            } catch (_: Exception) {
            } finally {
                pending.finish()
            }
        }
    }

    private fun notify(context: Context, b: Buds.Battery) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Заряд наушников", NotificationManager.IMPORTANCE_LOW))
        val low = (b.min() ?: 100) <= 20
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val n = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle(if (low) "Наушники скоро разрядятся" else "Наушники подключены")
            .setContentText(b.text())
            .setContentIntent(open)
            .setAutoCancel(true)
            .setTimeoutAfter(if (low) 0 else 15000)
            .build()
        nm.notify(1, n)
    }

    companion object {
        const val PREF_ENABLED = "battery_notify"
        const val CHANNEL = "battery"
    }
}
