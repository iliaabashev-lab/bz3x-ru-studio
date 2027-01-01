# AIDL_VERIFIED_MAP

Файл собран `android/tools/aidl_map.py` из `aidl_contracts.json`. Kotlin-код берёт коды только отсюда, через `car/Aidl.kt` из того же скрипта.

Методов: 78. Пустых (`EMPTY`) среди них нет, кроме одной ошибочной пометки, разобранной ниже.

## Запрещено

- `com.syncore.space.caradapter.ICarAdapterService`: в прошивке не реализован.
- `ICarPowerBinder.reboot` (#9) и `setBrightnessState` (#8): перезагрузка и перевод экрана в DISPLAY_OFF.
- Любой метод с `implementation == "EMPTY"`.

## Ошибочная пометка EMPTY

- `com.gxa.lib.caradapter.ICarAdapterService.getCarAdapterService`: switch по имени на 27 веток, каждая возвращает поле с готовым подсервисом. Проверено по байткоду CarAdapterService.apk.

## Привязка

| Сервис | Компонент | Action |
|---|---|---|
| hardkey | `com.gxa.car.hardkey/com.gxa.car.hardkey.InputCoreService` | `None` |
| adapter | `com.gxa.appservice.caradapter/com.gxa.appservice.caradapter.CarAdapterService` | `com.gxa.lib.caradapter.ICarAdapterService` |
| power | `com.gxa.car.power/com.gxa.car.power.CarPowerService` | `com.gxa.intent.action.gxa.carpower` |
| media | `com.gxa.service.mediacenterservice/com.gxa.service.mediacenterservice.MediaCenterRemoteService` | `com.iflytek.autofly.action.START_MEDIA_SERVICE` |

## Методы

### HardKey: `gxa.car.hardkey.IHardKeyPolicyManager`

| Код | Метод | Аргументы | Возврат | oneway | Реализация | Значения |
|---|---|---|---|---|---|---|
| 1 | `addKeyEventCallBack` | `IKeyEventCallback callback, int sceneType` | `void` | нет | PRESENT | короткое нажатие; сцены 509 и 545 |
| 2 | `removeKeyEventCallBack` | `IKeyEventCallback callback, int sceneType` | `void` | нет | PRESENT | снять короткое |
| 4 | `addLongPressCallBack` | `IKeyEventCallback callback, int sceneType` | `void` | нет | PRESENT | длинное нажатие; сцены 509 и 545 |
| 5 | `removeLongPressCallBack` | `IKeyEventCallback callback, int sceneType` | `void` | нет | PRESENT | снять длинное |
| 10 | `isRegisteredScene` | `String> scenes, boolean isLongPress` | `boolean` | нет | PRESENT | список номеров сцен строками; true, если занята |

### KeyCallback: `gxa.car.hardkey.IKeyEventCallback`

| Код | Метод | Аргументы | Возврат | oneway | Реализация | Значения |
|---|---|---|---|---|---|---|
| 1 | `onKeyEvent` | `KeyEvent event, int sceneType, int targetDisplay` | `void` | да | реализует Той | реализует Той |
| 2 | `onKeyLongPress` | `KeyEvent event, int sceneType, int targetDisplay` | `void` | да | реализует Той | реализует Той |

### Root: `com.gxa.lib.caradapter.ICarAdapterService`

| Код | Метод | Аргументы | Возврат | oneway | Реализация | Значения |
|---|---|---|---|---|---|---|
| 2 | `getCarAdapterService` | `String serviceName` | `IBinder` | нет | есть, см. выше | имя подсервиса строкой; null для незнакомого |

### HvacAdapter: `com.syncore.space.caradapter.hvac.IHvacAdapterService`, подсервис `hvac_adapter`

| Код | Метод | Аргументы | Возврат | oneway | Реализация | Значения |
|---|---|---|---|---|---|---|
| 81 | `setVrHvacSwitch` | `int areaID, int commonState` | `int` | нет | PRESENT | area FRONT; COMMON_STATE_ON / COMMON_STATE_OFF |
| 71 | `setVrHvacACSwitch` | `int areaID, int commonState` | `int` | нет | PRESENT | area FRONT; COMMON_STATE_ON / OFF |
| 72 | `setVrHvacAutoSwitch` | `int areaID, int commonState` | `int` | нет | PRESENT | area FRONT; COMMON_STATE_ON / OFF |
| 70 | `setVrHvacSyncSwitch` | `int commonState` | `int` | нет | PRESENT | COMMON_STATE_ON / OFF |
| 79 | `setVrHvacTemperature` | `int areaID, byte temp` | `int` | нет | PRESENT | byte = (°C - 18) * 2; FRONT_LEFT водитель, FRONT_RIGHT пассажир |
| 97 | `setVrHvacWindSpeed` | `int id, int level` | `void` | нет | PRESENT | area FRONT; LEVEL_1..LEVEL_7 |
| 75 | `setVrHvacWindMode` | `int areaID, int mode` | `int` | нет | PRESENT | area FRONT; FACE, FACE_FOOT, FOOT, FOOT_DEFROST, DEFROST |
| 76 | `setVrDefrostSwitch` | `int areaID, int commonState` | `int` | нет | PRESENT | FRONT лобовое, REAR заднее стекло и зеркала; COMMON_STATE_ON / OFF |
| 74 | `setVrHvacAirCirculationMode` | `int air` | `int` | нет | PRESENT | INNER рециркуляция, OUTSIDE свежий воздух, AUTO |
| 73 | `setVrHvacIonSwitch` | `int commonState` | `int` | нет | PRESENT | ионизатор; COMMON_STATE_ON / OFF |
| 31 | `setPm25CleanReq` | `int reqFb` | `int` | нет | PRESENT | HVAC_ION_POPUP_REQ=0 запустить очистку, HVAC_ION_POPUP_NO_REQ=1 убрать |
| 4 | `getHvacSwitchState` | `int areaID` | `int` | нет | PRESENT | чтение для проверки результата |
| 7 | `getHvacTemperature` | `int areaID` | `float` | нет | PRESENT | °C, float |
| 13 | `getHvacWindSpeed` | `int areaID` | `int` | нет | PRESENT | уровень вентилятора |
| 9 | `getHvacAcSt` | `-` | `int` | нет | PRESENT | чтение A/C |

### Hvac: `com.gxa.lib.caradapter.hvac.IHvacAdapterService`, подсервис `hvac`

| Код | Метод | Аргументы | Возврат | oneway | Реализация | Значения |
|---|---|---|---|---|---|---|
| 4 | `setHvacSyncState` | `boolean mode` | `void` | да | PRESENT | boolean; запасной путь, если setVrHvacSyncSwitch отказал |
| 3 | `getHvacSyncState` | `-` | `boolean` | нет | PRESENT | чтение синхронизации |

### SeatAdapter: `com.syncore.space.caradapter.seatcontrol.ISeatControlAdapterService`, подсервис `seat_control_adapter`

| Код | Метод | Аргументы | Возврат | oneway | Реализация | Значения |
|---|---|---|---|---|---|---|
| 26 | `setHvacSeatHeatingLevel` | `int areaID, int level` | `int` | нет | PRESENT | FRONT_LEFT / FRONT_RIGHT; LEVEL_OFF, LEVEL_1..3 |
| 20 | `setHvacSeatVentilatingLevel` | `int areaID, int level` | `int` | нет | PRESENT | FRONT_LEFT / FRONT_RIGHT; LEVEL_OFF, LEVEL_1..3 |
| 29 | `getHvacSeatHeatingLevel` | `int areaID` | `int` | нет | PRESENT | чтение подогрева |
| 23 | `getHvacSeatVentilatingLevel` | `int areaID` | `int` | нет | PRESENT | чтение вентиляции |

### BodyAdapter: `com.syncore.space.caradapter.bodyaccessories.IBodyAccessoriesAdapterService`, подсервис `body_accessories_adapter`

| Код | Метод | Аргументы | Возврат | oneway | Реализация | Значения |
|---|---|---|---|---|---|---|
| 115 | `setSteerHeatState` | `int state` | `int` | нет | PRESENT | COMMON_STATE_ON / OFF |
| 116 | `getSteerHeatState` | `-` | `int` | нет | PRESENT | чтение обогрева руля |
| 61 | `setRearviewMirrorDeployment` | `int rearViewMirrorActionMode` | `int` | нет | PRESENT | FOLD / UNFOLD |
| 12 | `setRearviewMirrorAntiGlare` | `int lightShowMode` | `int` | нет | PRESENT | ACTIVE=19 включить, NOT_ACTIVE=18 выключить; COMMON_STATE_ON сервис понимает как «выключить» |
| 110 | `setEnIALUserCfg` | `int state` | `int` | нет | PRESENT | фоновая подсветка; COMMON_STATE_ON / OFF |
| 35 | `getEnIALUserCfg` | `-` | `int` | нет | PRESENT | чтение подсветки |
| 36 | `setEnIALUserDefColor` | `int f` | `void` | нет | PRESENT | номер цвета COLOR_n, таблица ниже |
| 31 | `setEnIALBrightnessLevel` | `int f` | `void` | нет | PRESENT | LEVEL_1..LEVEL_8 |
| 24 | `setHeadLightMode` | `int headLightMode` | `int` | нет | PRESENT | NOT_ACTIVE, POSITION_LIGHT, LOW_BEAM, AUTO_LIGHT |
| 3 | `setPhoneChargeOnAir` | `int buttonState` | `int` | нет | PRESENT | COMMON_STATE_ON / OFF |

### DoorAdapter: `com.syncore.space.caradapter.doorcontrol.IDoorControlAdapterService`, подсервис `door_control_adapter`

| Код | Метод | Аргументы | Возврат | oneway | Реализация | Значения |
|---|---|---|---|---|---|---|
| 32 | `setWindowPos` | `int id, float f` | `int` | нет | PRESENT | float 0 закрыто .. 200 открыто, шаг 0,5 % |
| 31 | `getWindowPos` | `int id` | `float` | нет | PRESENT | чтение положения |
| 63 | `setMultiDirectionalWindowPos` | `float position, int[] areaIds` | `void` | нет | PRESENT | float 0..200 и массив зон |
| 55 | `setSunShadeOperation` | `int areaID, int sunRoofShadeAction, int position` | `void` | нет | PRESENT | FRONT; STOP, FULLY_CLOSE, FULLY_OPEN; третий аргумент сервис на CAN не использует |
| 57 | `getSunShadePosition` | `int areaID` | `int` | нет | PRESENT | байт положения; 255 и отрицательные значат «нет данных» |
| 44 | `setTailgateSwitchSt` | `int tailgateSwitchSt` | `void` | нет | PRESENT | PLG_OPEN, PLG_CLOSE, PLG_STOP |
| 20 | `setAllDoorLockState` | `int state` | `int` | нет | PRESENT | LOCK_DOOR, UN_LOCK_DOOR |
| 21 | `getAllDoorLockState` | `-` | `int` | нет | PRESENT | чтение замков |

### CarbinAdapter: `com.syncore.space.caradapter.carbin.ICarbinAdapterService`, подсервис `carbin_adapter`

| Код | Метод | Аргументы | Возврат | oneway | Реализация | Значения |
|---|---|---|---|---|---|---|
| 22 | `unLockPowerFillerCap` | `-` | `byte` | нет | PRESENT | открыть лючок зарядки |
| 21 | `getPowerFillerCapSt` | `-` | `byte` | нет | PRESENT | чтение лючка |
| 56 | `getTailgateOpenStatus` | `-` | `int` | нет | PRESENT | чтение багажника |

### IntelligentAdapter: `com.syncore.space.caradapter.intelligentsetting.IIntelligentSettingAdapterService`, подсервис `intelligent_setting_adapter`

| Код | Метод | Аргументы | Возврат | oneway | Реализация | Значения |
|---|---|---|---|---|---|---|
| 148 | `recallFLSeatMemory` | `byte posNo` | `void` | нет | PRESENT | byte 1..3, память сиденья водителя |

### Cabin: `com.gxa.lib.caradapter.cabin.ICabinService`, подсервис `cabin`

| Код | Метод | Аргументы | Возврат | oneway | Реализация | Значения |
|---|---|---|---|---|---|---|
| 188 | `setVrRoomLampReq` | `int value` | `void` | да | PRESENT | 2 включить, 1 выключить: те же числа в то же свойство 557846613 пишет штатный голос |

### Avm: `com.gxa.lib.caradapter.avm.ICarAvmService`, подсервис `avm`

| Код | Метод | Аргументы | Возврат | oneway | Реализация | Значения |
|---|---|---|---|---|---|---|
| 7 | `setAvmVRSvmSwitch` | `int value` | `void` | да | PRESENT | 2 показать, 1 убрать: по соседним VR-свойствам, на машине сверить чтением getAvmDisplaySt |
| 3 | `getAvmDisplaySt` | `-` | `int` | нет | PRESENT | чтение показа камер |

### ChassisAdapter: `com.syncore.space.caradapter.chassiscontrol.IChassisControlAdapterService`, подсервис `chassis_control_adapter`

| Код | Метод | Аргументы | Возврат | oneway | Реализация | Значения |
|---|---|---|---|---|---|---|
| 215 | `getInstrumentCarSpeed` | `-` | `int` | нет | PRESENT | км/ч; при пустом свойстве сервис отвечает 0, одному нулю верить нельзя |
| 146 | `getCarSpeedVd` | `-` | `int` | нет | PRESENT | VALID=1: скорость достоверна |
| 36 | `getCarGearMode` | `-` | `int` | нет | PRESENT | передача; P=2 стоянка |
| 90 | `getTirePressure` | `int areaId` | `float` | нет | PRESENT | зона колеса, float |
| 17 | `setDriveModeCurrent` | `int driveModeState` | `void` | нет | PRESENT | ECO_MODE, NORMAL_MODE, SPORT_MODE |
| 18 | `getDriveModeCurrent` | `-` | `int` | нет | PRESENT | чтение режима |
| 138 | `setEnergyRecoverLevel` | `int value` | `void` | да | PRESENT | 2 слабая, 3 средняя, 100 сильная, 101 выкл: числа штатного голоса |
| 137 | `getEnergyRecoverLevel` | `-` | `int` | нет | PRESENT | чтение рекуперации |
| 3 | `setAvhSoftSwitch` | `int buttonState` | `void` | нет | PRESENT | PRESS: нажать кнопку Auto Hold (переключатель) |
| 4 | `getAvhSoftSwitch` | `-` | `int` | нет | PRESENT | чтение Auto Hold |

### General: `com.gxa.lib.caradapter.general.ICarGeneralService`, подсервис `general`

| Код | Метод | Аргументы | Возврат | oneway | Реализация | Значения |
|---|---|---|---|---|---|---|
| 297 | `getClusterVehicleRangeMileage` | `-` | `int` | нет | PRESENT | запас хода, км |

### DriveModeAdapter: `com.syncore.space.caradapter.drivemode.IDriveModeAdapterService`, подсервис `drive_mode_adapter`

| Код | Метод | Аргументы | Возврат | oneway | Реализация | Значения |
|---|---|---|---|---|---|---|
| 4 | `getDriveModeBattDisp` | `-` | `float` | нет | PRESENT | заряд батареи, % |

### ClusterAdapter: `com.syncore.space.caradapter.cluster.IClusterAdapterService`, подсервис `cluster_adapter`

| Код | Метод | Аргументы | Возврат | oneway | Реализация | Значения |
|---|---|---|---|---|---|---|
| 7 | `getTotalMileage` | `-` | `int` | нет | PRESENT | пробег, км |

### Power: `gxa.car.power.ICarPowerBinder`

| Код | Метод | Аргументы | Возврат | oneway | Реализация | Значения |
|---|---|---|---|---|---|---|
| 5 | `getBrightness` | `int type` | `int` | нет | PRESENT | type 1 главный экран |
| 6 | `setBrightness` | `int type, int brightness` | `boolean` | нет | PRESENT | type 1; 10..255 |
| 21 | `setScreenOn` | `-` | `boolean` | нет | PRESENT | включить экран |
| 22 | `setCarPowerModeWithDisplayID` | `int type, int modeId` | `void` | нет | PRESENT | type 1; modeId 18 погасить, 16 вернуть |

### BinderPool: `com.iflytek.autofly.mediarpc.v2.IBinderPool`

| Код | Метод | Аргументы | Возврат | oneway | Реализация | Значения |
|---|---|---|---|---|---|---|
| 1 | `queryBinder` | `int binderCode` | `IBinder` | нет | PRESENT | 10 IMediaPlayer, 1 IMediaCommon |

### MediaPlayer: `com.iflytek.autofly.mediarpc.v2.IMediaPlayer`

| Код | Метод | Аргументы | Возврат | oneway | Реализация | Значения |
|---|---|---|---|---|---|---|
| 1 | `playPrev` | `String mediaSource` | `boolean` | нет | PRESENT | mediaSource "51" текущий источник |
| 2 | `playNext` | `String mediaSource` | `boolean` | нет | PRESENT | "51" |
| 3 | `play` | `String mediaSource` | `boolean` | нет | PRESENT | "51" |
| 4 | `pause` | `String mediaSource` | `boolean` | нет | PRESENT | "51" |

### MediaCommon: `com.iflytek.autofly.mediarpc.v2.IMediaCommon`

| Код | Метод | Аргументы | Возврат | oneway | Реализация | Значения |
|---|---|---|---|---|---|---|
| 6 | `getPlayState` | `-` | `int` | нет | PRESENT | состояние плеера |
| 7 | `getCurrentAudio` | `-` | `MediaModel` | нет | PRESENT | MediaModel, может быть null |

## Значения перечислений

- `Area` (`AreaID`): FRONT=0, REAR=1, FRONT_LEFT=2, FRONT_RIGHT=3, REAR_LEFT=4, REAR_RIGHT=5, GLOBAL=24
- `Common` (`CommonState`): COMMON_STATE_OFF=1, COMMON_STATE_ON=2, COMMON_SUCCEED=3, COMMON_FAIL=4, NOT_ACTIVE=18, ACTIVE=19
- `Level` (`Level`): LEVEL_OFF=0, LEVEL_1=1, LEVEL_2=2, LEVEL_3=3, LEVEL_4=4, LEVEL_5=5, LEVEL_6=6, LEVEL_7=7, LEVEL_8=8
- `WindMode` (`HvacWindMode`): HVAC_FACE_MODE=0, HVAC_FACE_FOOT_MODE=1, HVAC_FOOT_MODE=2, HVAC_FOOT_DEFROST_MODE=3, HVAC_DEFROST_MODE=4
- `Circulation` (`HvacAirCirculation`): HVAC_AIR_INNER_CIRCULATION=1, HVAC_AIR_OUTSIDE_CIRCULATION=2, HVAC_AIR_AUTO_INNER_OUTSIDE_CIRCULATION=4
- `IonPopup` (`HvacIonPopupReq`): HVAC_ION_POPUP_REQ=0, HVAC_ION_POPUP_NO_REQ=1
- `Mirror` (`RearViewMirrorActionMode`): FOLD=1, UNFOLD=2
- `HeadLight` (`HeadLightMode`): NOT_ACTIVE=0, POSITION_LIGHT=1, LOW_BEAM=2, AUTO_LIGHT=3
- `SunShade` (`SunRoofShadeAction`): STOP=0, FULLY_CLOSE=1, FULLY_OPEN=4
- `Tailgate` (`TailgateSwitchSt`): PLG_STOP=0, PLG_OPEN=1, PLG_CLOSE=2
- `DoorLock` (`DoorLockState`): LOCK_DOOR=0, UN_LOCK_DOOR=1
- `DriveMode` (`DriveModeState`): SPORT_MODE=2, NORMAL_MODE=4, ECO_MODE=5
- `AutoHold` (`AutoHoldState`): OFF=0, ON=1, STANDBY=2, FAILURE=3
- `Gear` (`GearMode`): OFF=0, D=1, P=2, R=3, N=4
- `SpeedValid` (`ValidStatus`): NOT_VALID=0, VALID=1
- `Button` (`ButtonState`): RELEASE=0, PRESS=1
- Цвета подсветки: желтый=COLOR_9, голубой=COLOR_26, синий=COLOR_22, зеленый=COLOR_31, красный=COLOR_15, фиолетовый=COLOR_19, розовый=COLOR_3, белый=COLOR_1, оранжевый=COLOR_12

## Откуда единицы измерения

Из кода двух штатных программ прошивки: `CarAdapterService.apk` (что сервис делает с аргументом) и `SYVoiceCtrl.apk` (что передаёт штатный исполнитель голосовых команд).

- Температура: сервис считает `t = b / 2 + 18`, штатный голос передаёт `(t*100 - 1800) / 50`. Ниже 18 и выше 32 градусов шкалы нет.
- Окно: выше 190 полностью открыто, 0 закрыто, между ними `(p + 10) / 20 + 3`, то есть шаг 10 %.
- Шторка: на этой модели сервис идёт через CAN, где действие `RECALL_TARGET_POSITION` превращается в -1. Процент Той выполняет сам: пуск, чтение положения, стоп.
- Сиденья: на CAN сервис принимает только FRONT_LEFT и FRONT_RIGHT, задние места отвечают ошибкой.
- Ответ `int`: COMMON_SUCCEED=3 принято, остальное отказ. Ошибки связи: -9001..-9004.

На живой машине эти вызовы ещё не проверялись.
