package ru.bz3x.assistant.voice

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Облако Тоя: `/v2/turn` (звук и показания машины → ответ, действия, речь) и `/v2/tts` (текст → запись речи). */
class CloudClient(private val ctx: Context) : CloudPort {
    class Turn(val say: String, val actions: List<CarAction>, val speech: Speech?, val error: String = "")
    private class Answer(val code: Int, val body: ByteArray, val voice: String)

    private val net = Executors.newCachedThreadPool { Thread(it, "toy-net").apply { isDaemon = true } }
    private val history = ArrayDeque<Triple<Long, String, String>>()
    @Volatile private var live: HttpURLConnection? = null
    @Volatile private var place: Pair<Long, String> = 0L to ""

    fun online(): Boolean = try {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    } catch (_: RuntimeException) {
        true
    }

    /** Отмена кнопкой: запрос рвётся сразу. */
    override fun abort() {
        val c = live ?: return
        live = null
        net.execute { c.disconnect() }
    }

    private fun post(path: String, body: JSONObject, cancellable: Boolean): Answer {
        val c = URL(Prefs.base + path).openConnection() as HttpURLConnection
        if (cancellable) live = c
        try {
            c.connectTimeout = CONNECT_MS
            c.readTimeout = READ_MS
            c.requestMethod = "POST"
            c.doOutput = true
            c.instanceFollowRedirects = false // ключ не уходит на другой адрес
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            c.setRequestProperty("Authorization", "Bearer " + Prefs.token)
            c.setRequestProperty("X-Toy-Client", "toy-android/" + versionName(ctx))
            c.setRequestProperty("X-Device-Id", Prefs.device)
            val bytes = body.toString().toByteArray()
            c.setFixedLengthStreamingMode(bytes.size)
            c.outputStream.use { it.write(bytes) }
            val code = c.responseCode
            val s = if (code < 400) c.inputStream else c.errorStream
            return Answer(code, s?.use { it.readBytes() } ?: ByteArray(0), c.getHeaderField("X-Toy-Voice").orEmpty())
        } finally {
            if (live === c) live = null
            c.disconnect()
        }
    }

    /** Поиск адреса сервера тайм-аутом соединения не ограничен, поэтому у запроса есть общий предел. */
    private fun <T> bounded(body: () -> T): T {
        val f = net.submit(Callable { body() })
        try {
            return f.get((CONNECT_MS + READ_MS + 1_000).toLong(), TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            f.cancel(true)
            throw IOException("нет ответа вовремя")
        } catch (e: ExecutionException) {
            throw IOException(e.cause?.let { "${it.javaClass.simpleName} ${it.message}" } ?: "ошибка сети")
        } catch (e: CancellationException) {
            throw IOException("отменено")
        }
    }

    override fun turn(pcm: FloatArray, text: String, t: VehicleExecutor.Telemetry): Turn {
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
            .put("history", recent())
            .put("tts", Prefs.ttsMode != "local")
        // Координаты до сотых: для погоды хватает, точное место машины в облако не уходит.
        b.put("lat", l?.let { round(it.latitude) } ?: JSONObject.NULL)
        b.put("lon", l?.let { round(it.longitude) } ?: JSONObject.NULL)
        return try {
            val a = bounded { post("/v2/turn", b, true) }
            if (a.code != 200) return Turn("", emptyList(), null, "код ${a.code}")
            val d = JSONObject(String(a.body))
            val acts = d.optJSONArray("actions") ?: JSONArray()
            Turn(
                d.optString("reply").trim(),
                (0 until acts.length()).mapNotNull { acts.optJSONObject(it)?.let(::action) },
                d.optString("audio_b64").takeIf { it.isNotBlank() && it != "null" }
                    ?.let { Speech(Base64.decode(it, Base64.DEFAULT), d.optString("voice"), d.optBoolean("cache")) },
            ).also { remember("user", d.optString("transcript").ifBlank { text }); remember("model", it.say) }
        } catch (e: IOException) {
            Turn("", emptyList(), null, "$NET: ${e.message}")
        } catch (e: JSONException) {
            Turn("", emptyList(), null, "ответ не разобран")
        } catch (e: IllegalArgumentException) {
            Turn("", emptyList(), null, "звук ответа повреждён")
        }
    }

    private fun action(o: JSONObject) = CarAction(
        o.optString("name"),
        if (o.isNull("value")) null else o.optDouble("value").takeIf { !it.isNaN() },
        if (o.isNull("on")) null else o.optBoolean("on"),
        if (o.isNull("zone")) "" else o.optString("zone"),
        if (o.isNull("text")) "" else o.optString("text"),
    )

    /** Запись фразы; null при любой ошибке. Работает и на фоне, поэтому отменой кнопкой не рвётся. */
    fun tts(text: String): Speech? {
        if (Prefs.token.isBlank() || !online()) return null
        return try {
            val a = bounded { post("/v2/tts", JSONObject().put("text", text), false) }
            if (a.code == 200) Speech(a.body, a.voice, true) else null.also { Journal.w("cloud", "голос: код ${a.code}") }
        } catch (e: IOException) {
            Journal.w("cloud", "голос: ${e.message}")
            null
        }
    }

    fun health(): String = try {
        bounded {
            val c = URL(Prefs.base + "/health").openConnection() as HttpURLConnection
            c.connectTimeout = CONNECT_MS
            c.readTimeout = READ_MS
            c.instanceFollowRedirects = false
            c.setRequestProperty("Authorization", "Bearer " + Prefs.token)
            try { c.responseCode } finally { c.disconnect() }
        }.let { if (it == 200) "облако отвечает" else "облако: код $it" }
    } catch (e: IOException) {
        "нет связи с облаком"
    }

    // ---------- разговор ----------

    @Synchronized
    fun remember(role: String, text: String) {
        if (text.isBlank()) return
        history.addLast(Triple(System.currentTimeMillis(), role, text.take(300)))
        while (history.size > 6) history.removeFirst()
    }

    /** Последние реплики не старше трёх минут: для «а завтра?». */
    @Synchronized
    private fun recent(): JSONArray {
        val a = JSONArray()
        history.filter { System.currentTimeMillis() - it.first < 180_000 }.forEach { a.put(JSONObject().put("role", it.second).put("text", it.third)) }
        return a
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
        net.execute {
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
    }

    fun close() {
        abort()
        net.shutdown()
    }

    companion object {
        const val NET = "нет связи"
        private const val CONNECT_MS = 2_500
        private const val READ_MS = 8_000
    }
}
