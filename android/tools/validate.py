#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Статическая проверка Тоя v2 без Gradle: ошибка видна за секунды, а не после сборки APK.

  python android/tools/validate.py                                   то же, что в Actions
  python android/tools/validate.py --contracts aidl_contracts.json   ещё и сверка кодов с исходной выпиской
  python android/tools/validate.py --classes <папка .class>          ещё и проверка вызовов Android по байткоду

Нет файла выписки, Node или SDK: соответствующая проверка пропускается, и об этом написано. Код 1: есть ошибки.
"""
import argparse
import glob
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
APP = os.path.join(ROOT, 'android', 'app')
MAIN, TEST = os.path.join(APP, 'src', 'main'), os.path.join(APP, 'src', 'test')
PKG, MAX_API = 'ru.bz3x.assistant', 30
NS = '{http://schemas.android.com/apk/res/android}'
REMOVED = ['Ear', 'Mouth', 'Brain', 'Hands', 'Router', 'CarApi', 'Words']
CAR_PACKAGES = {'com.gxa.car.hardkey', 'com.gxa.appservice.caradapter', 'com.gxa.car.power', 'com.gxa.service.mediacenterservice'}
DEPENDENCIES = {'testImplementation("junit:junit:4.13.2")'}
# Описание в AIDL_VERIFIED_MAP.md: пометка EMPTY у этого метода ошибочна.
FALSE_EMPTY = {('com.gxa.lib.caradapter.ICarAdapterService', 'getCarAdapterService')}
BANNED = {'com.syncore.space.caradapter.ICarAdapterService': None, 'gxa.car.power.ICarPowerBinder': {'reboot', 'setBrightnessState'}}
errors, notes = [], []


def err(text):
    errors.append(text)


def read(path):
    with open(path, encoding='utf-8') as f:
        return f.read()


def rel(path):
    return os.path.relpath(path, ROOT).replace('\\', '/')


def kotlin_code(text):
    """Код без комментариев и содержимого строк. Вставки ${...} остаются кодом. Возвращает (код, ошибка)."""
    out, i, n, stack = [], 0, len(text), []
    while i < n:
        mode = stack[-1] if stack else None
        if mode in ('"', '"""'):
            if text.startswith(mode, i) and not (mode == '"""' and text.startswith('""""', i)):
                stack.pop()
                out.append('"')
                i += len(mode)
            elif mode == '"' and text[i] == '\\':
                i += 2
            elif text.startswith('${', i):
                stack.append('{')
                out.append('{')
                i += 2
            elif mode == '"' and text[i] == '\n':
                return ''.join(out), 'строка не закрыта, строка файла %d' % (text.count('\n', 0, i) + 1)
            else:
                out.append('\n' if text[i] == '\n' else '')
                i += 1
            continue
        if text.startswith('//', i):
            i = text.find('\n', i) if '\n' in text[i:] else n
        elif text.startswith('/*', i):
            depth, j = 1, i + 2
            while depth and j < n:
                depth += text.startswith('/*', j) - text.startswith('*/', j)
                j += 2 if text[j:j + 2] in ('/*', '*/') else 1
            if depth:
                return ''.join(out), 'комментарий не закрыт'
            out.append('\n' * text.count('\n', i, j))
            i = j
        elif text[i] == "'":
            j = i + (3 if text[i + 1] != '\\' else text.index("'", i + 3) - i + 1 if text[i + 2] == 'u' else 4)
            out.append("' '")
            i = j
        elif text[i] == '"':
            q = '"""' if text.startswith('"""', i) else '"'
            stack.append(q)
            out.append('"')
            i += len(q)
        else:
            c = text[i]
            if c in '([{':
                stack.append(c)
            elif c in ')]}':
                if not stack or stack.pop() != {')': '(', ']': '[', '}': '{'}[c]:
                    return ''.join(out), 'лишняя скобка %s, строка файла %d' % (c, text.count('\n', 0, i) + 1)
            out.append(c)
            i += 1
    return ''.join(out), 'не закрыто: ' + stack[-1] if stack else None


def check_kotlin(api):
    files = [p for d in (MAIN, TEST) for p in glob.glob(os.path.join(d, 'java', '**', '*.kt'), recursive=True)]
    code, declared = {}, {}
    for p in files:
        code[p], problem = kotlin_code(read(p))
        if problem:
            err('%s: %s' % (rel(p), problem))
        base = MAIN if p.startswith(MAIN) else TEST
        want = os.path.dirname(os.path.relpath(p, os.path.join(base, 'java'))).replace(os.sep, '.')
        got = re.search(r'^package\s+([\w.]+)', code[p], re.M)
        if not got or got[1] != want:
            err('%s: package %s, а папка %s' % (rel(p), got and got[1], want))
        for name in re.findall(r'^\s*(?:(?:private|internal|public|data|sealed|enum|abstract|open|inline|const|override|annotation|fun|operator|suspend|infix|tailrec)\s+)*(?:class|object|interface|typealias|fun|val|var)\s+(?:<[^>]+>\s*)?(?:[\w<>?., ]+\.)?(\w+)', code[p], re.M):
            declared.setdefault(want, set()).add(name)
    gone = re.compile(r'(?<![\w.])(%s)(?=\s*[.(:]|\s*\?)' % '|'.join(REMOVED))
    for p in files:
        for name in sorted({m for m in gone.findall(code[p])} - set().union(*declared.values())):
            err('%s: ссылка на удалённый класс %s' % (rel(p), name))
        if 'k2fsa' not in p and re.search(r'\bTODO\b|\bFIXME\b', read(p)):
            err('%s: TODO в сданном коде' % rel(p))
        for imp in re.findall(r'^import\s+([\w.]+)', code[p], re.M):
            if imp.startswith(PKG + '.'):
                pack, _, name = imp.rpartition('.')
                outer, _, inner = pack.rpartition('.')
                if name not in declared.get(pack, ()) and name != 'R' and not (inner in declared.get(outer, ())):
                    err('%s: нет класса для import %s' % (rel(p), imp))
            elif imp.startswith('android.') and api and not imp.startswith('android.car.'):
                for cut in (imp, imp.rpartition('.')[0]):
                    parts = cut.split('.')
                    k = next((i for i, x in enumerate(parts) if x[:1].isupper()), None)
                    cls = api.get('/'.join(parts[:k] + ['$'.join(parts[k:])])) if k is not None else None
                    if cls:
                        if cls['since'] > MAX_API:
                            err('%s: %s появился в API %d' % (rel(p), imp, cls['since']))
                        break
                else:
                    err('%s: в Android нет %s' % (rel(p), imp))
    return 'Kotlin: файлов %d, пакеты, скобки, импорты%s' % (len(files), ' и API импортов' if api else '')


# ---------- Android API ----------

def load_api():
    homes = [os.environ.get(k) for k in ('ANDROID_HOME', 'ANDROID_SDK_ROOT')] + ['D:/bz3x-perenos/toolchain/android-sdk']
    found = [p for h in homes if h for p in glob.glob(os.path.join(h, 'platforms', 'android-*', 'data', 'api-versions.xml'))]
    found = [p for p in found if re.search(r'android-(\d+)[\\/]', p) and int(re.search(r'android-(\d+)[\\/]', p)[1]) >= 34]
    if not found:
        notes.append('Android SDK нет: импорты android.* по API не сверялись')
        return None
    api = {}
    for c in ET.parse(sorted(found)[0]).getroot().iter('class'):
        since = int(c.get('since', '1').split('.')[0])
        api[c.get('name')] = {'since': since, 'up': [e.get('name') for e in c if e.tag in ('extends', 'implements')],
                              'own': {(e.tag, e.get('name')): int((e.get('since') or str(since)).split('.')[0]) for e in c if e.tag in ('method', 'field')}}
    return api


def constant_pool(data):
    n, at, pool, i = struct.unpack('>H', data[8:10])[0], 10, {}, 1
    while i < n:
        tag = data[at]
        if tag == 1:
            size = struct.unpack('>H', data[at + 1:at + 3])[0]
            pool[i] = data[at + 3:at + 3 + size].decode('utf-8', 'replace')
            at += 3 + size
        elif tag in (7, 8, 16, 19, 20):
            pool[i] = (tag, struct.unpack('>H', data[at + 1:at + 3])[0])
            at += 3
        elif tag == 15:
            at += 4
        elif tag in (3, 4):
            at += 5
        elif tag in (5, 6):
            at += 9
            i += 1
        else:
            pool[i] = (tag,) + struct.unpack('>HH', data[at + 1:at + 5])
            at += 5
        i += 1
    return pool


def check_bytecode(folder, api):
    """Каждый вызов и поле android.* в собранных классах существует и появился не позже API 30."""
    def since(cls, kind, name, seen=()):
        c = api.get(cls)
        if not c or cls in seen:
            return None
        if (kind, name) in c['own']:
            return max(c['own'][(kind, name)], c['since'])
        found = [s for s in (since(u, kind, name, (*seen, cls)) for u in c['up']) if s]
        return min(found) if found else None
    calls, files = set(), glob.glob(os.path.join(folder, '**', '*.class'), recursive=True)
    for p in files:
        with open(p, 'rb') as f:
            pool = constant_pool(f.read())
        for v in pool.values():
            if isinstance(v, tuple) and v[0] in (9, 10, 11):
                cls = pool[pool[v[1]][1]]
                _, name, kind = pool[v[2]]
                if cls.startswith('android/') and not cls.startswith('android/car/'):
                    calls.add((cls, 'field' if v[0] == 9 else 'method', pool[name] + ('' if v[0] == 9 else pool[kind]), os.path.basename(p)))
    for cls, kind, name, where in sorted(calls):
        s = since(cls, kind, name)
        if s is None and cls in api:
            err('%s: в Android нет %s.%s' % (where, cls, name))
        elif s is None or s > MAX_API:
            err('%s: %s.%s: %s' % (where, cls, name, 'класса нет в SDK' if s is None else 'API %d' % s))
    if not files:
        err('В %s нет .class' % folder)
    return 'Байткод: классов %d, разных обращений к Android %d, все не новее API %d' % (len(files), len({c[:3] for c in calls}), MAX_API)


# ---------- таблицы машины ----------

def kotlin_rpcs():
    """[(интерфейс, код, oneway, метод)] из Aidl.kt."""
    out, itf = [], None
    for line in read(os.path.join(MAIN, 'java', *PKG.split('.'), 'car', 'Aidl.kt')).splitlines():
        m = re.search(r'const val DESCRIPTOR = "([\w.]+)"', line)
        itf = m[1] if m else itf
        m = re.search(r'val (\w+) = Rpc\(DESCRIPTOR, (\d+), (true|false), "(\w+)"\)', line)
        if m:
            if m[1] != m[4]:
                err('Aidl.kt: имя %s и метод %s разошлись' % (m[1], m[4]))
            out.append((itf, int(m[2]), m[3] == 'true', m[4]))
    return out


def check_aidl(contracts):
    rows = kotlin_rpcs()
    table, itf = set(), None
    for line in read(os.path.join(ROOT, 'AIDL_VERIFIED_MAP.md')).splitlines():
        m = re.match(r'### [\w ]+: `([\w.]+)`', line)
        itf = m[1] if m else itf
        m = re.match(r'\| (\d+) \| `(\w+)` \|', line)
        if m and itf:
            cells = [c.strip() for c in re.split(r'(?<!\\)\|', line)]
            table.add((itf, int(m[1]), cells[5] == 'да', m[2]))
    if set(rows) != table:
        err('Aidl.kt и AIDL_VERIFIED_MAP.md расходятся: %s' % sorted(set(rows) ^ table)[:4])
    for itf, _, _, name in rows:
        if itf in BANNED and (BANNED[itf] is None or name in BANNED[itf]):
            err('Запрещённый метод в Aidl.kt: %s.%s' % (itf, name))
    for p in glob.glob(os.path.join(MAIN, 'java', '**', '*.kt'), recursive=True):
        text = read(p)
        if not p.endswith('Aidl.kt') and re.search(r'\bRpc\(\s*(?!val)["\w]', text):
            err('%s: вызов Binder мимо таблицы Aidl.kt' % rel(p))
    text = 'AIDL: методов %d, Kotlin и выписка совпадают' % len(rows)
    if not contracts or not os.path.isfile(contracts):
        notes.append('Файла aidl_contracts.json нет: коды сверены только с AIDL_VERIFIED_MAP.md')
        return text
    base, bad = {}, 0
    with open(contracts, encoding='utf-8') as f:
        for s in json.load(f)['services'].values():
            for itf, body in s['interfaces'].items():
                for m in body['methods']:
                    base.setdefault((itf, m['method_name']), []).append(m)
    for itf, code, oneway, name in rows:
        hit = base.get((itf, name), [])
        if {(m['transaction_code'], bool(m['oneway'])) for m in hit} != {(code, oneway)}:
            err('%s.%s: в Kotlin код %d, в выписке %s' % (itf, name, code, [(m['transaction_code'], m['oneway']) for m in hit]))
            bad += 1
        if any(m.get('implementation') == 'EMPTY' for m in hit) and (itf, name) not in FALSE_EMPTY:
            err('%s.%s: метод пустой (EMPTY)' % (itf, name))
            bad += 1
    return text + ', с aidl_contracts.json расхождений %d, пустых методов 0' % bad if not bad else text


# ---------- манифест и ресурсы ----------

def check_manifest():
    root = ET.parse(os.path.join(MAIN, 'AndroidManifest.xml')).getroot()
    app, n = root.find('application'), 0
    for tag in ('activity', 'service', 'receiver', 'provider'):
        for c in app.findall(tag):
            n += 1
            name = c.get(NS + 'name')
            full = PKG + name if name.startswith('.') else name
            path, cls = os.path.join(MAIN, 'java', *full.split('.')[:-1]), full.split('.')[-1]
            if not any(re.search(r'\bclass %s\b' % cls, read(p)) for p in glob.glob(os.path.join(path, '*.kt'))):
                err('Манифест: нет класса %s' % full)
            if c.get(NS + 'exported') is None:
                err('Манифест: у %s не указан exported' % name)
    for name in ('.ConfigReceiver', '.StatusReceiver'):
        r = next((x for x in app.findall('receiver') if x.get(NS + 'name') == name), None)
        if r is None or r.get(NS + 'permission') != 'android.permission.DUMP':
            err('Манифест: %s без права DUMP' % name)
    if not any(x.get(NS + 'name') == '.BootReceiver' for x in app.findall('receiver')):
        err('Манифест: нет BootReceiver')
    # Микрофон и координаты служба получает в фоне, только если оба типа названы здесь.
    voice = next((x for x in app.findall('service') if x.get(NS + 'name') == '.VoiceService'), None)
    if voice is None or set((voice.get(NS + 'foregroundServiceType') or '').split('|')) != {'microphone', 'location'}:
        err('Манифест: у VoiceService нужен foregroundServiceType="microphone|location"')
    have = {p.get(NS + 'name') for q in root.findall('queries') for p in q.findall('package')}
    if not CAR_PACKAGES <= have:
        err('Манифест: в <queries> нет %s' % sorted(CAR_PACKAGES - have))
    res, values = {}, 0
    for p in glob.glob(os.path.join(MAIN, 'res', '*', '*')):
        kind = os.path.basename(os.path.dirname(p)).split('-')[0]
        if p.endswith('.xml'):
            try:
                x = ET.parse(p).getroot()
            except ET.ParseError as e:
                err('%s: %s' % (rel(p), e))
                continue
            if kind == 'values':
                for v in x:
                    res.setdefault(v.tag, set()).add(v.get('name'))
                    values += 1
        if kind != 'values':
            res.setdefault(kind, set()).add(os.path.basename(p).split('.')[0])
    used = set()
    for p in [os.path.join(MAIN, 'AndroidManifest.xml'), *glob.glob(os.path.join(MAIN, 'res', '**', '*.xml'), recursive=True)]:
        used |= set(re.findall(r'"@(\w+)/(\w+)"', read(p)))
    for p in glob.glob(os.path.join(MAIN, 'java', '**', '*.kt'), recursive=True):
        used |= set(re.findall(r'(?<![\w.])R\.(\w+)\.(\w+)', read(p)))
    for kind, name in sorted(used):
        if name not in res.get(kind, ()):
            err('Нет ресурса @%s/%s' % (kind, name))
    return 'Манифест: компонентов %d, 4 службы машины в <queries>, ресурсы на месте (%d ссылок)' % (n, len(used))


# ---------- перевод экрана ----------

def check_regex():
    """Android разбирает регулярные выражения своей библиотекой ICU: одиночная } или ] для неё ошибка, а Java на компьютере её терпит."""
    n = 0
    for root, _, files in os.walk(os.path.join(MAIN, 'java', *PKG.split('.'))):
        for name in files:
            src = read(os.path.join(root, name))
            raw = [m[1] or m[2] for m in re.finditer(r'(?:"""((?:(?!""").)*)"""|"((?:[^"\\\n]|\\.)*)")(?:\.toRegex\(|\.toPattern\()', src)]
            raw += [m[1] or m[2] for m in re.finditer(r'(?:Regex|Pattern\.compile)\(\s*(?:"""((?:(?!""").)*)"""|"((?:[^"\\\n]|\\.)*)")', src)]
            for x in raw:
                n += 1
                s = re.sub(r'\$\{[^}]*(\}|$)', '', x).replace('\\\\', '\\')
                s = re.sub(r'\\[pP]\{\w+\}', '', s)  # \p{L}: класс знаков, ICU его понимает
                s = re.sub(r'\\.', '', s)
                s = re.sub(r'\[[^\]]*\]', '', s)
                s = re.sub(r'\{\d+(,\d*)?\}', '', s)
                if '}' in s or '{' in s or ']' in s:
                    err('%s: выражение не для Android: %s' % (name, x[:80]))
    return 'Регулярные выражения: %d, все читает и Android' % n


def check_screen():
    """Резервный переводчик: выключенный ничего не делает, включённый не мешает касаниям и возвращает узлы экрана."""
    ui, screen = (read(os.path.join(MAIN, 'java', *PKG.split('.'), x)) for x in ('CarUi.kt', 'ScreenRu.kt'))
    for flag in ('FLAG_NOT_TOUCHABLE', 'FLAG_NOT_FOCUSABLE', 'TYPE_ACCESSIBILITY_OVERLAY'):
        if 'WindowManager.LayoutParams.' + flag not in screen:
            err('ScreenRu.kt: слой без ' + flag)
    # Узлы берутся в двух местах (корень окна и потомок) и возвращаются сразу после чтения, как и само окно.
    if len(re.findall(r'\.getChild\(|\bw\.root\b', screen)) != 2 or not all(x in screen for x in ('child.recycle()', 'root.recycle()', 'w.recycle()')):
        err('ScreenRu.kt: узел экрана взят и не возвращён')
    # Русский экран не трогается: строка без иероглифов отсеивается до словаря, цветов и рисования.
    if not re.search(r'Zh\.has\(', screen):
        err('ScreenRu.kt: нет отсева надписей без иероглифов')
    for name in ('Stack', 'Tint', 'Fit', 'Styles', 'Learned'):
        src = read(os.path.join(MAIN, 'java', *PKG.split('.'), 'screen', name + '.kt'))
        if re.search(r'^import (android|java\.net)', src, re.M):
            err('screen/%s.kt: здесь только чистый Kotlin, иначе его не проверить тестом' % name)
        if not os.path.exists(os.path.join(APP, 'src', 'test', 'java', *PKG.split('.'), 'screen', name + 'Test.kt')):
            err('screen/%s.kt: нет теста' % name)
    if 'setUncaughtExceptionHandler' not in screen or 'guarded { screen?.onEvent(e) }' not in ui:
        err('CarUi.kt: ошибка перевода экрана остановит и голос')
    keeper = read(os.path.join(MAIN, 'java', *PKG.split('.'), 'Keeper.kt'))
    if 'ServiceList.with(' not in keeper or 'if (!Prefs.screenRu || !allowed(ctx)) return' not in keeper:
        err('Keeper.kt: список чужих служб может быть затёрт')
    if 'Ink.camera(pkg)' not in screen:
        err('ScreenRu.kt: перевод рисуется поверх камеры')
    if not re.search(r'eventTypes = if \(\w+(\.\w+)*\) SCREEN_EVENTS else 0', ui):
        err('CarUi.kt: при выключенном переводе события экрана не отключены')
    if not re.search(r'getBoolean\("screen_translate", false\)', read(os.path.join(MAIN, 'java', *PKG.split('.'), 'Toy.kt'))):
        err('Toy.kt: перевод экрана включён по умолчанию')
    spec, cjk, seen, n = re.compile(r'%(?:\d+\$)?[-+0-9.,]*[sdf]|%%'), re.compile('[\u3400-\u9fff]'), set(), 0
    for name in ('zh-ru.tsv', 'meter-ru.tsv'):
        for i, line in enumerate(read(os.path.join(MAIN, 'assets', name)).splitlines(), 1):
            z, _, r = line.partition('\t')
            z = re.sub('^你好%s，', '你好，', z)  # имя помощника в примере рисунка по-русски не нужно
            if not r.strip() or cjk.search(r) or sorted(x.replace('$', '')[-1] for x in spec.findall(z)) != sorted(x[-1] for x in spec.findall(r)) or (name, z) in seen:
                err('%s, строка %d: %s' % (name, i, line[:80]))
            seen.add((name, z))
            n += 1
    return 'Перевод экрана: выключен по умолчанию, касания проходят, камера не закрывается, строк словаря %d' % n


# ---------- сборка ----------

def check_build():
    g = read(os.path.join(APP, 'build.gradle.kts'))
    deps = set(re.findall(r'^\s*(\w*[iI]mplementation\(.*\)|api\(.*\)|kapt\(.*\)|ksp\(.*\))\s*$', g, re.M))
    if deps != DEPENDENCIES:
        err('build.gradle.kts: зависимости изменились: %s' % sorted(deps ^ DEPENDENCIES))
    if 'applicationId = "%s"' % PKG not in g or not re.search(r'minSdk = 30\b', g) or not re.search(r'targetSdk = 30\b', g):
        err('build.gradle.kts: applicationId, minSdk или targetSdk изменились')
    code, name = re.search(r'versionCode = (\d+)', g)[1], re.search(r'versionName = "([^"]+)"', g)[1]
    flow = read(os.path.join(ROOT, '.github', 'workflows', 'toy-android.yml'))
    if "versionCode='%s' versionName='%s'" % (code, name) not in flow:
        err('toy-android.yml проверяет не ту версию, что в build.gradle.kts (%s / %s)' % (code, name))
    for part in ('TOY_KEYSTORE_B64', 'TOY_KEYSTORE_PASS', 'testReleaseUnitTest', 'assembleRelease', 'android/fetch.sh', 'android/tools/validate.py'):
        if part not in flow:
            err('toy-android.yml: пропало %s' % part)
    if "tags: ['toy-v*']" not in read(os.path.join(ROOT, '.github', 'workflows', 'toy-release.yml')):
        err('toy-release.yml: изменилось правило тега')
    files = glob.glob(os.path.join(ROOT, '.github', 'workflows', '*.yml'))
    try:
        import yaml
        for p in files:
            try:
                yaml.safe_load(read(p))
            except yaml.YAMLError as e:
                err('%s: %s' % (rel(p), str(e).splitlines()[0]))
    except ImportError:
        notes.append('PyYAML нет: разбор workflows пропущен')
    return 'Сборка: версия %s (%s), зависимости прежние, workflows: %d' % (name, code, len(files))


# ---------- облако ----------

def check_worker():
    path = os.path.join(ROOT, 'worker', 'index.js')
    js = read(path)
    kt = read(os.path.join(MAIN, 'java', *PKG.split('.'), 'car', 'CarAction.kt'))
    sets = {m[1]: set(re.findall(r'"([^"]+)"', m[2])) for m in re.finditer(r'private val (\w+) = setOf\(([^)]*)\)', kt)}
    body = re.search(r'val ALL: Map<String, Spec> = mapOf\((.*?)\n    \)', kt, re.S)[1]
    app = {}
    for m in re.finditer(r'"(\w+)" to Spec\((.*?)\),\n(?=\s*"\w+" to|\s*$)', body + '\n', re.S):
        s = m[2]
        nums = re.match(r'\s*(-?[\d.]+), (-?[\d.]+)', s)
        zone, words = re.search(r'zones = (\w+)', s), re.search(r'words = setOf\((.*?)\)', s, re.S)
        app[m[1]] = (tuple(float(x) for x in nums.groups()) if nums else None, 'switch = true' in s, frozenset(sets[zone[1]]) if zone else None,
                     frozenset(re.findall(r'"([^"]+)"', words[1])) if words else None, 'free = true' in s)
    block = re.search(r'\nconst ACTIONS=\{\n(.*?)\n\};', js, re.S)[1]
    front = frozenset(re.findall(r"'(\w+)'", re.search(r'const FRONT=\[(.*?)\]', js)[1]))
    cloud = {}
    for m in re.finditer(r'^ (\w+):\{(.*)\},$', block, re.M):
        s = re.sub(r",?d:'[^']*'", '', m[2])
        nums, zone, words = re.search(r'min:(-?\d+),max:(-?\d+)', s), re.search(r'zones:(FRONT|\[.*?\])', s), re.search(r'words:\[(.*?)\]', s)
        cloud[m[1]] = (tuple(float(x) for x in nums.groups()) if nums else None, 'on:true' in s, (front if zone[1] == 'FRONT' else frozenset(re.findall(r"'([^']+)'", zone[1]))) if zone else None,
                       frozenset(re.findall(r"'([^']+)'", words[1])) if words else None, 'free:true' in s)
    if len(app) != body.count(' to Spec('):
        err('CarAction.kt: разобрано действий %d из %d' % (len(app), body.count(' to Spec(')))
    for name in sorted(set(app) | set(cloud)):
        if app.get(name) != cloud.get(name):
            err('Действие %s: в приложении %s, в облаке %s' % (name, app.get(name), cloud.get(name)))
    for part in ("'/v2/turn'", "'/v2/tts'", 'X-Toy-Voice', 'GEMINI_API_KEY', 'api.open-meteo.com'):
        if part not in js:
            err('worker/index.js: пропало ' + part)
    if re.search(r'AIza[\w-]{30}|AQ\.[\w-]{30}', js):
        err('worker/index.js: в коде ключ')
    node = shutil.which('node')
    if not node:
        notes.append('Node нет: синтаксис worker/index.js не проверен')
        return 'Облако: действий %d, список общий с приложением' % len(cloud)
    with tempfile.TemporaryDirectory() as d:
        copy = os.path.join(d, 'index.mjs')
        shutil.copyfile(path, copy)
        p = subprocess.run([node, '--check', copy], stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    if p.returncode:
        err('worker/index.js: ' + p.stdout.decode('utf-8', 'replace').strip()[:300])
    return 'Облако: синтаксис верен, действий %d, список общий с приложением' % len(cloud)


# ---------- посылки Binder, модели, сроки ----------

def check_parcels():
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
    sys.dont_write_bytecode = True
    import parcel_check
    found, n, _ = parcel_check.check()
    for e in found:
        err('Посылка: ' + e)
    return 'Посылки Binder: вызовов %d, порядок и типы по карте, обратный вызов кнопки верен' % n


def check_stress(fetch):
    """Словарь ударений: вызван при сборке, читается, вписывается в словарь голоса и находится там."""
    import struct
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
    sys.dont_write_bytecode = True
    import stress
    if not re.search(r'^python3 tools/stress\.py "\$APP/assets/espeak-ng-data/ru_dict"$', fetch, re.M):
        err('fetch.sh: ударения не вписываются в словарь голоса')
    try:
        words = stress.words(os.path.join(ROOT, 'android', 'tools', 'stress.txt'))
        # Пустой словарь того же устройства с одной чужой записью: «уже» с ударением на первый слог.
        code = stress.packed('уже', stress.PAIRS)
        entry = bytes([len(code) + 3, len(code) | 0xC0]) + code + b'\x41'
        at = stress.bucket('уже', code)
        body = b''.join((entry if i == at else b'') + b'\0' for i in range(1024))
        data, added = stress.patch(struct.pack('<ii', 1024, 8 + len(body)) + body + b'rules', words, stress.PAIRS)
        buckets, rules = stress.parse(data)
        if added != len(words) or rules != b'rules' or stress.find(buckets, 'уже', stress.PAIRS) != (0x80, b'\x42'):
            err('stress.py: ударение не вписано')
        return len(words)
    except (ValueError, IndexError) as e:
        err('Ударения: %s' % e)
        return 0


def check_voice():
    fetch = read(os.path.join(ROOT, 'android', 'fetch.sh'))
    voice = re.search(r'^VOICE=(\S+)', fetch, re.M)
    if not voice or voice[1] != 'vits-piper-ru_RU-ruslan-medium':
        err('fetch.sh: офлайн-голос %s' % (voice and voice[1]))
    kt = {p: read(p) for p in glob.glob(os.path.join(MAIN, 'java', '**', '*.kt'), recursive=True)}
    want = {m for t in kt.values() for m in re.findall(r'"(?:models|\$dir)/([\w./]+)"', t)}
    have = {'%s/%s' % (d, f) for d, names in re.findall(r'"\$M"/(\w+)/\{([^}]+)\}', fetch) for f in names.split(',')}
    if want != have:
        err('Модели: код открывает %s, fetch.sh проверяет %s' % (sorted(want - have), sorted(have - want)))
    js = read(os.path.join(ROOT, 'worker', 'index.js'))
    for p in [*kt, *glob.glob(os.path.join(ROOT, '.github', 'workflows', 'toy-*.yml')), *(os.path.join(ROOT, *x) for x in (('android', 'fetch.sh'), ('worker', 'index.js'), ('worker', 'README.md'), ('worker', 'wrangler.toml')))]:
        old = re.search(r'dmitri|dmitry|charon|azure', read(p), re.I)
        if old:
            err('%s: след прежнего голоса %s' % (rel(p), old[0]))
    source = lambda name: next(t for p, t in kt.items() if os.path.basename(p) == name)
    mine, cloudy = re.search(r'const val VOICE = "gemini/(\w+)"', source('TtsCache.kt')), re.search(r"\bVOICE='(\w+)'", js)
    if not mine or not cloudy or mine[1] != 'Algenib' or cloudy[1] != 'Algenib':
        err('Голос облака: в приложении %s, в облаке %s, нужен Algenib' % (mine and mine[1], cloudy and cloudy[1]))
    # Подача голоса живёт только в отдельном поле запроса: попав в текст, она прозвучит вслух.
    if js.count('style:STYLE') != 1 or js.count('STYLE') != 2 or not re.search(r"annotations:\[\{type:'speech_metadata',style:STYLE\}\]", js):
        err('worker/index.js: подача голоса не только в speech_metadata')
    norm = source('TtsTextNormalizer.kt')
    block = js[js.index('Текст для диктора'):js.index('Той v2 ═')]
    for name in ('NAMES', 'CAPS', 'ABBR', 'YO'):
        a, b = re.search(r'const val %s = "([^"]*)"' % name, norm), re.search(r"\nconst %s='([^']*)'" % name, block)
        if not a or not b or a[1].replace('\\\\', '\\') != b[1].replace('\\\\', '\\'):
            err('Нормализатор: список %s в приложении и в облаке разный' % name)
    phrases = set(re.findall(r'const val \w+ = "([^"]*)"', source('Phrases.kt')))
    fixed = [re.search(r"\b%s='([^']*)'" % n, js)[1] for n in ('NO_DATA', 'CANT', 'NO_CITY')] + re.findall(r"'[\d-]+':'([^']*)'", re.search(r'const LIMITS=\{(.*?)\};', js)[1])
    for x in fixed:
        if x not in phrases:
            err('Постоянная фраза облака не записана в приложении: «%s»' % x)
    stressed = check_stress(fetch)
    cloud = next(t for p, t in kt.items() if p.endswith('CloudClient.kt'))
    num = lambda name: int(re.search(r'const val %s = ([\d_]+)' % name, cloud)[1].replace('_', ''))
    total, wait, margin = int(re.search(r'\bTOTAL=(\d+)', read(os.path.join(ROOT, 'worker', 'index.js')))[1]), num('READ_MS'), num('MARGIN_MS')
    if total + 1000 > wait or wait - margin < total - 1000:
        err('Сроки: облако отвечает за %d мс, приложение ждёт %d мс: нужна секунда запаса' % (total, wait))
    if num('TOTAL_MS') <= wait:
        err('CloudClient.kt: общий предел меньше ожидания ответа')
    return 'Голос и сроки: Algenib и ruslan-medium, ударений %d, файлов моделей %d, облако %d мс, приложение ждёт %d мс' % (stressed, len(want), total, wait)


def main():
    p = argparse.ArgumentParser(description='Статическая проверка Тоя v2')
    p.add_argument('--contracts', default=os.path.join(os.path.dirname(ROOT), 'aidl_contracts.json'))
    p.add_argument('--classes', help='папка собранных классов приложения')
    a = p.parse_args()
    for s in (sys.stdout, sys.stderr):
        s.reconfigure(encoding='utf-8', errors='replace')
    api = load_api()
    checks = [lambda: check_kotlin(api), lambda: check_aidl(a.contracts), check_manifest, check_regex, check_screen, check_build, check_worker, check_parcels, check_voice]
    if a.classes:
        checks.append(lambda: check_bytecode(a.classes, api) if api else 'Байткод: пропущен, нет SDK')
    for c in checks:
        before = len(errors)
        try:
            text = c()
        except Exception as e:  # разбор не удался: это тоже ошибка проверки, а не повод упасть
            err('Проверка сорвалась: %s: %s' % (e.__class__.__name__, e))
            text = 'не закончена'
        print('%s %s' % ('[ok]    ' if len(errors) == before else '[ошибка]', text))
    for n in notes:
        print('[пропуск] ' + n)
    for e in errors[:40]:
        print('::error::' + e if os.environ.get('GITHUB_ACTIONS') else '  - ' + e)
    print('Ошибок: %d' % len(errors))
    return 1 if errors else 0


if __name__ == '__main__':
    sys.exit(main())
