package dev.budskeys

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import java.io.InputStream

/** Короткая синхронная сессия с наушниками для фоновых задач (плитка, звонки, уведомление). */
object Buds {
    /** Окно приложения держит свой канал к наушникам: второе подключение на тот же канал обрывает его. */
    @Volatile var appOpen = false

    // Режимы шумоподавления (как в realme Link): 1 выкл, 2 прозрачность,
    // шумодав — одним из уровней: 4 умеренный, 16 средний, 8 глубокий, 32 умный.
    const val NOISE_OFF = 1
    const val NOISE_TRANSPARENT = 2
    const val NOISE_ANC = 8
    val ANC_LEVELS = listOf(4 to "Лёгкий", 16 to "Средний", 8 to "Максимум", 32 to "Умный")
    val NOISE_CYCLE = listOf(NOISE_ANC, NOISE_OFF, NOISE_TRANSPARENT)
    /** Ответ на включение шумодава, когда надеты не оба наушника. */
    const val ERR_NOT_WORN = 0x0e
    /** Последний выбранный уровень шумодава. */
    const val PREF_ANC_LEVEL = "anc_level"

    fun isAnc(mode: Int) = ANC_LEVELS.any { it.first == mode }
    fun ancLevel(context: Context) =
        context.getSharedPreferences("buds", Context.MODE_PRIVATE).getInt(PREF_ANC_LEVEL, NOISE_ANC)

    fun noiseName(mode: Int) = when {
        isAnc(mode) -> "Шумодав"; mode == NOISE_TRANSPARENT -> "Прозрачность"; mode == NOISE_OFF -> "Выкл"; else -> "?"
    }

    data class Battery(val left: Int?, val right: Int?, val case: Int?, val charging: Set<Int>) {
        fun text(): String {
            fun f(v: Int?, id: Int) = if (v == null || v == 0 && id == 3) "—" else "$v%" + if (id in charging) "⚡" else ""
            return "Л ${f(left, 1)} · П ${f(right, 2)} · Кейс ${f(case, 3)}"
        }
        fun min(): Int? = listOfNotNull(left, right).filter { it > 0 }.minOrNull()
    }

    fun parseBattery(p: ByteArray): Battery? {
        if (p.size < 2) return null
        val vals = mutableMapOf<Int, Int>(); val ch = mutableSetOf<Int>()
        for (i in 0 until (p[1].toInt() and 0xff)) {
            val o = 2 + i * 2
            if (o + 1 >= p.size) break
            val id = p[o].toInt() and 0xff
            val raw = p[o + 1].toInt() and 0xff
            vals[id] = raw and 0x7f
            if (raw and 0x80 != 0) ch += id
        }
        return Battery(vals[1], vals[2], vals[3], ch)
    }

    class Session(private val sock: BluetoothSocket) {
        private val input: InputStream = sock.inputStream
        private var seq = 0x80

        fun request(cmd: Int, type: Int, payload: ByteArray = ByteArray(0)): ByteArray? {
            val s = seq; seq = if (seq >= 0xfe) 0x80 else seq + 1
            val f = byteArrayOf(
                0xaa.toByte(), (7 + payload.size).toByte(), 0, 0, cmd.toByte(), type.toByte(), s.toByte(),
                payload.size.toByte(), 0,
            ) + payload
            sock.outputStream.apply { write(f); flush() }
            val end = System.currentTimeMillis() + 2000
            val buf = java.io.ByteArrayOutputStream()
            while (System.currentTimeMillis() < end) {
                if (input.available() == 0) { Thread.sleep(10); continue }
                val b = input.read()
                if (buf.size() == 0 && b != 0xaa) continue
                buf.write(b)
                val a = buf.toByteArray()
                if (a.size >= 2 && a.size == 2 + (a[1].toInt() and 0xff)) {
                    buf.reset()
                    if (a.size >= 9 && a[4] == f[4] && a[6] == f[6] && a[5].toInt() and 0x80 != 0) {
                        return a.copyOfRange(9, a.size)
                    }
                }
            }
            return null
        }

        fun hello() = request(0x00, 0x01)
        fun noise(): Int? = request(0x0c, 0x01, byteArrayOf(1, 1))?.let { if (it.size >= 4) it[3].toInt() and 0xff else null }
        fun setNoise(mode: Int) = request(0x04, 0x04, byteArrayOf(1, 1, mode.toByte()))
        fun battery(): Battery? = request(0x06, 0x01)?.let { parseBattery(it) }
    }

    @SuppressLint("MissingPermission")
    fun session(context: Context, block: (Session) -> Unit): Boolean {
        val adapter = context.getSystemService(BluetoothManager::class.java).adapter ?: return false
        val dev = adapter.bondedDevices.firstOrNull { (it.name ?: "").contains("Buds Air6", true) } ?: return false
        val m = dev.javaClass.getMethod("createInsecureRfcommSocket", Int::class.javaPrimitiveType)
        for (attempt in 1..3) {
            val sock = m.invoke(dev, 12) as BluetoothSocket
            try {
                sock.connect()
                val s = Session(sock)
                s.hello()
                block(s)
                return true
            } catch (e: Exception) {
                if (attempt == 3) return false
                Thread.sleep(800)
            } finally {
                try { sock.close() } catch (_: Exception) {}
            }
        }
        return false
    }
}
