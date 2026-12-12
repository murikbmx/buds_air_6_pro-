package dev.budskeys

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager
import android.util.Log
import java.io.InputStream
import kotlin.concurrent.thread

/**
 * Во время звонка включает шумоподавление на наушниках, после звонка возвращает прежний режим.
 * PHONE_STATE — разрешённый для фоновых приложений системный broadcast.
 */
class CallReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val prefs = context.getSharedPreferences("buds", Context.MODE_PRIVATE)
        if (!prefs.getBoolean(PREF_ENABLED, false)) return
        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        val pending = goAsync()
        thread {
            try {
                when (state) {
                    TelephonyManager.EXTRA_STATE_RINGING, TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                        if (prefs.getInt(PREF_SAVED, -1) == -1) { // ещё не включали для этого звонка
                            Buds.session(context) { s ->
                                val cur = s.noise() ?: return@session
                                prefs.edit().putInt(PREF_SAVED, cur).apply()
                                if (cur != Buds.NOISE_ANC) s.setNoise(Buds.NOISE_ANC)
                            }
                        }
                    }
                    TelephonyManager.EXTRA_STATE_IDLE -> {
                        val saved = prefs.getInt(PREF_SAVED, -1)
                        if (saved != -1) {
                            prefs.edit().putInt(PREF_SAVED, -1).apply()
                            if (saved != Buds.NOISE_ANC) Buds.session(context) { it.setNoise(saved) }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w("BudsCall", "не удалось: ${e.message}")
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val PREF_ENABLED = "anc_on_calls"
        const val PREF_SAVED = "anc_saved_mode"
    }
}
