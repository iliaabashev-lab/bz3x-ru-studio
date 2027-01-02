package ru.bz3x.assistant.voice

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Base64
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import ru.bz3x.assistant.Journal
import ru.bz3x.assistant.Prefs
import ru.bz3x.assistant.car.CarAction
import ru.bz3x.assistant.car.VehicleExecutor
import ru.bz3x.assistant.versionName
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/** Облако Тоя: `/v2/turn` (звук и показания машины → ответ, действия, речь) и `/v2/tts` (текст → запись речи). */
class CloudClient(private val ctx: Context) : CloudPort {
    /**
     * [heard]: что услышало облако, если оно разбирало звук само. [extra]: вместе с командами был вопрос, и [say] отвечает на
     * него. [fixed]: [say] это постоянная фраза Тоя, её запись уже есть в машине. [voiceWait]: норма голоса кончилась на столько секунд.
     */
    class Turn(
        val say: String, val actions: List<CarAction>, val speech: Speech?, val error: String = "", val heard: String = "",
        val extra: Boolean = false, val fixed: Boolean = false, val voiceWait: Int = 0,
    )
    /** Речь или код отказа; 0: нет связи. [retryS]: через сколько секунд облако разрешает спросить снова. */
    class Voice(val speech: Speech?, val code: Int, val retryS: Int = 0)
    private class Answer(val code: Int, val body: ByteArray, val voice: String, val keep: Boolean, val retryS: Int)

    private val net = Executors.newCachedThreadPool { Thread(it, "toy-net").apply { isDaemon = true } }
    @Volatile private var live: HttpURLConnection? = null
    private val cuts = AtomicInteger()          // сколько раз рвали запрос: новый номер отменяет и ещё не начатый
    @Volatile private var usedAt = NEVER        // когда соединение с облаком последний раз ответило
    /** Идёт живой запрос разговора. */
    @Volatile var busy = false
        private set
    @Volatile private var place: Pair<Long, String> = 0L to ""

    fun online(): Boolean = try {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    } catch (_: RuntimeException) {
        true
    }

    /** Отмена кнопкой: запрос рвётся сразу, даже если соединение ещё только открывается. */
    override fun abort() {
        cuts.incrementAndGet()
        val c = live ?: return
        live = null
        try { net.execute { c.disconnect() } } catch (_: RejectedExecutionException) { c.disconnect() }
    }

    private val dial = Dial(net) {
        val c = open("/v2/health")
        c.requestMethod = "GET"
        drain(c)
    }

    private fun warm() = SystemClock.elapsedRealtime() - usedAt < WARM_MS

    /** Тихий дозвон, пока водитель ещё говорит: к концу фразы адрес найден и TLS готов. */
    override fun prewarm() {
        if (Prefs.token.isNotBlank() && !warm() && online()) dial.start()
    }

    /** Сеть сменилась: прошлое соединение не в счёт. */
    fun fresh() {
        usedAt = NEVER
        prewarm()
    }

    private fun open(path: String, readMs: Int = READ_MS): HttpURLConnection {
        val c = URL(Prefs.base + path).openConnection() as HttpURLConnection
        c.connectTimeout = CONNECT_MS
        c.readTimeout = readMs
        c.instanceFollowRedirects = false // ключ не уходит на другой адрес
        c.setRequestProperty("Authorization", "Bearer " + Prefs.token)
        c.setRequestProperty("X-Toy-Client", "toy-android/" + versionName(ctx))
        c.setRequestProperty("X-Device-Id", Prefs.device)
        return c
    }

    /** Ответ читается до конца: тогда соединение остаётся в запасе для следующего вопроса. */
    private fun drain(c: HttpURLConnection): Answer {
        val code = c.responseCode
        val s = if (code < 400) c.inputStream else c.errorStream
        val body = s?.use { it.readBytes() } ?: ByteArray(0)
        usedAt = SystemClock.elapsedRealtime()
        return Answer(code, body, c.getHeaderField("X-Toy-Voice").orEmpty(), c.getHeaderField("X-Toy-Keep") == "1", c.getHeaderField("Retry-After")?.trim()?.toIntOrNull() ?: 0)
    }

    /** [cut]: номер отмены на начало разговора; null: фоновый запрос, кнопкой не рвётся. */
    private fun post(path: String, body: ByteArray, cut: Int?, readMs: Int = READ_MS): Answer {
        // Соединения нет или оно остыло: сначала дозвон, он не зависает на одной неудачной попытке.
        if (!warm()) dial.ready(DIAL_MS)
        val started = SystemClock.elapsedRealtime()
        try {
            return once(path, body, cut, readMs)
        } catch (e: IOException) {
            // Соединение из запаса умирает, пока машина спит: мгновенный обрыв повторяется один раз по новому.
            val quick = SystemClock.elapsedRealtime() - started < RETRY_IF_MS
            if (!quick || cut != null && cut != cuts.get() || e is SocketTimeoutException || e is UnknownHostException) throw e
            Journal.w("cloud", "обрыв сразу, повтор: ${e.javaClass.simpleName}")
            return once(path, body, cut, readMs)
        }
    }

    private fun once(path: String, body: ByteArray, cut: Int?, readMs: Int): Answer {
        val c = open(path, readMs)
        if (cut != null) {
            live = c
            if (cut != cuts.get()) throw IOException("отменено")
        }
        try {
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            c.outputStream.use { it.write(body) }
            return drain(c)
        } catch (e: IOException) {
            usedAt = NEVER
            c.disconnect()
            throw e
        } finally {
            if (live === c) live = null
        }
    }

    /**
     * Общий предел запроса: поиск адреса сервера тайм-аутом соединения не ограничен. Отмена кнопкой освобождает
     * разговор сразу, даже если сеть ещё висит.
     */
    private fun <T> bounded(cut: Int? = null, limitMs: Long = TOTAL_MS, body: () -> T): T {
        val f = try { net.submit(Callable { body() }) } catch (_: RejectedExecutionException) { throw IOException("служба закрыта") }
        val until = SystemClock.elapsedRealtime() + limitMs
        try {
            while (true) {
                try {
                    return f.get(POLL_MS, TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    val why = if (cut != null && cut != cuts.get()) "отменено" else if (SystemClock.elapsedRealtime() > until) "нет ответа вовремя" else continue
                    f.cancel(true)
                    throw IOException(why)
                }
            }
        } catch (e: ExecutionException) {
            throw IOException(e.cause?.let { "${it.javaClass.simpleName} ${it.message}" } ?: "ошибка сети")
        } catch (e: CancellationException) {
            throw IOException("отменено")
        }
    }

    override fun turn(pcm: FloatArray, text: String, t: VehicleExecutor.Telemetry, history: List<DialogMemory.Line>): Turn {
        val cut = cuts.get()
        if (Prefs.token.isBlank()) return Turn("", emptyList(), null, "нет ключа облака")
        if (!online()) return Turn("", emptyList(), null, NET)
        val now = Date()
        val l = location()
        val tz = TimeZone.getDefault()
        val b = JSONObject()
            .put("local_transcript", text)
            .put("audio_b64", if (pcm.size < Dsp.RATE / 5) JSONObject.NULL else Base64.encodeToString(Wav.encode(pcm), Base64.NO_WRAP))
            .put("local_iso_time", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).format(now))
            .put("tz_offset_min", tz.getOffset(now.time) / 60_000)
            .put("city", city())
            .put("default_city", Prefs.city)
            .put("speed", t.speed ?: JSONObject.NULL)
            .put("range_km", t.rangeKm ?: JSONObject.NULL)
            .put("soc", t.soc ?: JSONObject.NULL)
            .put("outside_temp", t.outside ?: JSONObject.NULL)
            .put("interior_temp", JSONObject.NULL) // датчика салона среди проверенных методов машины нет
            .put("climate_set", t.climateSet ?: JSONObject.NULL)
            .put("history", JSONArray().apply { history.forEach { put(JSONObject().put("role", it.role).put("text", it.text)) } })
            .put("budget_ms", READ_MS - MARGIN_MS) // облако обязано ответить раньше, чем телефон перестанет ждать
            .put("tts", Prefs.ttsMode != "local")
        // Координаты до сотых: для погоды хватает, точное место машины в облако не уходит.
        b.put("lat", l?.let { round(it.latitude) } ?: JSONObject.NULL)
        b.put("lon", l?.let { round(it.longitude) } ?: JSONObject.NULL)
        busy = true
        return try {
            val body = b.toString().toByteArray()
            val a = bounded(cut) { post("/v2/turn", body, cut) }
            if (a.code != 200) return Turn("", emptyList(), null, "код ${a.code}")
            val d = JSONObject(String(a.body))
            val acts = d.optJSONArray("actions") ?: JSONArray()
            Turn(
                d.optString("reply").trim(),
                (0 until acts.length()).mapNotNull { acts.optJSONObject(it)?.let(::action) },
                d.optString("audio_b64").takeIf { it.isNotBlank() && it != "null" }
                    ?.let { Speech(Base64.decode(it, Base64.DEFAULT), d.optString("voice"), d.optBoolean("cache")) },
                heard = d.optString("transcript").trim(), extra = d.optBoolean("extra"), fixed = d.optBoolean("fixed"), voiceWait = d.optInt("voice_wait"),
            )
        } catch (e: IOException) {
            Turn("", emptyList(), null, "$NET: ${e.message}")
        } catch (e: JSONException) {
            Turn("", emptyList(), null, "ответ не разобран")
        } catch (e: IllegalArgumentException) {
            Turn("", emptyList(), null, "звук ответа повреждён")
        } finally {
            busy = false
        }
    }

    private fun action(o: JSONObject) = CarAction(
        o.optString("name"),
        if (o.isNull("value")) null else o.optDouble("value").takeIf { !it.isNaN() },
        if (o.isNull("on")) null else o.optBoolean("on"),
        if (o.isNull("zone")) "" else o.optString("zone"),
        if (o.isNull("text")) "" else o.optString("text"),
    )

    /** Запись фразы. Работает и на фоне, поэтому отменой кнопкой не рвётся. */
    fun tts(text: String): Voice {
        if (Prefs.token.isBlank() || !online()) return Voice(null, 0)
        return try {
            val body = JSONObject().put("text", text).toString().toByteArray()
            val a = bounded { post("/v2/tts", body, null) }
            if (a.code == 200) Voice(Speech(a.body, a.voice, a.keep), 200) else Voice(null, a.code, a.retryS).also { Journal.w("cloud", "голос: код ${a.code}") }
        } catch (e: IOException) {
            Journal.w("cloud", "голос: ${e.message}")
            Voice(null, 0)
        }
    }

    /** Пачка фраз одной записью, в запас. Ждать можно долго: водитель этого не слышит. */
    fun batch(texts: List<String>): Warmer.Batch {
        if (Prefs.token.isBlank() || !online()) return Warmer.Batch(null, code = 0)
        return try {
            val body = JSONObject().put("texts", JSONArray(texts)).toString().toByteArray()
            val a = bounded(limitMs = BATCH_MS + 5_000L) { post("/v2/tts", body, null, BATCH_MS) }
            if (a.code == 200) Warmer.Batch(Wav.fromGoogle(a.body), a.voice) else Warmer.Batch(null, code = a.code, retryS = a.retryS).also { Journal.w("cloud", "записи: код ${a.code}") }
        } catch (e: IOException) {
            Journal.w("cloud", "записи: ${e.message}")
            Warmer.Batch(null, code = 0)
        }
    }

    /** [texts]: переводы в том же порядке, null на месте непереведённого; сам список null, если облако не ответило. */
    class Words(val texts: List<String?>?, val retryS: Int = 0)

    /** Короткие китайские надписи экрана на русский. Фоновый запрос: кнопкой не рвётся, разговору не мешает. */
    fun screen(texts: List<String>): Words {
        if (Prefs.token.isBlank() || !online() || !wifi()) return Words(null)
        return try {
            val body = JSONObject().put("texts", JSONArray(texts)).toString().toByteArray()
            val a = bounded(limitMs = SCREEN_MS + 5_000L) { post("/v2/screen", body, null, SCREEN_MS) }
            if (a.code != 200) return Words(null, a.retryS).also { Journal.w("cloud", "надписи: код ${a.code}") }
            val list = JSONObject(String(a.body)).getJSONArray("texts")
            Words(texts.indices.map { if (list.isNull(it)) null else list.optString(it) })
        } catch (e: IOException) {
            Journal.w("cloud", "надписи: ${e.message}")
            Words(null)
        } catch (_: JSONException) {
            Words(null)
        }
    }

    /** Мобильный трафик на перевод экрана не тратится. */
    private fun wifi(): Boolean = try {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        cm.getNetworkCapabilities(cm.activeNetwork)?.let {
            it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } == true
    } catch (_: RuntimeException) {
        false
    }

    fun health(): String = try {
        bounded {
            val c = open("/health")
            drain(c).code
        }.let { if (it == 200) "облако отвечает" else "облако: код $it" }
    } catch (e: IOException) {
        "нет связи с облаком"
    }

    // ---------- место ----------

    private fun round(v: Double) = Math.round(v * 100) / 100.0

    @SuppressLint("MissingPermission")
    private fun location(): Location? = try {
        val lm = ctx.getSystemService(LocationManager::class.java)
        listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            .mapNotNull { p -> try { lm.getLastKnownLocation(p) } catch (_: RuntimeException) { null } }
            .maxByOrNull { it.time }?.takeIf { System.currentTimeMillis() - it.time < 24 * 3600_000L }
    } catch (_: RuntimeException) {
        null
    }

    fun city() = place.second.ifBlank { Prefs.city }

    /** Город по координатам (OpenStreetMap), не чаще раза в 10 минут и только на фоне. */
    override fun refreshCity() {
        if (System.currentTimeMillis() - place.first < 600_000 || !online()) return
        val l = location() ?: return
        place = System.currentTimeMillis() to place.second
        val look = Runnable {
            try {
                val url = String.format(
                    Locale.US, "https://nominatim.openstreetmap.org/reverse?format=json&zoom=10&accept-language=ru&lat=%.2f&lon=%.2f",
                    l.latitude, l.longitude,
                )
                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = CONNECT_MS
                c.readTimeout = READ_MS
                c.setRequestProperty("User-Agent", "ToyCarAssistant/2.0")
                val d = try { JSONObject(String(c.inputStream.use { it.readBytes() })) } finally { c.disconnect() }
                val a = d.optJSONObject("address")
                listOf("city", "town", "village").map { a?.optString(it) ?: "" }.firstOrNull { it.isNotBlank() }
                    ?.let { place = System.currentTimeMillis() to it }
            } catch (e: Exception) {
                Journal.w("cloud", "город не определён: ${e.javaClass.simpleName}")
            }
        }
        try { net.execute(look) } catch (_: RejectedExecutionException) {}
    }

    fun close() {
        abort()
        net.shutdown()
    }

    companion object {
        const val NET = "нет связи"
        private const val CONNECT_MS = 2_500
        private const val DIAL_MS = 2_500L
        /** Не меньше TOTAL в worker/index.js плюс секунда: сверяет android/tools/validate.py. */
        private const val READ_MS = 8_000
        private const val MARGIN_MS = 1_000
        private const val TOTAL_MS = 11_500L
        private const val BATCH_MS = 60_000
        private const val SCREEN_MS = 20_000
        private const val POLL_MS = 60L
        private const val WARM_MS = 50_000L
        private const val NEVER = -WARM_MS
        private const val RETRY_IF_MS = 1_500L
    }
}
