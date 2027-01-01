package ru.bz3x.assistant.car

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.provider.ContactsContract
import android.provider.Settings
import android.view.KeyEvent
import ru.bz3x.assistant.Journal
import ru.bz3x.assistant.Prefs
import ru.bz3x.assistant.car.VehicleExecutor.Result

/** Обычный Android: навигатор, приложения, звонки, медиакнопки, Bluetooth и Wi-Fi. */
class AppActions(private val ctx: Context) {
    class Contact(val name: String, val number: String)

    private val am = ctx.getSystemService(AudioManager::class.java)

    fun mediaKey(what: String): Result {
        val (code, say) = when (what) {
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE to "Пауза"
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT to "Дальше"
            "prev" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS to "Назад"
            else -> KeyEvent.KEYCODE_MEDIA_PLAY to "Играю"
        }
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        return Result(say)
    }

    fun navigate(where: String): Result {
        var place = where.trim()
        if (HOME.matches(place)) place = Prefs.home.ifBlank { return Result("Не знаю адрес дома. Скажите: мой дом, и адрес", false) }
        else if (WORK.matches(place)) place = Prefs.work.ifBlank { return Result("Не знаю адрес работы. Скажите: моя работа, и адрес", false) }
        val q = Uri.encode(place)
        val yandex = "yandexnavi://map_search?text=$q"
        val gis = "dgis://2gis.ru/search/$q"
        for (u in if (Prefs.navigator == "2gis") listOf(gis, yandex) else listOf(yandex, gis)) {
            try {
                ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return Result("Ищу в навигаторе: $place")
            } catch (_: ActivityNotFoundException) {
                // Этого навигатора нет, пробуем второй.
            }
        }
        return Result("Нет навигатора: поставьте Яндекс Навигатор или 2ГИС", false)
    }

    fun open(name: String): Result {
        val want = name.lowercase().trim()
        val pm = ctx.packageManager
        val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        val alias = ALIASES.entries.firstOrNull { want.contains(it.key) }?.value ?: want
        val hit = apps.firstOrNull { it.loadLabel(pm).toString().lowercase() == want }
            ?: apps.firstOrNull { it.loadLabel(pm).toString().lowercase().contains(alias) }
            ?: apps.firstOrNull { it.activityInfo.packageName.lowercase().contains(alias.replace(" ", "")) }
            ?: return Result("Не нашёл приложение $name", false)
        val intent = pm.getLaunchIntentForPackage(hit.activityInfo.packageName) ?: return Result("Не открывается $name", false)
        ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return Result("Открываю ${hit.loadLabel(pm)}")
    }

    /** Найти контакт. Звонит [dial] после паузы на отмену. */
    fun find(name: String): Result {
        if (ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED)
            return Result("Нет доступа к контактам", false)
        val want = name.lowercase().trim()
        val c = ctx.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
            null, null, null,
        ) ?: return Result("Контакты не читаются", false)
        var best: Contact? = null
        c.use {
            while (it.moveToNext()) {
                val n = it.getString(0) ?: continue
                val num = it.getString(1) ?: continue
                val l = n.lowercase()
                if (l == want) { best = Contact(n, num); break }
                // Падеж меняет конец имени: «Маше» и «Маша» сходятся по основе.
                if (best == null && (l.contains(want) || (want.length >= 4 && l.startsWith(want.dropLast(1))))) best = Contact(n, num)
            }
        }
        val b = best ?: return Result("Нет контакта $name", false)
        return Result("Звоню: ${b.name}. Скажите «отмена», если не надо", call = b)
    }

    @SuppressLint("MissingPermission")
    fun dial(c: Contact): Result = try {
        ctx.startActivity(Intent(Intent.ACTION_CALL, Uri.parse("tel:" + Uri.encode(c.number))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        Result("")
    } catch (e: SecurityException) {
        Result("Нет права звонить", false)
    } catch (e: ActivityNotFoundException) {
        Result("В машине нет телефона", false)
    }

    @SuppressLint("MissingPermission")
    fun bluetooth(on: Boolean): Result {
        val bt = BluetoothAdapter.getDefaultAdapter() ?: return Result("В машине нет Bluetooth", false)
        if (bt.isEnabled == on) return Result(if (on) "Bluetooth уже включён" else "Bluetooth уже выключен")
        @Suppress("DEPRECATION")
        val ok = try { if (on) bt.enable() else bt.disable() } catch (e: SecurityException) { false }
        return if (ok) Result(if (on) "Bluetooth включил" else "Bluetooth выключил") else panel(Settings.ACTION_BLUETOOTH_SETTINGS, "Bluetooth")
    }

    /** Android 10 и новее не даёт приложениям переключать Wi-Fi: открывается штатная панель. */
    fun wifi(): Result = panel(Settings.Panel.ACTION_WIFI, "Wi-Fi")

    private fun panel(action: String, what: String): Result = try {
        ctx.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        Result("Сам переключить $what не могу, открыл его настройки")
    } catch (e: ActivityNotFoundException) {
        Journal.w("car", "$what: $e")
        Result("Переключите $what рукой, мне машина не даёт", false)
    }

    companion object {
        private val HOME = Regex("дом|домой", RegexOption.IGNORE_CASE)
        private val WORK = Regex("работа|работу|на работу", RegexOption.IGNORE_CASE)
        private val ALIASES = linkedMapOf(
            "ютуб" to "youtube", "яндекс музык" to "музыка", "музык" to "музыка", "навигатор" to "навигатор", "карт" to "карты",
            "телефон" to "телефон", "настройк" to "настройки", "рустор" to "rustore", "магазин" to "rustore", "радио" to "радио",
            "браузер" to "браузер", "телеграм" to "telegram", "ватсап" to "whatsapp",
        )
    }
}
