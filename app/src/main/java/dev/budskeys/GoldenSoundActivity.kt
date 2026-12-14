package dev.budskeys

import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.random.Random

/**
 * «Золотой профиль звука» (Golden Sound) — как в realme Link:
 * сканирование ушных каналов, проверка слуха (6 частот на каждое ухо), запись профиля в наушники.
 *
 *   0d/04 04 01 UID32   начать сканирование ушного канала (04 00 UID32 — остановить)
 *   событие 0e: ACT LEN16le DATA UID32 — результат сканирования
 *   0d/04 02 01         начать проверку слуха (02 00 — закончить)
 *   0e/04 03 01 УХО ЧАСТОТА dB   играть тон (ухо 1 Л / 2 П, частота 1..6, dB со знаком)
 *   0e/04 04            пауза тона
 *   0e/04 03 n {УХО ЧАСТОТА dB}… UID32 ИМЯ   записать профиль
 *   15/04 03 LEN16le DATA UID32              записать данные сканирования
 *   03/04 0b 01         включить профиль (функция 11)
 *   05/04 01            проверка прилегания; через ~5 с событие 04: {УХО 1 Л / 2 П, 1 хорошо / 0 не идеально}…
 *   событие 08 02|04 S: 5 наушник не в ухе, 6 в ухе, 8 шумно, 9 тихо, 1/3 играет звук, 2/4 нет, 7 прервано
 */
class GoldenSoundActivity : Activity() {

    companion object {
        const val FEATURE_GOLDEN = 11
        const val PREF_PROFILE = "golden_profile"
        private val DETECT = listOf(-120, -88, -55, -52, -49, -45, -41, -38, -35, -30, -25, -22, -19, -15, -11, -8, -5, -1, 3, 5, 7, 10, 13, 15, 17)
        private val RESULT = listOf(-55, -49, -41, -35, -25, -19, -11, -5, 3, 7, 13, 17)
        private const val DEFAULT_INDEX = 10
        private val TASKS = listOf(1, 2).flatMap { side -> (1..6).map { side to it } }
    }

    private val io = Executors.newSingleThreadExecutor()
    @Volatile private var link: BudsLink? = null
    @Volatile private var running = false
    @Volatile private var earScan: ByteArray? = null
    @Volatile private var scanLatch: CountDownLatch? = null
    @Volatile private var fitResult: ByteArray? = null
    @Volatile private var fitLatch: CountDownLatch? = null
    @Volatile private var fitting = false
    private var uid = 0
    private var task = 0
    private var level = DEFAULT_INDEX
    private val results = IntArray(TASKS.size)
    private var lastSend = 0L

    private val accent = Color.parseColor("#FFC107")
    private val card = Color.parseColor("#1E1E1E")

    private lateinit var title: TextView
    private lateinit var info: TextView
    private lateinit var warn: TextView
    private lateinit var testBox: LinearLayout
    private lateinit var stepText: TextView
    private lateinit var levelText: TextView
    private lateinit var slider: SeekBar
    private lateinit var prevBtn: Button
    private lateinit var nextBtn: Button
    private lateinit var mainBtn: Button
    private lateinit var fitBtn: Button
    private lateinit var fitBox: LinearLayout
    private lateinit var fitHead: TextView
    private lateinit var fitNote: TextView
    private lateinit var fitView: FitView
    private lateinit var fitAgain: Button
    private lateinit var fitClose: Button

    private var noisy = false
    private var notWorn = false
    private var audio = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.BLACK
        val scroll = ScrollView(this).apply { setBackgroundColor(Color.BLACK); fitsSystemWindows = true }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(16), dp(16), dp(24)) }
        scroll.addView(root)

        root.addView(text("Золотой профиль звука", 22f, bold = true).apply { gravity = Gravity.CENTER_HORIZONTAL })
        title = text("", 16f, bold = true, color = accent).apply { gravity = Gravity.CENTER_HORIZONTAL; setPadding(0, dp(12), 0, dp(4)) }
        root.addView(title)
        info = text("", 14f, color = Color.LTGRAY)
        root.addView(info)
        warn = text("", 14f, bold = true, color = Color.parseColor("#FF7043")).apply { visibility = View.GONE }
        root.addView(warn)

        testBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(12))
            background = GradientDrawable().apply { setColor(card); cornerRadius = dp(14).toFloat() }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
            visibility = View.GONE
        }
        stepText = text("", 15f, bold = true)
        testBox.addView(stepText)
        testBox.addView(text("Двигайте ползунок туда, где писк только-только перестаёт быть слышен.", 13f, color = Color.LTGRAY))
        slider = SeekBar(this).apply {
            max = DETECT.size - 1
            setPadding(dp(8), dp(16), dp(8), dp(8))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(b: SeekBar?, p: Int, fromUser: Boolean) {
                    showLevel(p)
                    if (!fromUser) return
                    level = p
                    val now = System.currentTimeMillis()
                    if (now - lastSend >= 350) { lastSend = now; io.execute { playTone() } }
                }
                override fun onStartTrackingTouch(b: SeekBar?) {}
                override fun onStopTrackingTouch(b: SeekBar?) {
                    level = progress
                    io.execute { pauseTone(); playTone() }
                }
            })
        }
        testBox.addView(slider)
        testBox.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(text("тише", 12f, color = Color.GRAY).apply { layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
            levelText = text("", 12f, color = Color.GRAY).apply { gravity = Gravity.CENTER; layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }
            addView(levelText)
            addView(text("громче", 12f, color = Color.GRAY).apply { gravity = Gravity.END; layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
        })
        val nav = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, 0) }
        prevBtn = pill("Назад") { onPrev() }.apply { layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(8) } }
        nextBtn = pill("Дальше") { onNext() }.apply { layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f) }
        nav.addView(prevBtn); nav.addView(nextBtn)
        testBox.addView(nav)
        root.addView(testBox)

        mainBtn = pill("Начать") { start() }.apply {
            layoutParams = LinearLayout.LayoutParams(-2, dp(44)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(16) }
        }
        root.addView(mainBtn)
        fitBtn = pill("Проверить прилегание") { startFit() }.apply {
            layoutParams = LinearLayout.LayoutParams(-2, dp(44)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(12) }
        }
        root.addView(fitBtn)

        fitBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = GradientDrawable().apply { setColor(card); cornerRadius = dp(18).toFloat() }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
            visibility = View.GONE
        }
        fitHead = text("", 20f, bold = true).apply { gravity = Gravity.CENTER_HORIZONTAL }
        fitNote = text("", 14f, color = Color.LTGRAY).apply { gravity = Gravity.CENTER_HORIZONTAL }
        fitView = FitView(this).apply { layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) } }
        fitBox.addView(fitHead); fitBox.addView(fitNote); fitBox.addView(fitView)
        val fitNav = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, 0) }
        fitClose = pill("Готово") { closeFit() }.apply { layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(8) } }
        fitAgain = pill("Повторить") { startFit() }.apply { layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f) }
        fitNav.addView(fitClose); fitNav.addView(fitAgain)
        fitBox.addView(fitNav)
        root.addView(fitBox)

        setContentView(scroll)
        showIntro()
    }

    /**
     * Остановить проверку надо здесь, а не в onStop: главный экран в своём onResume (он идёт
     * раньше нашего onStop) сразу занимает канал RFCOMM, и наше соединение рвётся — «стоп»
     * до наушников уже не доходит. Поэтому отправляем его сейчас и ждём (недолго).
     */
    override fun onPause() {
        super.onPause()
        if (running) {
            running = false
            val done = CountDownLatch(1)
            io.execute { stopDetection(); closeLink(); done.countDown() }
            done.await(1500, TimeUnit.MILLISECONDS)
            showIntro("Проверка прервана: приложение было свёрнуто. Начните заново.")
        }
    }

    override fun onStop() {
        super.onStop()
        io.execute { closeLink() }
    }

    override fun onDestroy() {
        super.onDestroy()
        io.execute { closeLink() }
        io.shutdown()
    }

    // ---------- Шаги ----------

    private fun showIntro(note: String? = null) = runOnUiThread {
        title.text = "Подготовка"
        info.text = (note?.let { "$it\n\n" } ?: "") +
            "Наушники подстроят звук под строение ваших ушных каналов и особенности слуха.\n\n" +
            "• Найдите тихое место.\n• Наденьте оба наушника плотно.\n• Остановите музыку.\n\n" +
            "Сначала наушники просканируют ушные каналы (несколько секунд), затем будет проверка слуха: " +
            "6 тонов для каждого уха. В конце профиль запишется в наушники и включится."
        testBox.visibility = View.GONE
        mainBtn.text = "Начать"; mainBtn.visibility = View.VISIBLE; mainBtn.isEnabled = true
        mainBtn.setOnClickListener { start() }
        fitBtn.visibility = View.VISIBLE; fitBtn.isEnabled = true
        fitBox.visibility = View.GONE
        warn.visibility = View.GONE
    }

    // ---------- Проверка прилегания ----------

    private fun startFit() {
        if (running || fitting) return
        fitting = true
        runOnUiThread {
            title.text = "Проверка прилегания"; info.text = ""
            mainBtn.visibility = View.GONE; fitBtn.visibility = View.GONE; warn.visibility = View.GONE
            fitBox.visibility = View.VISIBLE
            fitHead.text = "Подключение…"; fitNote.text = "Наденьте оба наушника."
            fitAgain.isEnabled = false; fitClose.isEnabled = false
            fitAgain.alpha = 0.4f; fitClose.alpha = 0.4f
            fitView.idle()
        }
        io.execute { runFit() }
    }

    private fun runFit() {
        val l = link ?: connect()?.also { link = it }
        if (l == null) return fitFail("Не удалось подключиться к наушникам. Они вне кейса? realme Link закрыт?")
        l.request(0x00, 0x01) // приветствие
        fitResult = null
        val latch = CountDownLatch(1).also { fitLatch = it }
        runOnUiThread {
            fitHead.text = "Идёт проверка"
            fitNote.text = "Сидите тихо: наушники проигрывают тестовый звук и слушают его внутренним микрофоном."
            fitView.testing()
        }
        if (!ok(l.request(0x05, 0x04, byteArrayOf(1)))) return fitFail("Наушники не начали проверку. Оба наушника в ушах?")
        latch.await(15, TimeUnit.SECONDS)
        val r = fitResult ?: return fitFail("Наушники не прислали результат.")
        val res = mutableMapOf<Int, Int>()
        var i = 1
        while (i + 1 < r.size) { res[r[i].toInt()] = r[i + 1].toInt(); i += 2 }
        val bad = listOf(1 to "левого", 2 to "правого").filter { res[it.first] == 0 }.map { it.second }
        val (head, note) = when {
            bad.isNotEmpty() -> "Поправьте наушник" to
                "Измените положение ${bad.joinToString(" и ")} наушника или поставьте амбушюры другого размера, затем проверьте ещё раз."
            res[1] == 1 && res[2] == 1 -> "Идеальное прилегание!" to "Оба наушника плотно закрывают ушной канал."
            else -> "Проверка завершена" to ""
        }
        fitting = false
        closeLink()
        runOnUiThread {
            fitHead.text = head; fitNote.text = note
            fitView.result(res[1], res[2])
            fitButtons()
        }
    }

    private fun fitFail(msg: String) {
        fitting = false
        closeLink()
        runOnUiThread {
            fitHead.text = "Не получилось"; fitNote.text = msg
            fitView.idle()
            fitButtons()
        }
    }

    private fun fitButtons() {
        fitAgain.isEnabled = true; fitClose.isEnabled = true
        fitAgain.alpha = 1f; fitClose.alpha = 1f
    }

    private fun closeFit() {
        fitBox.visibility = View.GONE
        fitView.idle()
        showIntro()
    }

    private fun start() {
        if (fitting) return
        mainBtn.visibility = View.GONE
        fitBtn.visibility = View.GONE
        running = true
        noisy = false; notWorn = false; audio = false
        task = 0; level = DEFAULT_INDEX
        io.execute { runStart() }
    }

    private fun runStart() {
        setInfo("Подключение", "Подключаюсь к наушникам…")
        val l = connect() ?: return fail("Не удалось подключиться к наушникам. Они вне кейса? realme Link закрыт?")
        link = l
        l.request(0x00, 0x01) // приветствие
        l.request(0x02, 0x02, byteArrayOf(0x08)) // подписка: состояние проверки
        l.request(0x02, 0x02, byteArrayOf(0x0e)) // подписка: результат сканирования

        uid = Random.nextInt(1, Int.MAX_VALUE)
        earScan = null
        setInfo("Сканирование ушных каналов", "Сидите тихо, наушники издают тестовый звук…")
        val latch = CountDownLatch(1).also { scanLatch = it }
        val r = l.request(0x0d, 0x04, byteArrayOf(4, 1) + int32(uid))
        if (ok(r)) latch.await(20, TimeUnit.SECONDS)
        if (!running) return
        l.request(0x0d, 0x04, byteArrayOf(4, 0) + int32(uid))
        Thread.sleep(50)
        if (!ok(l.request(0x0d, 0x04, byteArrayOf(2, 1)))) {
            return fail("Наушники не начали проверку слуха. Убедитесь, что оба наушника в ушах.")
        }
        val scanned = earScan != null
        runOnUiThread {
            info.text = if (scanned) "Сканирование завершено." else "Наушники не прислали данные сканирования — профиль будет построен только по проверке слуха."
            testBox.visibility = View.VISIBLE
        }
        showTask()
        playTone()
    }

    private fun showTask() = runOnUiThread {
        val (side, freq) = TASKS[task]
        title.text = if (side == 1) "Левое ухо" else "Правое ухо"
        stepText.text = "Тон $freq из 6 · шаг ${task + 1} из ${TASKS.size}"
        slider.progress = level
        showLevel(level)
        prevBtn.isEnabled = task > 0
        prevBtn.alpha = if (task > 0) 1f else 0.4f
        nextBtn.text = if (task == TASKS.size - 1) "Готово" else "Дальше"
    }

    private fun showLevel(i: Int) { levelText.text = "${DETECT[i]} дБ" }

    private fun onNext() {
        if (!running) return
        setButtons(false)
        val chosen = level
        io.execute {
            pauseTone()
            results[task] = snap(DETECT[chosen])
            if (task == TASKS.size - 1) return@execute finishTest()
            task++; level = DEFAULT_INDEX
            showTask()
            Thread.sleep(50)
            playTone()
            setButtons(true)
        }
    }

    private fun onPrev() {
        if (!running || task == 0) return
        setButtons(false)
        io.execute {
            pauseTone()
            task--; level = DEFAULT_INDEX
            showTask()
            Thread.sleep(50)
            playTone()
            setButtons(true)
        }
    }

    private fun setButtons(on: Boolean) = runOnUiThread { nextBtn.isEnabled = on; if (task > 0) prevBtn.isEnabled = on }

    private fun finishTest() {
        val l = link ?: return fail("Связь с наушниками потеряна.")
        runOnUiThread { testBox.visibility = View.GONE }
        setInfo("Создание профиля", "Записываю профиль в наушники…")
        stopDetection()
        Thread.sleep(500)

        val list = java.io.ByteArrayOutputStream()
        list.write(3); list.write(TASKS.size)
        TASKS.forEachIndexed { i, (side, freq) -> list.write(side); list.write(freq); list.write(results[i] and 0xff) }
        list.write(int32(uid))
        if (!ok(l.request(0x0e, 0x04, list.toByteArray(), 5000))) return fail("Наушники не приняли профиль.")

        val data = earScan ?: ByteArray(0)
        val scan = byteArrayOf(3, (data.size and 0xff).toByte(), (data.size shr 8).toByte()) + data + int32(uid)
        val scanOk = ok(l.request(0x15, 0x04, scan, 5000))

        if (!ok(l.request(0x03, 0x04, byteArrayOf(FEATURE_GOLDEN.toByte(), 1)))) return fail("Профиль записан, но включить его не удалось.")

        getSharedPreferences("buds", MODE_PRIVATE).edit().putString(PREF_PROFILE, results.joinToString(",")).apply()
        running = false
        closeLink()
        val left = results.take(6).joinToString("  ")
        val right = results.drop(6).joinToString("  ")
        runOnUiThread {
            title.text = "Готово"
            info.text = "Золотой профиль звука создан и включён.\n\n" +
                "Пороги слышимости, дБ (от низких частот к высоким):\nЛевое ухо:  $left\nПравое ухо: $right" +
                (if (!scanOk) "\n\nДанные сканирования наушники не приняли: профиль работает только по проверке слуха." else "") +
                "\n\nВключить или выключить профиль можно на главном экране."
            warn.visibility = View.GONE
            mainBtn.text = "Закрыть"; mainBtn.visibility = View.VISIBLE
            mainBtn.setOnClickListener { finish() }
            fitBtn.visibility = View.GONE
        }
    }

    private fun fail(msg: String) {
        if (running) stopDetection()
        running = false
        closeLink()
        showIntro(msg)
    }

    // ---------- Команды ----------

    private fun playTone() {
        if (!running) return
        val (side, freq) = TASKS[task]
        link?.request(0x0e, 0x04, byteArrayOf(3, 1, side.toByte(), freq.toByte(), DETECT[level].toByte()))
    }

    private fun pauseTone() { link?.request(0x0e, 0x04, byteArrayOf(4)) }

    private fun stopDetection() {
        val l = link ?: return
        l.request(0x0d, 0x04, byteArrayOf(4, 0, 0, 0, 0, 0))
        Thread.sleep(50)
        l.request(0x0d, 0x04, byteArrayOf(2, 0))
    }

    /** Ближайшее значение из тех, что наушники принимают в профиле (как в realme Link). */
    private fun snap(v: Int) = RESULT.minByOrNull { abs(it - v) } ?: v

    private fun onEvent(p: ByteArray) {
        when (p[0].toInt()) {
            0x04 -> if (fitting) { fitResult = p; fitLatch?.countDown() }
            0x0e -> if (p.size >= 4) {
                val len = (p[2].toInt() and 0xff) or ((p[3].toInt() and 0xff) shl 8)
                if (p.size >= 4 + len) { earScan = p.copyOfRange(4, 4 + len); scanLatch?.countDown() }
            }
            0x08 -> if (p.size >= 3 && (p[1].toInt() == 2 || p[1].toInt() == 4)) {
                when (p[2].toInt()) {
                    1, 3 -> audio = true
                    2, 4 -> audio = false
                    5 -> notWorn = true
                    6 -> notWorn = false
                    8 -> noisy = true
                    9 -> noisy = false
                    7 -> if (running) { io.execute { fail("Наушники прервали проверку.") }; return }
                }
                showWarn()
            }
        }
    }

    private fun showWarn() = runOnUiThread {
        val w = listOfNotNull(
            if (notWorn) "Наденьте оба наушника." else null,
            if (noisy) "Вокруг слишком шумно." else null,
            if (audio) "Остановите воспроизведение звука." else null,
        )
        warn.text = w.joinToString("\n")
        warn.visibility = if (w.isEmpty() || !running) View.GONE else View.VISIBLE
    }

    // ---------- Связь ----------

    @SuppressLint("MissingPermission")
    private fun connect(): BudsLink? {
        val adapter = getSystemService(BluetoothManager::class.java).adapter ?: return null
        if (!adapter.isEnabled) return null
        val dev = adapter.bondedDevices.firstOrNull { (it.name ?: "").contains("Buds Air6", true) } ?: return null
        val m = dev.javaClass.getMethod("createInsecureRfcommSocket", Int::class.javaPrimitiveType)
        for (attempt in 1..6) { // главный экран может ещё держать канал
            val s = m.invoke(dev, 12) as BluetoothSocket
            try {
                s.connect()
                return BudsLink(s, ::onEvent) {
                    if (running) io.execute { fail("Связь с наушниками потеряна.") }
                }
            } catch (_: Exception) {
                try { s.close() } catch (_: Exception) {}
                Thread.sleep(1000)
            }
        }
        return null
    }

    private fun closeLink() { link?.close(); link = null }

    // ---------- Вспомогательное ----------

    private fun int32(v: Int) = ByteBuffer.allocate(4).putInt(v).array()
    private fun ok(p: ByteArray?) = p != null && p.isNotEmpty() && p[0].toInt() == 0
    private fun setInfo(t: String, s: String) = runOnUiThread { title.text = t; info.text = s }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun text(s: String, size: Float, bold: Boolean = false, color: Int = Color.WHITE) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(4), 0, dp(4))
    }

    private fun pill(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; textSize = 14f
        setTextColor(accent)
        minHeight = 0; minimumHeight = 0
        setPadding(dp(20), 0, dp(20), 0)
        background = GradientDrawable().apply {
            setColor(Color.TRANSPARENT); setStroke(dp(1), accent); cornerRadius = dp(20).toFloat()
        }
        stateListAnimator = null
        setOnClickListener { onClick() }
    }
}
