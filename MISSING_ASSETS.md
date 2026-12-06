# Каких файлов не хватает

Программа не подставляет заглушки вместо этих файлов. Перед записью в машину
она проверяет, что файлы на месте и совпадают с манифестом SHA-256. Если файла
нет, модуль, которому он нужен, пропускается с объяснением в отчёте, остальные
модули работают.

Пути ниже даны от папки переноса (`bz3x-perenos`).

## 1. Приложения для модуля 4 (раздел 5.1 ТЗ)

Нет ни одного APK. Нужны версии для `arm64-v8a` (процессор SA8155P), без
обязательной зависимости от Google Play Services:

| Приложение | Пакет | Куда положить |
|---|---|---|
| RuStore | `ru.vk.store` | `offline_repo/apps/ru.vk.store/` |
| Яндекс Навигатор, версия для магнитолы | `ru.yandex.yandexnavi` | `offline_repo/apps/ru.yandex.yandexnavi/` |
| Яндекс Музыка | `ru.yandex.music` | `offline_repo/apps/ru.yandex.music/` |
| видеосервис (какой, решает владелец) | по файлу | `offline_repo/apps/<пакет>/` |
| файловый менеджер | по файлу | `offline_repo/apps/<пакет>/` |
| клавиатура | по файлу | `offline_repo/apps/<пакет>/` |

Обычный APK кладётся одним файлом. Split APK (из `.apks`/`.xapk`) кладётся
распакованным: `base.apk` и все `split_*.apk` в одну папку.

После того как файлы положены, на основном компьютере:

```
scripts\bz3x.cmd apps add offline_repo\apps\ru.vk.store
```

Команда читает из APK имя пакета, версию, `minSdk`, архитектуры и запрошенные
разрешения, считает SHA-256 и пишет запись в `offline_repo/apps/catalog.json` и
в манифест оффлайн-репозитория. Без этой записи файл в машину не попадёт.

## 2. Приложение ассистента для модулей 2 и 3

Файл: `offline_repo/apps/ru.bz3x.assistant/base.apk` (пакет `ru.bz3x.assistant`).

Его нет, и исходного кода тоже нет. По ТЗ (раздел 9, этап 4) сборка начинается
с исходного кода роутера существующего веб-ассистента ГИПУ: его нужно положить в
`android/gipu-router-source/` (как есть, любой язык). Без него приложение
писать не на чем.

Что студия ждёт от APK (это проверяется командой `apps add --assistant`):

- `minSdkVersion` не выше 30, `arm64-v8a`, без `uses-library com.google.*`;
- разрешения `RECORD_AUDIO`, `FOREGROUND_SERVICE`, `SYSTEM_ALERT_WINDOW`,
  `RECEIVE_BOOT_COMPLETED`; служба с `foregroundServiceType="microphone"`;
- приём `BOOT_COMPLETED` и `LOCKED_BOOT_COMPLETED`, а для выхода из сна (STR)
  подписка на включение экрана и состояние питания CarPowerManager: после сна
  события загрузки нет;
- экран запуска `ru.bz3x.assistant/.MainActivity`;
- для моста приборки: служба уведомлений `ru.bz3x.assistant/.cluster.NavListener`
  и экран `ru.bz3x.assistant/.cluster.ClusterActivity`, который сам находит
  дисплей приборки через `CarOccupantZoneManager`.

Для сборки в GitHub Actions (на этом ПК Gradle не запускается) нужны модели в
`android/models/`: Silero VAD (ONNX), модель распознавания Sherpa-ONNX INT8 для
русского, голос синтеза Silero или Piper для русского. Файлы берёт владелец
под их лицензиями.

## 3. Окружение для macOS и Linux

Кнопки Windows работают из `runtime/` (Python 3.12 и библиотеки собраны на этом
ПК командой `scripts\make-transfer.ps1`). Для Mac и Linux такого окружения в
папке нет: собрать его можно только на Mac или Linux командой
`sh bz3x-ru-studio/scripts/make-runtime.sh`. Без него кнопки `.command` пишут,
что окружения нет, и ничего не скачивают.

## 4. Что ставится на месте, а не файлом

Оффлайн-карты Яндекс Навигатора качаются в самом навигаторе по Wi-Fi до выдачи
машины (памятка оператора, CHECKLIST_OPERATOR.md).
