# Облако Тоя: установка за две минуты

Один файл `index.js`, без npm и сборки. Старые адреса `/`, `/web`, `/hear`, `/health` работают как раньше, новые: `/v2/turn`, `/v2/tts`, `/v2/health`.

## Вставить код

1. Откройте [dash.cloudflare.com](https://dash.cloudflare.com), раздел **Workers & Pages**, воркер `toy`, кнопка **Edit code**.
2. Выделите старый код целиком, вставьте содержимое `worker/index.js`, нажмите **Deploy**.

Старый код стоит сохранить в файл: вернуть его можно той же вставкой или через **Deployments → Rollback**.

## Ключи

Воркер → **Settings → Variables and Secrets → Add**, тип **Secret**:

| Имя | Что это | Обязательно |
|---|---|---|
| `GEMINI_API_KEY` | бесплатный ключ с [aistudio.google.com/apikey](https://aistudio.google.com/apikey), платёж в проекте не включать | да; прежний `GEMINI_KEY` тоже подходит |
| `TOY_TOKEN` | ключ приложения, уже задан у действующего воркера, менять не нужно | да |
| `AZURE_SPEECH_KEY` | ключ ресурса Speech с тарифом **Free F0** | нет, голос Дмитрий |
| `AZURE_SPEECH_REGION` | регион этого ресурса, например `northeurope` | вместе с ключом |

Затем **Settings → Bindings → Add → Workers AI**, имя `AI`. Это страховка на случай, когда Gemini не отвечает: Whisper и Llama 3.3 в пределах бесплатных 10 000 нейронов в сутки.

Необязательные переменные: `GEMINI_MODEL` (по умолчанию `gemini-2.5-flash`), `TTS_VOICE` (`ru-RU-DmitryNeural`), `GEMINI_TTS_MODEL` (`gemini-3.8-flash-lite-tts`), `GEMINI_TTS_VOICE` (`Charon`).

## Проверить

```powershell
curl.exe https://toy.iliaabashev.workers.dev/v2/health
```

Верный ответ: `"ok":true,"v":2,"key":true,"toy":true,"ai":true`. Поле `voice` называет основной голос. С заголовком `Authorization: Bearer <ключ приложения>` адрес `/v2/health?probe=1` по-настоящему спрашивает нейросеть, погоду и голос и пишет, что ответило.

## Деплой из командной строки

```powershell
cd worker; npx wrangler deploy
```

`keep_vars = true` в `wrangler.toml` сохраняет переменные, заданные в панели.

## Голос

Edge TTS (голос кнопки «Прочитать вслух» в браузере Edge) не используется. Проверка 1 января 2027 года: на подпись Sec-MS-GEC по SHA-256 сервер Microsoft отвечает 403. Новая подпись закрыта намеренно, обходить её воркер не пытается.

Порядок такой:

1. Azure Speech, если задан ключ. Тот же голос `ru-RU-DmitryNeural`, 500 000 знаков в месяц бесплатно на тарифе F0, MP3.
2. Gemini TTS тем же `GEMINI_API_KEY`, WAV. Бесплатная норма есть, её размер Google показывает в AI Studio.
3. Ничего не ответило: `audio_b64: null`, приложение говорит встроенным голосом.

Приложение хранит записи основного голоса и не тратит норму дважды на одну фразу.

## Откуда ответы

| Вопрос | Источник |
|---|---|
| Погода | Open-Meteo, цифры вставляет код, а не нейросеть |
| Курс доллара, евро, юаня | ЦБ РФ |
| Новости, счёт, цены, события | поиск Google через Gemini; нет его у ключа: выдача Bing, DuckDuckGo, Википедия |
| Ничего не найдено | «Точных актуальных данных сейчас не нашёл» |

Поиск Google в бесплатном ключе по прайсу Google доступен только у `gemini-2.5-flash-lite` и не каждому ключу. Отказ 429 запоминается, вопрос сразу идёт по второму пути.

## Запросы

`POST /v2/turn`, заголовки `Authorization: Bearer …`, `X-Toy-Client: toy-android/2.0.0`, `X-Device-Id`:

```json
{"local_transcript":"какая завтра погода","audio_b64":null,"local_iso_time":"2027-01-02T14:05:00+04:00","tz_offset_min":240,"city":"Глазов","default_city":"Глазов","lat":58.14,"lon":52.66,"speed":0,"range_km":412,"soc":78,"interior_temp":null,"tts":true,"history":[{"role":"user","text":"какая сегодня погода"},{"role":"model","text":"Минус семь, снег."}],"budget_ms":7000}
```

`history`: два последних вопроса с ответами не старше 45 секунд и последняя команда машине, если она свежее. По ним понятно «а завтра?». `budget_ms`: сколько приложение готово ждать; воркер берёт меньшее из этого числа и своих 7000 мс.

Ответ: `{"v":2,"transcript","reply","actions":[{"name","value","on","zone","text"}],"audio_b64","audio_type","voice","cache","src","m"}`. Действие вне списка или с числом за пределами отбрасывается целиком.

`POST /v2/tts` с телом `{"text":"Готово"}` возвращает звук: `audio/mpeg` или `audio/wav`, имя голоса в `X-Toy-Voice`. Бесплатная норма голоса кончилась: 429 и `tts-quota`, приложение прекращает прогрев на 6 часов. Остальные отказы: 503.

## Тесты

```powershell
cd worker; node --test test/v1.test.mjs test/v2.test.mjs
```
