package dev.budskeys

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

/**
 * Увеличивает шаг громкости, когда её меняют наушники: одно удержание = N ступеней.
 * Специальные возможности нужны, чтобы отличить кнопки громкости телефона (их не трогаем).
 */
class VolumeStepService : AccessibilityService() {

    private lateinit var am: AudioManager
    private var lastKey = 0L
    private var lastChange = 0L
    private var ignoreUntil = 0L

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1) != AudioManager.STREAM_MUSIC) return
            val now = SystemClock.uptimeMillis()
            val v = i.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1)
            val prev = i.getIntExtra("android.media.EXTRA_PREV_VOLUME_STREAM_VALUE", -1)
            val sinceLast = now - lastChange
            lastChange = now
            if (now < ignoreUntil) return                 // это наша собственная правка
            if (now - lastKey < 1500) return               // кнопки телефона
            if (sinceLast < 400) return                    // ползунок на экране даёт серию изменений
            val step = getSharedPreferences("buds", MODE_PRIVATE).getInt(PREF_STEP, 1)
            if (step <= 1 || v < 0 || prev < 0) return
            val d = v - prev
            if (d != 1 && d != -1) return
            if (!btOutput()) return
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val target = (v + d * (step - 1)).coerceIn(0, max)
            if (target == v) return
            ignoreUntil = now + 500
            am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        }
    }

    private fun btOutput() = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
    }

    override fun onServiceConnected() {
        am = getSystemService(AudioManager::class.java)
        registerReceiver(receiver, IntentFilter("android.media.VOLUME_CHANGED_ACTION"), RECEIVER_EXPORTED)
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            lastKey = SystemClock.uptimeMillis()
        }
        return false
    }

    override fun onDestroy() {
        try { unregisterReceiver(receiver) } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    companion object { const val PREF_STEP = "volume_step" }
}
