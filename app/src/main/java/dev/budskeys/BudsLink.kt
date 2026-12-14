package dev.budskeys

import android.bluetooth.BluetoothSocket
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Канал к наушникам с полной разборкой кадров: длина кадра — varint, длинные пакеты
 * режутся на части (младшие 2 бита байта управления: 0 целый, 1 первый, 2 средний, 3 последний;
 * у частей после «00» идёт номер части). Нужен для данных сканирования ушного канала, которые
 * не помещаются в один короткий кадр.
 *
 * Кадр: aa LEN… CTRL 00 [FSN] пакет; пакет: CMD GROUP SEQ PLEN_lo PLEN_hi PAYLOAD.
 * Ответ приходит с GROUP | 0x80; события — пакет 04/02, первый байт payload — номер события.
 */
class BudsLink(
    private val sock: BluetoothSocket,
    private val onEvent: (ByteArray) -> Unit,
    private val onClosed: () -> Unit,
) {
    private val out = sock.outputStream
    private var seq = 0x40
    private val waiters = ConcurrentHashMap<Int, LinkedBlockingQueue<ByteArray>>()
    @Volatile private var closed = false

    init {
        val input = sock.inputStream
        thread(isDaemon = true) { readLoop(input) }
    }

    fun close() {
        closed = true
        try { sock.close() } catch (_: Exception) {}
    }

    /** Отправляет пакет и ждёт ответ (payload) или null. */
    fun request(cmd: Int, group: Int, payload: ByteArray = ByteArray(0), timeoutMs: Long = 2000): ByteArray? {
        val s = synchronized(this) { seq.also { seq = if (seq >= 0xfe) 0x40 else seq + 1 } }
        val pkt = byteArrayOf(
            cmd.toByte(), group.toByte(), s.toByte(),
            (payload.size and 0xff).toByte(), (payload.size shr 8).toByte(),
        ) + payload
        val key = key(cmd, group, s)
        val q = LinkedBlockingQueue<ByteArray>()
        waiters[key] = q
        return try {
            synchronized(out) {
                for (f in frames(pkt)) out.write(f)
                out.flush()
            }
            q.poll(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            null
        } finally {
            waiters.remove(key)
        }
    }

    private fun key(cmd: Int, group: Int, s: Int) = ((cmd and 0xff) shl 16) or ((group and 0x7f) shl 8) or (s and 0xff)

    private fun readLoop(raw: InputStream) {
        val input = BufferedInputStream(raw)
        val multi = ByteArrayOutputStream()
        try {
            while (true) {
                val b = input.read()
                if (b < 0) break
                if (b != 0xaa) continue
                var len = 0
                var shift = 0
                while (true) {
                    val c = input.read()
                    if (c < 0) throw EOFException()
                    len = len or ((c and 0x7f) shl shift)
                    if (c and 0x80 == 0) break
                    shift += 7
                }
                if (len < 2 || len > 4096) continue
                val body = ByteArray(len)
                var got = 0
                while (got < len) {
                    val n = input.read(body, got, len - got)
                    if (n < 0) throw EOFException()
                    got += n
                }
                when (body[0].toInt() and 3) {
                    0 -> handlePacket(body.copyOfRange(2, len))
                    else -> {
                        if (len < 3) continue
                        val part = body[0].toInt() and 3
                        if (part == 1) multi.reset()
                        multi.write(body, 3, len - 3)
                        if (part == 3) { handlePacket(multi.toByteArray()); multi.reset() }
                    }
                }
            }
        } catch (_: Exception) {
        }
        if (!closed) onClosed()
    }

    private fun handlePacket(p: ByteArray) {
        if (p.size < 5) return
        val cmd = p[0].toInt() and 0xff
        val group = p[1].toInt() and 0xff
        val s = p[2].toInt() and 0xff
        val payload = p.copyOfRange(5, p.size)
        if (group and 0x80 != 0) {
            waiters[key(cmd, group, s)]?.offer(payload)
        } else if (group == 0x02 && cmd == 0x04 && payload.isNotEmpty()) {
            try { onEvent(payload) } catch (_: Exception) {}
        }
    }

    companion object {
        /** Наибольший кадр, который принимают наушники по SPP (как в realme Link). */
        private const val MAX_FRAME = 512

        private fun varint(v: Int): ByteArray {
            if (v == 0) return byteArrayOf(0)
            val r = ByteArrayOutputStream()
            var x = v
            while (true) {
                val low = x and 0x7f
                x = x ushr 7
                if (x == 0) { r.write(low); break }
                r.write(low or 0x80)
            }
            return r.toByteArray()
        }

        /** Режет пакет на кадры так же, как realme Link. */
        fun frames(pkt: ByteArray): List<ByteArray> {
            val res = mutableListOf<ByteArray>()
            var left = pkt.size
            var pos = 0
            var index = 0
            while (left > 0 || index == 0) {
                val lenBytes = if (index == 0) (if (left <= 125) 1 else 2) else (if (left <= 124) 1 else 2)
                val room = MAX_FRAME - lenBytes
                val chunk: Int
                val ctrl: Int
                val fsn: Boolean
                if (index == 0 && left <= room - 3) {
                    chunk = left; ctrl = 0; fsn = false
                } else if (index == 0) {
                    chunk = room - 4; ctrl = 1; fsn = true
                } else if (left <= room - 4) {
                    chunk = left; ctrl = 3; fsn = true
                } else {
                    chunk = room - 4; ctrl = 2; fsn = true
                }
                val f = ByteArrayOutputStream()
                f.write(0xaa)
                f.write(varint(chunk + if (fsn) 3 else 2))
                f.write(ctrl)
                f.write(0)
                if (fsn) f.write(index and 0xff)
                f.write(pkt, pos, chunk)
                res += f.toByteArray()
                pos += chunk; left -= chunk; index++
                if (ctrl == 0) break
            }
            return res
        }
    }
}
