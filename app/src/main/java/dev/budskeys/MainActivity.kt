package dev.budskeys

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.SeekBar
import android.app.AlertDialog
import android.content.Intent
import android.provider.Settings
import android.widget.Switch
import android.widget.TextView
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Мини-замена realme Link для realme Buds Air6 Pro.
 * Протокол (RFCOMM канал 12): aa LEN 00 00 CMD TYPE SEQ PLEN_lo PLEN_hi PAYLOAD; LEN = 7 + |payload|.
 * TYPE: 01 запрос, 81 ответ, 04 установка, 84 подтверждение, 02 уведомление.
 *   06/01 заряд   → 00 n {id, %}…  (1 Л, 2 П, 3 кейс; бит 0x80 = заряжается)
 *   0c/01 01 01   → 00 01 01 режим (1 выкл, 2 прозрачность; шумодав: 4 лёгкий, 16 средний, 8 максимум, 32 умный)
 *   04/04 01 01 X → установить режим
 *   0f/01         → 00 пресет эквалайзера (0 оригинальный звук, 1 глубокие басы, 2 серенада, 3 чистые басы); 06/04 X → установить
 *   08/01 список  → 00 n {сторона, 01, жест, функция}…;  01/04 01 сторона 01 жест функция → назначить
 */
class MainActivity : Activity() {

    private val io = Executors.newSingleThreadExecutor()
    private var sock: BluetoothSocket? = null
    private var out: OutputStream? = null
    private var seq = 0x20
    private val waiters = ConcurrentHashMap<Int, LinkedBlockingQueue<ByteArray>>()

    private lateinit var status: TextView
    private lateinit var battery: TextView
    private lateinit var reconnectBtn: Button
    private lateinit var bassBar: SeekBar
    private lateinit var bassLabel: TextView
    private var bassMin = -5
    private var bassMax = 5
    private lateinit var findBtn: Button
    private var finding = false
    private lateinit var volServiceText: TextView
    private lateinit var volServiceBtn: Button
    private lateinit var content: LinearLayout
    private val noiseButtons = mutableMapOf<Int, Button>()
    private val ancButtons = mutableMapOf<Int, Button>()
    private lateinit var ancBox: LinearLayout
    private lateinit var transparentBox: LinearLayout
    private lateinit var smartText: TextView
    @Volatile private var noiseMode = -1
    @Volatile private var smartLevel = -1
    private val eqButtons = mutableMapOf<Int, Button>()
    private val customButtons = mutableMapOf<Int, Button>()
    private lateinit var customBox: LinearLayout
    @Volatile private var customEqs = listOf<CustomEq>()
    @Volatile private var eqCode = -1

    /**
     * Пользовательский эквалайзер. Запись: [активен] MIN MAX ID LEN ИМЯ(UTF-8) N {ЧАСТОТА16le УСИЛЕНИЕ}…
     * 22/01 → 00 n записей; 18/04 ОП MIN MAX ID LEN ИМЯ N полосы (ОП 1 создать (ID 0) → 00 ID, 2 изменить, 3 удалить).
     * Выбор — 06/04 ID, как у встроенных пресетов. Уведомления: 04/05 ID — текущий, 06/05 n записей — список.
     */
    data class CustomEq(val id: Int, val active: Boolean, val min: Int, val max: Int, val name: String, val bands: List<Pair<Int, Int>>)
    private val gestureSpinners = mutableMapOf<Pair<Int, Int>, Spinner>()
    private val switches = mutableMapOf<Int, Switch>()
    private var switchesUpdating = false
    private val FEATURE_WIND = 26
    private val FEATURE_PERSONAL_ANC = 12
    private val FEATURE_VOICE = 9
    // Переключатели: номер функции в протоколе → название (0d/01 чтение, 03/04 установка)
    private val features = listOf(
        24 to "Звук высокой чёткости (LDAC)", 29 to "Динамичные басы", 6 to "Игровой режим",
        4 to "Пауза при снятии наушника", 17 to "Подключение к двум устройствам",
        GoldenSoundActivity.FEATURE_GOLDEN to "Золотой профиль звука",
        FEATURE_WIND to "Подавление шума ветра", FEATURE_PERSONAL_ANC to "Персональное шумоподавление",
        FEATURE_VOICE to "Выделять голоса",
    )
    private val noiseFeatures get() = setOf(GoldenSoundActivity.FEATURE_GOLDEN, FEATURE_WIND, FEATURE_PERSONAL_ANC, FEATURE_VOICE)
    private val FEATURE_LDAC = 24
    private val current = ConcurrentHashMap<Pair<Int, Int>, Int>()

    private val accent = Color.parseColor("#FFC107")
    private val card = Color.parseColor("#1E1E1E")

    // Функции жестов: код протокола → название
    private val funcs = listOf(
        0x00 to "Нет", 0x01 to "Пауза / играть", 0x06 to "Следующий трек", 0x05 to "Предыдущий трек",
        0x0b to "Громче", 0x0c to "Тише", 0x08 to "Шумоподавление", 0x04 to "Голосовой ассистент",
        0x11 to "Игровой режим",
    )
    private val gestures = listOf(1 to "Одно касание", 2 to "Двойное касание", 3 to "Тройное касание", 4 to "Удержание")
    private val noiseModes = listOf(Buds.NOISE_ANC to "Шумоподавление", Buds.NOISE_OFF to "Выкл", Buds.NOISE_TRANSPARENT to "Прозрачность")
    /** Звуковые эффекты — названия, коды и порядок как в realme Link. */
    private val eqPresets = listOf(2 to "Серенада", 0 to "Оригинальный звук", 3 to "Чистые басы", 1 to "Глубокие басы")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Buds.appOpen = true
        window.statusBarColor = Color.BLACK
        val scroll = ScrollView(this).apply { setBackgroundColor(Color.BLACK); fitsSystemWindows = true }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(16), dp(16), dp(24)) }
        scroll.addView(root)

        root.addView(text("realme Buds Air6 Pro", 22f, bold = true).apply { gravity = Gravity.CENTER_HORIZONTAL })
        root.addView(android.widget.ImageView(this).apply {
            setImageResource(R.drawable.buds)
            layoutParams = LinearLayout.LayoutParams(-1, dp(150)).apply { topMargin = dp(8) }
        })
        battery = text("", 18f, bold = true).apply { gravity = Gravity.CENTER_HORIZONTAL }
        root.addView(battery)
        status = text("Подключение…", 13f, color = Color.GRAY).apply { gravity = Gravity.CENTER_HORIZONTAL }
        root.addView(status)
        reconnectBtn = Button(this).apply {
            text = "⟳  Переподключить"; isAllCaps = false; textSize = 14f
            setTextColor(accent)
            minHeight = 0; minimumHeight = 0
            setPadding(dp(20), 0, dp(20), 0)
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT); setStroke(dp(1), accent); cornerRadius = dp(20).toFloat()
            }
            stateListAnimator = null
            layoutParams = LinearLayout.LayoutParams(-2, dp(40)).apply {
                gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(6)
            }
            setOnClickListener { reconnect() }
        }
        root.addView(reconnectBtn)

        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        root.addView(content)

        // Шумоподавление (содержимое добавляется ниже, когда готовы переключатели)
        val noiseBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        noiseBody.addView(segmented(noiseModes, noiseButtons) { setNoise(if (it == Buds.NOISE_ANC) Buds.ancLevel(this) else it) })
        // «Шумоподавление» длиннее остальных: даём ему больше места
        for ((code, w) in listOf(Buds.NOISE_ANC to 1.45f, Buds.NOISE_OFF to 0.7f, Buds.NOISE_TRANSPARENT to 1.25f)) {
            (noiseButtons[code]?.layoutParams as? LinearLayout.LayoutParams)?.weight = w
        }
        content.addView(section("Шумоподавление", noiseBody))

        // Эквалайзер
        val eqRows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        eqRows.addView(segmented(eqPresets.take(2), eqButtons) { setEq(it) })
        eqRows.addView(segmented(eqPresets.drop(2), eqButtons) { setEq(it) })
        eqRows.addView(text("Настраиваемый", 13f, color = Color.GRAY).apply { setPadding(0, dp(10), 0, dp(2)) })
        customBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        eqRows.addView(customBox)
        eqRows.addView(pill("+  Новый эквалайзер") { editCustomEq(null) })
        content.addView(section("Эквалайзер", eqRows))

        // Переключатели
        val sw = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun featureSwitch(id: Int, name: String) = Switch(this).apply {
                text = name; textSize = 15f; setTextColor(Color.WHITE)
                setPadding(0, dp(8), 0, dp(8))
                setOnCheckedChangeListener { _, on -> if (!switchesUpdating) onSwitch(id, on) }
            }.also { switches[id] = it }
        for ((id, name) in features) if (id !in noiseFeatures) sw.addView(featureSwitch(id, name))

        ancBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        ancBox.addView(text("Сила шумоподавления", 13f, color = Color.LTGRAY).apply { setPadding(0, dp(8), 0, 0) })
        ancBox.addView(segmented(Buds.ANC_LEVELS, ancButtons) { setNoise(it) })
        smartText = text("", 13f, color = accent).apply { visibility = View.GONE }
        ancBox.addView(smartText)
        ancBox.addView(text("Лёгкий — для тихих мест, средний — для улиц и магазинов, максимум — для самолётов и поездов, " +
            "умный — подстраивается под окружение сам.", 12f, color = Color.GRAY))
        ancBox.addView(featureSwitch(FEATURE_WIND, "Подавление шума ветра"))
        ancBox.addView(featureSwitch(FEATURE_PERSONAL_ANC, "Персональное шумоподавление"))
        ancBox.addView(text("Работает, только когда надеты оба наушника.", 12f, color = Color.GRAY))
        noiseBody.addView(ancBox)
        transparentBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        transparentBox.addView(featureSwitch(FEATURE_VOICE, "Выделять голоса"))
        transparentBox.addView(text("Приглушает окружающие звуки и делает голоса разборчивее.", 12f, color = Color.GRAY))
        noiseBody.addView(transparentBox)
        bassLabel = text("Сила динамичных басов", 14f, color = Color.LTGRAY)
        bassBar = SeekBar(this).apply {
            max = 10
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(b: SeekBar?, p: Int, fromUser: Boolean) { showBass(bassMin + p) }
                override fun onStartTrackingTouch(b: SeekBar?) {}
                override fun onStopTrackingTouch(b: SeekBar?) { setBass(bassMin + progress) }
            })
        }
        sw.addView(bassLabel)
        sw.addView(bassBar)
        content.addView(section("Звук и прочее", sw))

        // Золотой профиль звука
        val golden = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        golden.addView(featureSwitch(GoldenSoundActivity.FEATURE_GOLDEN, "Включён"))
        golden.addView(text("Звук, подстроенный под ваши ушные каналы и слух. Профиль создаётся проверкой слуха " +
            "и хранится в наушниках.", 13f, color = Color.LTGRAY))
        golden.addView(pill("Пройти проверку слуха") {
            startActivity(Intent(this, GoldenSoundActivity::class.java))
        })
        content.addView(section("Золотой профиль звука", golden))

        // Шаг громкости с наушников
        val prefsV = getSharedPreferences("buds", MODE_PRIVATE)
        val vol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val stepLabel = text("", 15f)
        fun showStep(n: Int) { stepLabel.text = if (n <= 1) "Шаг: 1 ступень (как без службы)" else "Шаг: $n ступени за одно удержание" }
        val cur = prefsV.getInt(VolumeStepService.PREF_STEP, 1)
        showStep(cur)
        vol.addView(stepLabel)
        vol.addView(SeekBar(this).apply {
            max = 4; progress = cur - 1
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(b: SeekBar?, p: Int, fromUser: Boolean) {
                    showStep(p + 1); prefsV.edit().putInt(VolumeStepService.PREF_STEP, p + 1).apply()
                }
                override fun onStartTrackingTouch(b: SeekBar?) {}
                override fun onStopTrackingTouch(b: SeekBar?) {}
            })
        })
        volServiceText = text("", 13f, color = Color.LTGRAY)
        vol.addView(volServiceText)
        volServiceBtn = pill("Открыть специальные возможности") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        vol.addView(volServiceBtn)
        content.addView(section("Громкость с наушников", vol))

        // Другое
        val other = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        other.addView(Switch(this).apply {
            text = "Уведомление о заряде при подключении"; textSize = 15f; setTextColor(Color.WHITE)
            setPadding(0, dp(8), 0, dp(8))
            isChecked = prefsV.getBoolean(ConnectReceiver.PREF_ENABLED, true)
            setOnCheckedChangeListener { _, on -> prefsV.edit().putBoolean(ConnectReceiver.PREF_ENABLED, on).apply() }
        })
        findBtn = pill("🔊  Найти наушники") { toggleFind() }
        other.addView(findBtn)
        content.addView(section("Другое", other))

        // Жесты
        for ((side, sideName) in listOf(1 to "Левый наушник", 2 to "Правый наушник")) {
            val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            for ((g, gName) in gestures) rows.addView(gestureRow(side, g, gName))
            content.addView(section("Жесты · $sideName", rows))
        }
        val prefs = getSharedPreferences("buds", MODE_PRIVATE)
        val calls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        calls.addView(Switch(this).apply {
            text = "Включать шумоподавление во время звонка"; textSize = 15f; setTextColor(Color.WHITE)
            setPadding(0, dp(8), 0, dp(8))
            isChecked = prefs.getBoolean(CallReceiver.PREF_ENABLED, false) &&
                checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
            setOnCheckedChangeListener { _, on ->
                prefs.edit().putBoolean(CallReceiver.PREF_ENABLED, on).apply()
                if (on && checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(Manifest.permission.READ_PHONE_STATE), 2)
                }
            }
        })
        calls.addView(text("После звонка вернётся прежний режим. Подавление шума микрофона для собеседника " +
            "встроено в наушники и работает всегда.\n\nДвойное касание — принять / завершить вызов\n" +
            "Удержание 2 с — отклонить вызов (встроено в прошивку)", 13f, color = Color.LTGRAY))
        content.addView(section("Звонки", calls))
        content.addView(text("Закройте realme Link: два приложения не могут одновременно держать связь с наушниками.", 12f, color = Color.GRAY))

        setContentView(scroll)

        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    override fun onStart() {
        super.onStart()
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) reconnect()
    }

    // Отпускаем канал, когда приложение свёрнуто: им смогут пользоваться автоматика звонков и realme Link.
    override fun onStop() {
        super.onStop()
        io.execute { closeSocket() }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode == 2) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) reconnect()
        else setStatus("Нет разрешения на Bluetooth")
    }

    override fun onDestroy() {
        super.onDestroy()
        Buds.appOpen = false
        closeSocket()
        io.shutdownNow()
    }

    // ---------- UI helpers ----------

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
        layoutParams = LinearLayout.LayoutParams(-2, dp(40)).apply { topMargin = dp(8) }
        setOnClickListener { onClick() }
    }

    private fun section(title: String, body: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(10), dp(14), dp(12))
        background = GradientDrawable().apply { setColor(card); cornerRadius = dp(14).toFloat() }
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
        addView(text(title, 13f, bold = true, color = accent))
        addView(body)
    }

    private fun segmented(items: List<Pair<Int, String>>, store: MutableMap<Int, Button>, onPick: (Int) -> Unit) =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            for ((code, name) in items) {
                val b = Button(this@MainActivity).apply {
                    text = name; isAllCaps = false
                    maxLines = 1; isSingleLine = true
                    setPadding(dp(4), 0, dp(4), 0)
                    minHeight = 0; minimumHeight = 0
                    setAutoSizeTextTypeUniformWithConfiguration(10, 15, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
                    layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                        marginEnd = dp(4); topMargin = dp(3); bottomMargin = dp(3)
                    }
                    setOnClickListener { onPick(code) }
                }
                store[code] = b
                addView(b)
            }
        }

    private fun highlight(store: Map<Int, Button>, selected: Int?) = runOnUiThread {
        for ((code, b) in store) {
            val on = code == selected
            b.background = GradientDrawable().apply {
                setColor(if (on) accent else Color.parseColor("#333333")); cornerRadius = dp(10).toFloat()
            }
            b.setTextColor(if (on) Color.BLACK else Color.WHITE)
        }
    }

    private fun gestureRow(side: Int, g: Int, name: String) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(text(name, 15f).apply { layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
        val sp = Spinner(this@MainActivity)
        sp.adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, funcs.map { it.second })
        sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                val fn = funcs[pos].first
                if (current[side to g] != null && current[side to g] != fn) setGesture(side, g, fn)
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        gestureSpinners[side to g] = sp
        addView(sp)
    }

    private fun setStatus(s: String) = runOnUiThread { status.text = s }

    // ---------- Protocol ----------

    private fun frame(cmd: Int, type: Int, payload: ByteArray): Pair<Int, ByteArray> {
        val s = seq.also { seq = if (seq >= 0xfe) 0x20 else seq + 1 }
        val head = byteArrayOf(
            0xaa.toByte(), (7 + payload.size).toByte(), 0, 0, cmd.toByte(), type.toByte(), s.toByte(),
            (payload.size and 0xff).toByte(), (payload.size shr 8).toByte(),
        )
        return s to head + payload
    }

    /** Отправляет кадр и ждёт ответ (payload без заголовка) или null. Вызывать только из io. */
    /** replyCmd — команда ответа, если наушники отвечают не той же (на 06/04 приходит 0f/81). */
    private fun request(cmd: Int, type: Int, payload: ByteArray = ByteArray(0), replyCmd: Int = cmd): ByteArray? {
        val o = out ?: return null
        val (s, f) = frame(cmd, type, payload)
        val q = LinkedBlockingQueue<ByteArray>()
        waiters[(replyCmd shl 8) or s] = q
        return try {
            o.write(f); o.flush()
            q.poll(2, TimeUnit.SECONDS)
        } catch (e: Exception) {
            null
        } finally {
            waiters.remove((replyCmd shl 8) or s)
        }
    }

    /**
     * Кадр: aa LEN(varint) CTRL 00 [номер части] пакет. Длинные пакеты (список эквалайзеров и т. п.)
     * приходят с двухбайтной длиной или частями: младшие 2 бита CTRL — 0 целый, 1 первый, 2 средний, 3 последний.
     */
    private fun readerLoop(raw: InputStream) {
        val input = java.io.BufferedInputStream(raw)
        val multi = java.io.ByteArrayOutputStream()
        try {
            while (true) {
                val b = input.read()
                if (b < 0) break
                if (b != 0xaa) continue
                var len = 0
                var shift = 0
                while (true) {
                    val c = input.read()
                    if (c < 0) throw java.io.EOFException()
                    len = len or ((c and 0x7f) shl shift)
                    if (c and 0x80 == 0) break
                    shift += 7
                }
                if (len < 2 || len > 4096) continue
                val body = ByteArray(len)
                var got = 0
                while (got < len) {
                    val n = input.read(body, got, len - got)
                    if (n < 0) throw java.io.EOFException()
                    got += n
                }
                val part = body[0].toInt() and 3
                val pkt = when (part) {
                    0 -> body.copyOfRange(2, len)
                    else -> {
                        if (len < 3) continue
                        if (part == 1) multi.reset()
                        multi.write(body, 3, len - 3)
                        if (part != 3) continue
                        multi.toByteArray().also { multi.reset() }
                    }
                }
                handleFrame(byteArrayOf(0xaa.toByte(), 0, 0, 0) + pkt)
            }
        } catch (_: Exception) {
        }
        if (sock != null) {
            setStatus("Связь потеряна")
            runOnUiThread { reconnectBtn.visibility = View.VISIBLE; battery.text = "" }
        }
    }

    private fun handleFrame(f: ByteArray) {
        if (f.size < 9) return
        val cmd = f[4].toInt() and 0xff
        val type = f[5].toInt() and 0xff
        val s = f[6].toInt() and 0xff
        val payload = f.copyOfRange(9, f.size)
        if (type == 0x05) { // наушники сообщили об изменении эквалайзера (например, из другого приложения)
            when (cmd) {
                0x04 -> if (payload.isNotEmpty()) showEq(payload[0].toInt() and 0xff)
                0x06 -> showCustomEqs(parseCustomEqs(payload, 0))
            }
            return
        }
        if (type == 0x02) { // уведомление от наушников (04/02): первый байт — номер события
            // Разбираем сразу, без повторных запросов: на запрос режима наушники отвечают
            // ещё одним уведомлением, и запрос из уведомления зацикливается.
            if (cmd != 0x04 || payload.isEmpty()) return
            when (payload[0].toInt()) {
                0x01 -> showBattery(payload) // 01 n {id, %}…
                0x03 -> if (payload.size >= 4) when (payload[1].toInt()) {
                    0x01 -> showNoise(payload[3].toInt() and 0xff) // 03 01 01 режим
                    0x04 -> showSmartLevel(payload[3].toInt() and 0xff) // 03 04 01 уровень, выбранный «умным»
                }
            }
            return
        }
        waiters[(cmd shl 8) or s]?.offer(payload)
    }

    // ---------- Commands ----------

    private fun readBattery() {
        showBattery(request(0x06, 0x01) ?: return)
    }

    /** p: [статус или номер события] n {id, %}… */
    private fun showBattery(p: ByteArray) {
        if (p.size < 2) return
        val parts = mutableListOf<String>()
        val n = p[1].toInt() and 0xff
        for (i in 0 until n) {
            val o = 2 + i * 2
            if (o + 1 >= p.size) break
            val id = p[o].toInt() and 0xff
            val raw = p[o + 1].toInt() and 0xff
            val pct = raw and 0x7f
            val name = when (id) { 1 -> "Л"; 2 -> "П"; 3 -> "Кейс"; else -> "#$id" }
            val v = if (pct == 0 && id == 3) "—" else "$pct%" + if (raw and 0x80 != 0) " ⚡" else ""
            parts += "$name $v"
        }
        runOnUiThread { battery.text = parts.joinToString("    ") }
    }

    private fun readNoise() {
        val p = request(0x0c, 0x01, byteArrayOf(1, 1)) ?: return
        if (p.size >= 4) showNoise(p[3].toInt() and 0xff)
    }

    private fun readEq() {
        val p = request(0x0f, 0x01) ?: return
        if (p.size >= 2) showEq(p[1].toInt() and 0xff)
    }

    private fun showEq(code: Int) {
        eqCode = code
        highlight(eqButtons, code)
        highlight(customButtons, code)
    }

    private fun readCustomEqs() {
        val p = request(0x22, 0x01) ?: return
        if (p.isNotEmpty() && p[0].toInt() == 0) showCustomEqs(parseCustomEqs(p, 1))
    }

    /** p[from] = число записей, дальше записи. */
    private fun parseCustomEqs(p: ByteArray, from: Int): List<CustomEq> {
        val res = mutableListOf<CustomEq>()
        if (p.size <= from) return res
        val n = p[from].toInt() and 0xff
        var o = from + 1
        try {
            repeat(n) {
                val active = p[o].toInt() == 1
                val min = p[o + 1].toInt(); val max = p[o + 2].toInt()
                val id = p[o + 3].toInt() and 0xff
                val nl = p[o + 4].toInt() and 0xff
                val name = String(p, o + 5, nl, Charsets.UTF_8)
                o += 5 + nl
                val nb = p[o].toInt() and 0xff; o++
                val bands = (0 until nb).map {
                    val f = (p[o].toInt() and 0xff) or ((p[o + 1].toInt() and 0xff) shl 8)
                    val g = p[o + 2].toInt()
                    o += 3
                    f to g
                }
                res += CustomEq(id, active, min, max, name, bands)
            }
        } catch (_: IndexOutOfBoundsException) {
        }
        return res
    }

    private fun showCustomEqs(list: List<CustomEq>) = runOnUiThread {
        customEqs = list
        customBox.removeAllViews()
        customButtons.clear()
        for (eq in list) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val b = Button(this).apply {
                text = eq.name.ifBlank { "Без названия" }; isAllCaps = false; textSize = 15f
                maxLines = 1; isSingleLine = true
                minHeight = 0; minimumHeight = 0
                layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(4); topMargin = dp(3); bottomMargin = dp(3) }
                setOnClickListener { setEq(eq.id) }
            }
            customButtons[eq.id] = b
            row.addView(b)
            row.addView(Button(this).apply {
                text = "✎"; textSize = 18f; setTextColor(Color.WHITE)
                minHeight = 0; minimumHeight = 0; minWidth = 0; minimumWidth = 0
                background = GradientDrawable().apply { setColor(Color.parseColor("#333333")); cornerRadius = dp(10).toFloat() }
                layoutParams = LinearLayout.LayoutParams(dp(56), dp(48)).apply { topMargin = dp(3); bottomMargin = dp(3) }
                setOnClickListener { editCustomEq(eq) }
            })
            customBox.addView(row)
        }
        highlight(customButtons, eqCode)
        if (list.any { it.active }) showEq(list.first { it.active }.id)
    }

    /** Пакет 18/04: ОП MIN MAX ID LEN ИМЯ N {ЧАСТОТА16le УСИЛЕНИЕ}… */
    private fun customEqPacket(op: Int, eq: CustomEq): ByteArray {
        var name = eq.name.toByteArray(Charsets.UTF_8)
        if (name.size > 20) { // не больше 20 байт, не разрезая символ
            var cut = 20
            while (cut > 0 && (name[cut].toInt() and 0xc0) == 0x80) cut--
            name = name.copyOf(cut)
        }
        val o = java.io.ByteArrayOutputStream()
        o.write(op); o.write(eq.min and 0xff); o.write(eq.max and 0xff); o.write(eq.id)
        o.write(name.size); o.write(name)
        o.write(eq.bands.size)
        for ((f, g) in eq.bands) { o.write(f and 0xff); o.write(f shr 8); o.write(g and 0xff) }
        return o.toByteArray()
    }

    private fun sendCustomEq(op: Int, eq: CustomEq, then: (() -> Unit)? = null) = io.execute {
        val r = request(0x18, 0x04, customEqPacket(op, eq))
        if (!ok(r)) setStatus("Наушники не приняли эквалайзер")
        readEq(); readCustomEqs()
        then?.let { runOnUiThread(it) }
    }

    private val DEFAULT_BANDS = listOf(100, 170, 400, 4300, 9500, 12000)

    private fun editCustomEq(src: CustomEq?) {
        var eq = src ?: CustomEq(0, false, -6, 6, "Мой эквалайзер", DEFAULT_BANDS.map { it to 0 })
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        val name = android.widget.EditText(this).apply {
            setText(eq.name); setSingleLine()
            filters = arrayOf(android.text.InputFilter.LengthFilter(20))
        }
        box.addView(name)
        val gains = eq.bands.map { it.second }.toIntArray()
        eq.bands.forEachIndexed { i, (f, _) ->
            val label = text("", 14f, color = Color.LTGRAY)
            fun show() { label.text = (if (f >= 1000) "${f / 1000.0} кГц".replace(".0 ", " ") else "$f Гц") + ":  " + (if (gains[i] > 0) "+${gains[i]}" else "${gains[i]}") + " дБ" }
            show()
            box.addView(label)
            box.addView(SeekBar(this).apply {
                max = eq.max - eq.min; progress = gains[i] - eq.min
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(b: SeekBar?, p: Int, fromUser: Boolean) { gains[i] = eq.min + p; show() }
                    override fun onStartTrackingTouch(b: SeekBar?) {}
                    override fun onStopTrackingTouch(b: SeekBar?) {
                        // как в realme Link: изменения сохранённого эквалайзера слышны сразу
                        if (eq.id != 0) sendCustomEq(2, eq.copy(name = eq.name, bands = eq.bands.mapIndexed { k, (ff, _) -> ff to gains[k] }))
                    }
                })
            })
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle(if (src == null) "Новый эквалайзер" else "Эквалайзер")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Сохранить") { _, _ ->
                eq = eq.copy(name = name.text.toString().trim().ifEmpty { "Мой эквалайзер" },
                    bands = eq.bands.mapIndexed { k, (ff, _) -> ff to gains[k] })
                sendCustomEq(if (eq.id == 0) 1 else 2, eq)
            }
            .setNegativeButton("Отмена") { _, _ -> if (src != null) sendCustomEq(2, src) }
            .setOnCancelListener { if (src != null) sendCustomEq(2, src) }
        if (src != null) dlg.setNeutralButton("Удалить") { _, _ ->
            AlertDialog.Builder(this).setMessage("Удалить «${src.name}»?")
                .setPositiveButton("Удалить") { _, _ -> sendCustomEq(3, src) }
                .setNegativeButton("Отмена", null).show()
        }
        dlg.show()
    }

    private fun readGestures() {
        val q = byteArrayOf(0x0e, 0x01, 0x03, 0x04, 0x05, 0x06, 0x0b, 0x0c, 0x08, 0x0d, 0x11, 0x1f, 0x1a, 0x1b, 0x00)
        val p = request(0x08, 0x01, q) ?: return
        if (p.size < 2) return
        val n = p[1].toInt() and 0xff
        val values = mutableMapOf<Pair<Int, Int>, Int>()
        for (i in 0 until n) {
            val o = 2 + i * 4
            if (o + 4 > p.size) break
            values[(p[o].toInt() and 0xff) to (p[o + 2].toInt() and 0xff)] = p[o + 3].toInt() and 0xff
        }
        current.putAll(values)
        runOnUiThread {
            for ((key, sp) in gestureSpinners) {
                val fn = values[key] ?: continue
                val idx = funcs.indexOfFirst { it.first == fn }
                if (idx >= 0) sp.setSelection(idx, false)
            }
        }
    }

    private fun readFeatures() {
        val ids = features.map { it.first.toByte() }.toByteArray()
        val p = request(0x0d, 0x01, byteArrayOf(ids.size.toByte()) + ids) ?: return
        if (p.size < 2) return
        val n = p[1].toInt() and 0xff
        val st = mutableMapOf<Int, Boolean>()
        for (i in 0 until n) {
            val o = 2 + i * 2
            if (o + 1 >= p.size) break
            st[p[o].toInt() and 0xff] = p[o + 1].toInt() == 1
        }
        runOnUiThread {
            switchesUpdating = true
            for ((id, v) in switches) st[id]?.let { v.isChecked = it }
            switchesUpdating = false
        }
    }

    private fun setFeature(id: Int, on: Boolean) = io.execute {
        val r = request(0x03, 0x04, byteArrayOf(id.toByte(), if (on) 1 else 0))
        if (id == FEATURE_LDAC) return@execute restoreLink() // ответ может не успеть прийти до разрыва
        if (!ok(r)) setStatus("Не удалось переключить")
        readFeatures()
    }

    /**
     * После смены кодека (LDAC) наушники сами рвут соединение и ждут, что телефон подключится заново.
     * Android сам этого не делает, поэтому стучимся к ним: RFCOMM-подключение поднимает ACL-связь,
     * наушники в ответ восстанавливают звук; дополнительно просим подключить A2DP/гарнитуру.
     */
    @SuppressLint("MissingPermission")
    private fun restoreLink() {
        setStatus("Наушники перезапускают соединение…")
        runOnUiThread { content.visibility = View.GONE }
        closeSocket()
        val dev = findBuds() ?: return setStatus("Наушники не найдены среди сопряжённых устройств")
        Thread.sleep(3000) // дать наушникам отключиться и перезапуститься
        val until = System.currentTimeMillis() + 45_000
        while (System.currentTimeMillis() < until) {
            setStatus("Переподключение к ${dev.name}…")
            connectProfiles(dev)
            try {
                val m = dev.javaClass.getMethod("createInsecureRfcommSocket", Int::class.javaPrimitiveType)
                val c = m.invoke(dev, 12) as BluetoothSocket
                try { c.connect() } finally { try { c.close() } catch (_: Exception) {} }
                Thread.sleep(2500) // связь есть — даём наушникам поднять профили
                connectProfiles(dev)
                return reconnect()
            } catch (_: Exception) {
                Thread.sleep(2000)
            }
        }
        setStatus("Наушники не переподключились. Положите их в кейс, закройте и откройте крышку.")
    }

    /** Просит систему подключить звук и гарнитуру (скрытый API; где он закрыт — просто ничего не делает). */
    @SuppressLint("MissingPermission")
    private fun connectProfiles(dev: BluetoothDevice) {
        val adapter = getSystemService(BluetoothManager::class.java).adapter ?: return
        for (profile in intArrayOf(BluetoothProfile.A2DP, BluetoothProfile.HEADSET)) {
            val latch = CountDownLatch(1)
            var proxy: BluetoothProfile? = null
            val listener = object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(p: Int, px: BluetoothProfile) { proxy = px; latch.countDown() }
                override fun onServiceDisconnected(p: Int) {}
            }
            if (!adapter.getProfileProxy(this, listener, profile)) continue
            latch.await(2, TimeUnit.SECONDS)
            val px = proxy ?: continue
            try {
                if (px.getConnectionState(dev) == BluetoothProfile.STATE_DISCONNECTED) {
                    px.javaClass.getMethod("connect", BluetoothDevice::class.java).invoke(px, dev)
                }
            } catch (_: Throwable) {
            } finally {
                adapter.closeProfileProxy(profile, px)
            }
        }
    }

    private fun onSwitch(id: Int, on: Boolean) {
        if (id != FEATURE_LDAC) return setFeature(id, on)
        AlertDialog.Builder(this)
            .setTitle(if (on) "Включить LDAC" else "Выключить LDAC")
            .setMessage("Наушники на несколько секунд отключатся и подключатся заново.")
            .setPositiveButton("Продолжить") { _, _ -> setFeature(id, on) }
            .setNegativeButton("Отмена") { _, _ -> revertSwitch(id, on) }
            .setOnCancelListener { revertSwitch(id, on) }
            .show()
    }

    private fun revertSwitch(id: Int, on: Boolean) {
        switchesUpdating = true
        switches[id]?.isChecked = !on
        switchesUpdating = false
    }

    private fun showBass(v: Int) = runOnUiThread {
        bassLabel.text = "Сила динамичных басов: " + (if (v > 0) "+$v" else "$v")
    }

    private fun readBass() {
        val p = request(0x24, 0x01) ?: return
        if (p.size < 4) return
        bassMin = p[1].toInt(); bassMax = p[2].toInt()
        val cur = p[3].toInt()
        runOnUiThread { bassBar.max = bassMax - bassMin; bassBar.progress = cur - bassMin }
        showBass(cur)
    }

    private fun setBass(v: Int) = io.execute {
        if (!ok(request(0x1b, 0x04, byteArrayOf(bassMin.toByte(), bassMax.toByte(), v.toByte())))) {
            setStatus("Не удалось изменить басы")
        }
        readBass()
    }

    private fun toggleFind() {
        if (finding) { sendFind(false); return }
        AlertDialog.Builder(this)
            .setTitle("Найти наушники")
            .setMessage("Наушники начнут громко пищать. Сначала выньте их из ушей.")
            .setPositiveButton("Пищать") { _, _ -> sendFind(true) }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun sendFind(on: Boolean) = io.execute {
        if (ok(request(0x00, 0x04, byteArrayOf(if (on) 1 else 0)))) {
            finding = on
            runOnUiThread { findBtn.text = if (on) "⏹  Остановить звук" else "🔊  Найти наушники" }
        } else setStatus("Наушники не поддерживают поиск или не ответили")
    }

    private fun volServiceOn(): Boolean {
        val list = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return list.contains("$packageName/") && list.contains("VolumeStepService")
    }

    override fun onResume() {
        super.onResume()
        if (::volServiceText.isInitialized) {
            val on = volServiceOn()
            volServiceText.text = if (on) "Служба включена ✓  Кнопки телефона работают как обычно."
                else "Нужно включить службу «Buds: шаг громкости» в специальных возможностях."
            volServiceBtn.visibility = if (on) View.GONE else View.VISIBLE
        }
    }

    private fun ok(p: ByteArray?) = p != null && p.isNotEmpty() && p[0].toInt() == 0

    private fun setNoise(mode: Int) = io.execute {
        val r = request(0x04, 0x04, byteArrayOf(1, 1, mode.toByte()))
        if (ok(r)) {
            showNoise(mode)
            setStatus("Подключено")
        } else {
            setStatus(when {
                r?.firstOrNull()?.toInt() == Buds.ERR_NOT_WORN -> "Шумоподавление работает, только когда надеты оба наушника"
                Buds.isAnc(mode) && r != null -> "Наушники не поддерживают этот уровень шумоподавления"
                else -> "Не удалось переключить шумоподавление"
            })
            readNoise()
        }
    }

    private fun showNoise(m: Int) {
        val prefs = getSharedPreferences("buds", MODE_PRIVATE).edit().putInt(NoiseTileService.PREF_LAST, m)
        if (Buds.isAnc(m)) prefs.putInt(Buds.PREF_ANC_LEVEL, m)
        prefs.apply()
        highlight(noiseButtons, if (Buds.isAnc(m)) Buds.NOISE_ANC else m)
        highlight(ancButtons, m)
        noiseMode = m
        updateSmartText()
        runOnUiThread {
            ancBox.visibility = if (Buds.isAnc(m)) View.VISIBLE else View.GONE
            transparentBox.visibility = if (m == Buds.NOISE_TRANSPARENT) View.VISIBLE else View.GONE
        }
    }

    private fun showSmartLevel(level: Int) {
        smartLevel = level
        updateSmartText()
    }

    private fun updateSmartText() = runOnUiThread {
        val name = Buds.ANC_LEVELS.firstOrNull { it.first == smartLevel && it.first != 32 }?.second
        val show = noiseMode == 32 && name != null
        smartText.text = if (show) "Умный режим сейчас выбрал: ${name!!.lowercase()}" else ""
        smartText.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun setEq(preset: Int) = io.execute {
        if (ok(request(0x06, 0x04, byteArrayOf(preset.toByte()), replyCmd = 0x0f))) showEq(preset)
        else { setStatus("Не удалось сменить эквалайзер"); readEq() }
    }

    private fun setGesture(side: Int, g: Int, fn: Int) = io.execute {
        current[side to g] = fn
        if (!ok(request(0x01, 0x04, byteArrayOf(1, side.toByte(), 1, g.toByte(), fn.toByte())))) {
            setStatus("Не удалось назначить жест")
        }
        readGestures()
    }

    // ---------- Connection ----------

    @SuppressLint("MissingPermission")
    private fun findBuds(): BluetoothDevice? {
        val adapter = getSystemService(BluetoothManager::class.java).adapter ?: return null
        return adapter.bondedDevices.firstOrNull { (it.name ?: "").contains("Buds Air6", true) }
    }

    private fun closeSocket() {
        val s = sock
        sock = null; out = null
        try { s?.close() } catch (_: Exception) {}
    }

    @SuppressLint("MissingPermission")
    private fun reconnect() = io.execute {
        closeSocket()
        runOnUiThread { content.visibility = View.GONE; reconnectBtn.visibility = View.VISIBLE; battery.text = "" }
        val adapter = getSystemService(BluetoothManager::class.java).adapter
        if (adapter == null || !adapter.isEnabled) return@execute setStatus("Bluetooth выключен — включите его и нажмите «Переподключить»")
        val dev = findBuds() ?: return@execute setStatus("Наушники не найдены среди сопряжённых устройств")
        setStatus("Подключение к ${dev.name}…")
        try {
            val m = dev.javaClass.getMethod("createInsecureRfcommSocket", Int::class.javaPrimitiveType)
            var s: BluetoothSocket? = null
            for (attempt in 1..3) { // канал может освобождаться не сразу
                val c = m.invoke(dev, 12) as BluetoothSocket
                try { c.connect(); s = c; break } catch (e: Exception) {
                    try { c.close() } catch (_: Exception) {}
                    if (attempt == 3) throw e
                    Thread.sleep(800)
                }
            }
            val ss = s!!
            sock = ss; out = ss.outputStream
            thread(isDaemon = true) { readerLoop(ss.inputStream) }
            request(0x00, 0x01) // приветствие
            readBattery(); readNoise(); readEq(); readCustomEqs(); readFeatures(); readBass(); readGestures()
            setStatus("Подключено")
            runOnUiThread { content.visibility = View.VISIBLE; reconnectBtn.visibility = View.GONE }
        } catch (e: Exception) {
            closeSocket()
            setStatus("Не удалось подключиться.\nНаушники вне кейса? realme Link закрыт?")
        }
    }
}
