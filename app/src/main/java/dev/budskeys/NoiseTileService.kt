package dev.budskeys

import android.content.Context
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlin.concurrent.thread

/** Плитка в шторке: переключает шумоподавление по кругу Шумоподавление (последний выбранный уровень) → Выкл → Прозрачность. */
class NoiseTileService : TileService() {

    private val prefs get() = getSharedPreferences("buds", Context.MODE_PRIVATE)

    override fun onStartListening() {
        render(prefs.getInt(PREF_LAST, -1), null)
    }

    override fun onClick() {
        render(prefs.getInt(PREF_LAST, -1), "…")
        thread {
            var shown: Int? = null
            val ok = Buds.session(this) { s ->
                val raw = s.noise() ?: return@session
                val cur = if (Buds.isAnc(raw)) Buds.NOISE_ANC else raw
                fun after(m: Int) = Buds.NOISE_CYCLE[(Buds.NOISE_CYCLE.indexOf(m) + 1) % Buds.NOISE_CYCLE.size]
                fun send(m: Int) = s.setNoise(if (m == Buds.NOISE_ANC) Buds.ancLevel(this) else m)
                var next = after(cur)
                var r = send(next)
                if (next == Buds.NOISE_ANC && r?.firstOrNull()?.toInt() == Buds.ERR_NOT_WORN) {
                    // шумодав работает, только когда надеты оба наушника: идём дальше по кругу
                    next = after(next)
                    r = if (next == cur) byteArrayOf(0) else send(next)
                }
                shown = if (r != null && r.isNotEmpty() && r[0].toInt() == 0) next else cur
            }
            val mode = shown
            if (mode != null) prefs.edit().putInt(PREF_LAST, mode).apply()
            render(mode ?: prefs.getInt(PREF_LAST, -1), if (ok && mode != null) null else "нет связи")
        }
    }

    private fun render(mode: Int, sub: String?) {
        val t = qsTile ?: return
        t.label = "Шумоподавление"
        t.subtitle = sub ?: if (mode == -1) "нажмите" else Buds.noiseName(mode)
        t.state = when (mode) { -1 -> Tile.STATE_INACTIVE; Buds.NOISE_OFF -> Tile.STATE_INACTIVE; else -> Tile.STATE_ACTIVE }
        t.icon = Icon.createWithResource(this, R.drawable.ic_tile)
        t.updateTile()
    }

    companion object { const val PREF_LAST = "tile_last_mode" }
}
