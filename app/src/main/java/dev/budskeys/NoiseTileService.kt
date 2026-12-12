package dev.budskeys

import android.content.Context
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlin.concurrent.thread

/** Плитка в шторке: переключает шумоподавление по кругу Выкл → Шумодав → Прозрачность. */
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
                val cur = s.noise() ?: return@session
                val next = Buds.NOISE_CYCLE[(Buds.NOISE_CYCLE.indexOf(cur) + 1) % Buds.NOISE_CYCLE.size]
                val r = s.setNoise(next)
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
