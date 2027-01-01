#!/usr/bin/env python3
"""Карта AIDL для Тоя: берёт коды только из aidl_contracts.json и пишет два файла.

  python android/tools/aidl_map.py --contracts D:/aaos_prep/aidl_contracts.json
  python android/tools/aidl_map.py --contracts ... --check     # сверить, ничего не писать

На выходе AIDL_VERIFIED_MAP.md (для людей) и car/Aidl.kt (для сборки). Руками их не правят.
"""
import argparse
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
KT = ROOT / 'android/app/src/main/java/ru/bz3x/assistant/car/Aidl.kt'
MD = ROOT / 'AIDL_VERIFIED_MAP.md'
CONTRACTS = 'D:/aaos_prep/aidl_contracts.json'

BANNED_INTERFACES = {'com.syncore.space.caradapter.ICarAdapterService'}
BANNED_METHODS = {('gxa.car.power.ICarPowerBinder', 'reboot'),
                  ('gxa.car.power.ICarPowerBinder', 'setBrightnessState')}
# Пометка EMPTY в исходном JSON ошибочна: скрипт разбора не засчитал работой возврат полей.
# В байткоде CarAdapterServiceImpl.getCarAdapterService стоит switch по имени, 27 веток возвращают подсервисы.
FALSE_EMPTY = {('com.gxa.lib.caradapter.ICarAdapterService', 'getCarAdapterService'):
               'switch по имени на 27 веток, каждая возвращает поле с готовым подсервисом'}

# группа -> (сервис в JSON, подсервис или None, интерфейс или None, {метод: пояснение к значениям})
PICK = [
    ('HardKey', 'hardkey', None, 'gxa.car.hardkey.IHardKeyPolicyManager', {
        'addKeyEventCallBack': 'короткое нажатие; сцены 509 и 545',
        'removeKeyEventCallBack': 'снять короткое',
        'addLongPressCallBack': 'длинное нажатие; сцены 509 и 545',
        'removeLongPressCallBack': 'снять длинное',
        'isRegisteredScene': 'список номеров сцен строками; true, если занята'}),
    ('KeyCallback', 'hardkey', None, 'gxa.car.hardkey.IKeyEventCallback', {
        'onKeyEvent': 'реализует Той', 'onKeyLongPress': 'реализует Той'}),
    ('Root', 'adapter', None, 'com.gxa.lib.caradapter.ICarAdapterService', {
        'getCarAdapterService': 'имя подсервиса строкой; null для незнакомого'}),
    ('HvacAdapter', 'adapter', 'hvac_adapter', None, {
        'setVrHvacSwitch': 'area FRONT; COMMON_STATE_ON / COMMON_STATE_OFF',
        'setVrHvacACSwitch': 'area FRONT; COMMON_STATE_ON / OFF',
        'setVrHvacAutoSwitch': 'area FRONT; COMMON_STATE_ON / OFF',
        'setVrHvacSyncSwitch': 'COMMON_STATE_ON / OFF',
        'setVrHvacTemperature': 'byte = (°C - 18) * 2; FRONT_LEFT водитель, FRONT_RIGHT пассажир',
        'setVrHvacWindSpeed': 'area FRONT; LEVEL_1..LEVEL_7',
        'setVrHvacWindMode': 'area FRONT; FACE, FACE_FOOT, FOOT, FOOT_DEFROST, DEFROST',
        'setVrDefrostSwitch': 'FRONT лобовое, REAR заднее стекло и зеркала; COMMON_STATE_ON / OFF',
        'setVrHvacAirCirculationMode': 'INNER рециркуляция, OUTSIDE свежий воздух, AUTO',
        'setVrHvacIonSwitch': 'ионизатор; COMMON_STATE_ON / OFF',
        'setPm25CleanReq': 'HVAC_ION_POPUP_REQ=0 запустить очистку, HVAC_ION_POPUP_NO_REQ=1 убрать',
        'getHvacSwitchState': 'чтение для проверки результата',
        'getHvacTemperature': '°C, float', 'getHvacWindSpeed': 'уровень вентилятора',
        'getHvacAcSt': 'чтение A/C'}),
    ('Hvac', 'adapter', 'hvac', None, {
        'setHvacSyncState': 'boolean; запасной путь, если setVrHvacSyncSwitch отказал',
        'getHvacSyncState': 'чтение синхронизации'}),
    ('SeatAdapter', 'adapter', 'seat_control_adapter', None, {
        'setHvacSeatHeatingLevel': 'FRONT_LEFT / FRONT_RIGHT; LEVEL_OFF, LEVEL_1..3',
        'setHvacSeatVentilatingLevel': 'FRONT_LEFT / FRONT_RIGHT; LEVEL_OFF, LEVEL_1..3',
        'getHvacSeatHeatingLevel': 'чтение подогрева', 'getHvacSeatVentilatingLevel': 'чтение вентиляции'}),
    ('BodyAdapter', 'adapter', 'body_accessories_adapter', None, {
        'setSteerHeatState': 'COMMON_STATE_ON / OFF', 'getSteerHeatState': 'чтение обогрева руля',
        'setRearviewMirrorDeployment': 'FOLD / UNFOLD',
        'setRearviewMirrorAntiGlare': 'ACTIVE=19 включить, NOT_ACTIVE=18 выключить; COMMON_STATE_ON сервис понимает как «выключить»',
        'setEnIALUserCfg': 'фоновая подсветка; COMMON_STATE_ON / OFF', 'getEnIALUserCfg': 'чтение подсветки',
        'setEnIALUserDefColor': 'номер цвета COLOR_n, таблица ниже',
        'setEnIALBrightnessLevel': 'LEVEL_1..LEVEL_8',
        'setHeadLightMode': 'NOT_ACTIVE, POSITION_LIGHT, LOW_BEAM, AUTO_LIGHT',
        'setPhoneChargeOnAir': 'COMMON_STATE_ON / OFF'}),
    ('DoorAdapter', 'adapter', 'door_control_adapter', None, {
        'setWindowPos': 'float 0 закрыто .. 200 открыто, шаг 0,5 %',
        'getWindowPos': 'чтение положения', 'setMultiDirectionalWindowPos': 'float 0..200 и массив зон',
        'setSunShadeOperation': 'FRONT; STOP, FULLY_CLOSE, FULLY_OPEN; третий аргумент сервис на CAN не использует',
        'getSunShadePosition': 'байт положения; 255 и отрицательные значат «нет данных»',
        'setTailgateSwitchSt': 'PLG_OPEN, PLG_CLOSE, PLG_STOP',
        'setAllDoorLockState': 'LOCK_DOOR, UN_LOCK_DOOR', 'getAllDoorLockState': 'чтение замков'}),
    ('CarbinAdapter', 'adapter', 'carbin_adapter', None, {
        'unLockPowerFillerCap': 'открыть лючок зарядки', 'getPowerFillerCapSt': 'чтение лючка',
        'getTailgateOpenStatus': 'чтение багажника'}),
    ('IntelligentAdapter', 'adapter', 'intelligent_setting_adapter', None, {
        'recallFLSeatMemory': 'byte 1..3, память сиденья водителя'}),
    ('Cabin', 'adapter', 'cabin', None, {
        'setVrRoomLampReq': '2 включить, 1 выключить: те же числа в то же свойство 557846613 пишет штатный голос'}),
    ('Avm', 'adapter', 'avm', None, {
        'setAvmVRSvmSwitch': '2 показать, 1 убрать: по соседним VR-свойствам, на машине сверить чтением getAvmDisplaySt',
        'getAvmDisplaySt': 'чтение показа камер'}),
    ('ChassisAdapter', 'adapter', 'chassis_control_adapter', None, {
        'getInstrumentCarSpeed': 'км/ч; при пустом свойстве сервис отвечает 0, одному нулю верить нельзя',
        'getCarSpeedVd': 'VALID=1: скорость достоверна', 'getCarGearMode': 'передача; P=2 стоянка',
        'getTirePressure': 'зона колеса, float',
        'setDriveModeCurrent': 'ECO_MODE, NORMAL_MODE, SPORT_MODE', 'getDriveModeCurrent': 'чтение режима',
        'setEnergyRecoverLevel': '2 слабая, 3 средняя, 100 сильная, 101 выкл: числа штатного голоса',
        'getEnergyRecoverLevel': 'чтение рекуперации',
        'setAvhSoftSwitch': 'PRESS: нажать кнопку Auto Hold (переключатель)',
        'getAvhSoftSwitch': 'чтение Auto Hold'}),
    ('General', 'adapter', 'general', None, {'getClusterVehicleRangeMileage': 'запас хода, км'}),
    ('DriveModeAdapter', 'adapter', 'drive_mode_adapter', None, {'getDriveModeBattDisp': 'заряд батареи, %'}),
    ('ClusterAdapter', 'adapter', 'cluster_adapter', None, {'getTotalMileage': 'пробег, км'}),
    ('Power', 'power', None, 'gxa.car.power.ICarPowerBinder', {
        'getBrightness': 'type 1 главный экран', 'setBrightness': 'type 1; 10..255',
        'setScreenOn': 'включить экран',
        'setCarPowerModeWithDisplayID': 'type 1; modeId 18 погасить, 16 вернуть'}),
    ('BinderPool', 'media', None, 'com.iflytek.autofly.mediarpc.v2.IBinderPool', {
        'queryBinder': '10 IMediaPlayer, 1 IMediaCommon'}),
    ('MediaPlayer', 'media', None, 'com.iflytek.autofly.mediarpc.v2.IMediaPlayer', {
        'playPrev': 'mediaSource "51" текущий источник', 'playNext': '"51"', 'play': '"51"', 'pause': '"51"'}),
    ('MediaCommon', 'media', None, 'com.iflytek.autofly.mediarpc.v2.IMediaCommon', {
        'getPlayState': 'состояние плеера', 'getCurrentAudio': 'MediaModel, может быть null'}),
]

RETURN = '<возврат>'
# объект Kotlin -> (группа, метод, тип аргумента, None если он один, RETURN для ответа), какие имена взять
ENUMS = [
    ('Area', ('DoorAdapter', 'setWindowPos', 'AreaID'), ['FRONT', 'REAR', 'FRONT_LEFT', 'FRONT_RIGHT', 'REAR_LEFT', 'REAR_RIGHT', 'GLOBAL']),
    ('Common', ('HvacAdapter', 'setVrHvacSwitch', 'CommonState'), ['COMMON_STATE_OFF', 'COMMON_STATE_ON', 'COMMON_SUCCEED', 'COMMON_FAIL', 'NOT_ACTIVE', 'ACTIVE']),
    ('Level', ('SeatAdapter', 'setHvacSeatHeatingLevel', 'Level'), ['LEVEL_OFF'] + ['LEVEL_%d' % i for i in range(1, 9)]),
    ('WindMode', ('HvacAdapter', 'setVrHvacWindMode', 'HvacWindMode'), ['HVAC_FACE_MODE', 'HVAC_FACE_FOOT_MODE', 'HVAC_FOOT_MODE', 'HVAC_FOOT_DEFROST_MODE', 'HVAC_DEFROST_MODE']),
    ('Circulation', ('HvacAdapter', 'setVrHvacAirCirculationMode', 'HvacAirCirculation'), ['HVAC_AIR_INNER_CIRCULATION', 'HVAC_AIR_OUTSIDE_CIRCULATION', 'HVAC_AIR_AUTO_INNER_OUTSIDE_CIRCULATION']),
    ('IonPopup', ('HvacAdapter', 'setPm25CleanReq', None), ['HVAC_ION_POPUP_REQ', 'HVAC_ION_POPUP_NO_REQ']),
    ('Mirror', ('BodyAdapter', 'setRearviewMirrorDeployment', None), ['FOLD', 'UNFOLD']),
    ('HeadLight', ('BodyAdapter', 'setHeadLightMode', None), ['NOT_ACTIVE', 'POSITION_LIGHT', 'LOW_BEAM', 'AUTO_LIGHT']),
    ('SunShade', ('DoorAdapter', 'setSunShadeOperation', 'SunRoofShadeAction'), ['STOP', 'FULLY_CLOSE', 'FULLY_OPEN']),
    ('Tailgate', ('DoorAdapter', 'setTailgateSwitchSt', None), ['PLG_STOP', 'PLG_OPEN', 'PLG_CLOSE']),
    ('DoorLock', ('DoorAdapter', 'setAllDoorLockState', None), ['LOCK_DOOR', 'UN_LOCK_DOOR']),
    ('DriveMode', ('ChassisAdapter', 'setDriveModeCurrent', None), ['SPORT_MODE', 'NORMAL_MODE', 'ECO_MODE']),
    ('AutoHold', ('ChassisAdapter', 'getAvhSoftSwitch', RETURN), ['OFF', 'ON', 'STANDBY', 'FAILURE']),
    ('Gear', ('ChassisAdapter', 'getCarGearMode', RETURN), ['OFF', 'D', 'P', 'R', 'N']),
    ('SpeedValid', ('ChassisAdapter', 'getCarSpeedVd', RETURN), ['NOT_VALID', 'VALID']),
    ('Button', ('ChassisAdapter', 'setAvhSoftSwitch', None), ['RELEASE', 'PRESS']),
]
COLORS = {'желтый': 9, 'голубой': 26, 'синий': 22, 'зеленый': 31, 'красный': 15,
          'фиолетовый': 19, 'розовый': 3, 'белый': 1, 'оранжевый': 12}


def fail(text):
    sys.exit('ОШИБКА: ' + text)


def collect(data):
    """[(группа, подсервис, дескриптор, [метод JSON], {имя: пояснение})] с фильтром безопасности."""
    out = []
    for group, service, sub, itf, names in PICK:
        s = data['services'][service]
        itf = itf or s['subservices'][sub]['interface']
        if itf in BANNED_INTERFACES:
            fail('запрещённый интерфейс ' + itf)
        methods = s['interfaces'][itf]['methods']
        rows = []
        for name in names:
            hit = [m for m in methods if m['method_name'] == name]
            if len(hit) != 1:
                fail('%s.%s: найдено %d' % (itf, name, len(hit)))
            m = hit[0]
            if (itf, name) in BANNED_METHODS:
                fail('запрещённый метод %s.%s' % (itf, name))
            impl = m.get('implementation')
            if impl == 'EMPTY' and (itf, name) not in FALSE_EMPTY:
                fail('пустой метод %s.%s' % (itf, name))
            if impl is None and group != 'KeyCallback':
                fail('нет сведений о реализации %s.%s' % (itf, name))
            rows.append(m)
        out.append((group, sub, itf, rows, names))
    return out


def enum_of(picked, group, method, want):
    rows = next(r for g, _, _, r, _ in picked if g == group)
    m = next(x for x in rows if x['method_name'] == method)
    ev = m.get('enum_values') or {}
    if want == RETURN:
        return ev['return']['enum'], ev['return']['values']
    found = [v for v in (ev.get('args') or {}).values() if v and v.get('enum')]
    found = [v for v in found if want is None or v['enum'].split('.')[-1] == want]
    if len({v['enum'] for v in found}) != 1:
        fail('%s.%s: не один тип перечисления: %s' % (group, method, [v['enum'] for v in found]))
    return found[0]['enum'], found[0]['values']


def camel(s):
    return s[0].upper() + s[1:]


def kotlin(picked, data):
    L = ['package ru.bz3x.assistant.car', '',
         '/* Файл собран скриптом android/tools/aidl_map.py из aidl_contracts.json. Руками не править. */', '',
         '/** Один вызов Binder: дескриптор, код, признак oneway. */',
         'class Rpc(val descriptor: String, val code: Int, val oneway: Boolean, val name: String)', '',
         'object Aidl {']
    for group, sub, itf, rows, _ in picked:
        L.append('    object %s {' % group)
        L.append('        const val DESCRIPTOR = "%s"' % itf)
        if sub:
            L.append('        const val SUB = "%s"' % sub)
        for m in rows:
            L.append('        val %s = Rpc(DESCRIPTOR, %d, %s, "%s")' % (
                m['method_name'], m['transaction_code'], 'true' if m['oneway'] else 'false', m['method_name']))
        L += ['    }', '']
    for name, (g, meth, want), keys in ENUMS:
        enum, values = enum_of(picked, g, meth, want)
        L.append('    /** %s, по номеру */' % enum)
        L.append('    object %s {' % name)
        for k in keys:
            if k not in values:
                fail('%s нет в %s' % (k, enum))
            L.append('        const val %s = %d' % (k, values[k]))
        L += ['    }', '']
    _, values = enum_of(picked, 'BodyAdapter', 'setEnIALUserDefColor', None)
    L.append('    /** Цвета фоновой подсветки: номера COLOR_n штатного голоса */')
    L.append('    val COLORS = mapOf(')
    for c, n in COLORS.items():
        L.append('        "%s" to %d,' % (c, values['COLOR_%d' % n]))
    L += ['    )', '}', '']
    return '\n'.join(L)


def markdown(picked, data):
    n = sum(len(r) for _, _, _, r, _ in picked)
    L = ['# AIDL_VERIFIED_MAP', '',
         'Файл собран `android/tools/aidl_map.py` из `aidl_contracts.json`. Kotlin-код берёт коды только отсюда, через `car/Aidl.kt` из того же скрипта.', '',
         'Методов: %d. Пустых (`EMPTY`) среди них нет, кроме одной ошибочной пометки, разобранной ниже.' % n, '',
         '## Запрещено', '',
         '- `com.syncore.space.caradapter.ICarAdapterService`: в прошивке не реализован.',
         '- `ICarPowerBinder.reboot` (#9) и `setBrightnessState` (#8): перезагрузка и перевод экрана в DISPLAY_OFF.',
         '- Любой метод с `implementation == "EMPTY"`.', '',
         '## Ошибочная пометка EMPTY', '']
    for (i, m), why in FALSE_EMPTY.items():
        L.append('- `%s.%s`: %s. Проверено по байткоду CarAdapterService.apk.' % (i, m, why))
    L += ['', '## Привязка', '', '| Сервис | Компонент | Action |', '|---|---|---|']
    for s in ('hardkey', 'adapter', 'power', 'media'):
        v = data['services'][s]
        L.append('| %s | `%s` | `%s` |' % (s, v['component'], v['bind'].get('action')))
    L += ['', '## Методы', '']
    for group, sub, itf, rows, notes in picked:
        L += ['### %s: `%s`%s' % (group, itf, ', подсервис `%s`' % sub if sub else ''), '',
              '| Код | Метод | Аргументы | Возврат | oneway | Реализация | Значения |', '|---|---|---|---|---|---|---|']
        for m in rows:
            args = ', '.join('%s %s' % (t.split('.')[-1], a) for t, a in zip(m['arg_types'], m['arg_names']))
            impl = m.get('implementation') or 'реализует Той'
            if impl == 'EMPTY':
                impl = 'есть, см. выше'
            L.append('| %d | `%s` | `%s` | `%s` | %s | %s | %s |' % (
                m['transaction_code'], m['method_name'], args or '-', m['return_type'].split('.')[-1],
                'да' if m['oneway'] else 'нет', impl, notes[m['method_name']]))
        L.append('')
    L += ['## Значения перечислений', '']
    for name, (g, meth, want), keys in ENUMS:
        enum, values = enum_of(picked, g, meth, want)
        L.append('- `%s` (`%s`): %s' % (name, enum.split('.')[-1], ', '.join('%s=%d' % (k, values[k]) for k in keys)))
    L += ['- Цвета подсветки: ' + ', '.join('%s=COLOR_%d' % x for x in COLORS.items()), '',
          '## Откуда единицы измерения', '',
          'Из кода двух штатных программ прошивки: `CarAdapterService.apk` (что сервис делает с аргументом) и `SYVoiceCtrl.apk` (что передаёт штатный исполнитель голосовых команд).', '',
          '- Температура: сервис считает `t = b / 2 + 18`, штатный голос передаёт `(t*100 - 1800) / 50`. Ниже 18 и выше 32 градусов шкалы нет.',
          '- Окно: выше 190 полностью открыто, 0 закрыто, между ними `(p + 10) / 20 + 3`, то есть шаг 10 %.',
          '- Шторка: на этой модели сервис идёт через CAN, где действие `RECALL_TARGET_POSITION` превращается в -1. Процент Той выполняет сам: пуск, чтение положения, стоп.',
          '- Сиденья: на CAN сервис принимает только FRONT_LEFT и FRONT_RIGHT, задние места отвечают ошибкой.',
          '- Ответ `int`: COMMON_SUCCEED=3 принято, остальное отказ. Ошибки связи: -9001..-9004.', '',
          'На живой машине эти вызовы ещё не проверялись.', '']
    return '\n'.join(L)


def main():
    p = argparse.ArgumentParser()
    p.add_argument('--contracts', default=CONTRACTS)
    p.add_argument('--check', action='store_true')
    a = p.parse_args()
    data = json.loads(Path(a.contracts).read_text(encoding='utf-8'))
    picked = collect(data)
    files = {KT: kotlin(picked, data), MD: markdown(picked, data)}
    if a.check:
        bad = [str(f) for f, t in files.items() if not f.exists() or f.read_text(encoding='utf-8') != t]
        if bad:
            fail('расходится с JSON: ' + ', '.join(bad))
    else:
        for f, t in files.items():
            f.parent.mkdir(parents=True, exist_ok=True)
            f.write_text(t, encoding='utf-8', newline='\n')
    print('методов %d, интерфейсов %d, перечислений %d: %s' % (
        sum(len(x[3]) for x in picked), len(picked), len(ENUMS), 'сверено' if a.check else 'записано'))


if __name__ == '__main__':
    main()
