#!/usr/bin/env python3
"""Сверка посылок Binder: порядок и типы write*/read* в car/*.kt против AIDL_VERIFIED_MAP.md.

  python android/tools/parcel_check.py        код 0: каждый вызов совпал с контрактом

Карту собирает aidl_map.py из aidl_contracts.json, поэтому проверка работает и в CI, где самого JSON нет.
"""
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
CAR = ROOT / 'android/app/src/main/java/ru/bz3x/assistant/car'
MAP = ROOT / 'AIDL_VERIFIED_MAP.md'

WRITE = {'int': 'Int', 'boolean': 'Int', 'float': 'Float', 'byte': 'Byte', 'long': 'Long', 'String': 'String',
         'List<String>': 'StringList', 'String>': 'StringList', 'int[]': 'IntArray', 'IKeyEventCallback': 'StrongBinder'}
READ = {'int': 'readInt', 'boolean': 'readInt', 'float': 'readFloat', 'byte': 'readByte', 'IBinder': 'readStrongBinder',
        'MediaModel': 'readInt', 'void': None}
# обёртка -> (что она пишет сама, что читает сама); None: смотреть по месту вызова
WRAP = {'hvac': (['Int', 'Int'], 'readInt'), 'body': (['Int'], 'readInt'), 'seat': (['Int', 'Int'], 'readInt'),
        'act': (['String'], 'readInt'), 'scene': (['StrongBinder', 'Int'], None), 'chassis': ([], 'readInt')}
# обёртка -> строки её тела, на которых держится таблица выше; изменится тело, таблицу надо пересмотреть
BODY = {
    'chassis': 'private fun chassis(rpc: Rpc) = adapter.getInt(Aidl.ChassisAdapter.SUB, rpc)',
    'hvac': 'hv(rpc, Lines.power(on, what), Aidl.Area.FRONT, state(on))',
    'hv': 'adapter.command(Aidl.HvacAdapter.SUB, rpc) { args.forEach { writeInt(it) } }',
    'body': 'adapter.command(Aidl.BodyAdapter.SUB, rpc) { writeInt(value) }',
    'seat': 'adapter.command(Aidl.SeatAdapter.SUB, rpc) { writeInt(area); writeInt(level) }',
    'act': 'BinderRpc.call(player(), rpc, { writeString(CURRENT) }) { readInt() != 0 }',
    'scene': 'BinderRpc.call(root, rpc, { writeStrongBinder(callback); writeInt(scene) }) { }',
}
READS = {'getInt': 'readInt', 'getFloat': 'readFloat', 'command': 'readInt', 'byteOrder': 'readByte', 'order': None, 'send': None, 'hv': 'readInt'}


def contract():
    """{(группа, метод): ([типы], возврат, oneway)}"""
    out, group = {}, None
    for line in MAP.read_text(encoding='utf-8').splitlines():
        m = re.match(r'### (\w+): ', line)
        if m:
            group = m[1]
        m = re.match(r'\| \d+ \| `(\w+)` \| `(.*?)` \| `(.*?)` \| (да|нет) \|', line)
        if m and group:
            args = [] if m[2] == '-' else [a.rsplit(' ', 1)[0].strip() for a in m[2].split(', ')]
            out[group, m[1]] = (args, m[3], m[4] == 'да')
    return out


# Приём обратного вызова IKeyEventCallback: порядок чтения обязан повторять порядок записи службы клавиш.
CALLBACK = ['enforceInterface(Aidl.KeyCallback.DESCRIPTOR)', 'if (data.readInt() != 0) KeyEvent.CREATOR.createFromParcel(data) else null', 'data.readInt()', 'data.readInt()', 'return true']


def check_callback(text):
    """Порядок в HardKeyClient.onTransact и сигнатура в карте: KeyEvent, int, int."""
    known, out = contract(), []
    for name in ('onKeyEvent', 'onKeyLongPress'):
        types = known.get(('KeyCallback', name), ([], '', False))[0]
        if [t.rsplit('.', 1)[-1] for t in types] != ['KeyEvent', 'int', 'int']:
            out.append('KeyCallback.%s: в карте аргументы %s' % (name, types))
    body, at = text[text.index('fun onTransact'):], 0
    for step in CALLBACK:
        k = body.find(step, at)
        if k < 0:
            return out + ['HardKeyClient.onTransact: нет или не на месте «%s»' % step]
        at = k + len(step)
    return out


def close(s, i):
    """Индекс за скобкой, парной к s[i]."""
    pair, depth = {'(': ')', '{': '}'}[s[i]], 0
    for j in range(i, len(s)):
        depth += (s[j] == s[i]) - (s[j] == pair)
        if depth == 0:
            return j + 1
    raise ValueError('скобка не закрыта')


def split_args(s):
    out, depth, start = [], 0, 0
    for i, c in enumerate(s):
        depth += (c in '({') - (c in ')}')
        if c == ',' and depth == 0:
            out.append(s[start:i].strip())
            start = i + 1
    return [x for x in out + [s[start:].strip()] if x]


def sites(text):
    """(функция, аргументы, лямбды, группа, метод) для каждого Aidl.X.метод внутри вызова."""
    for m in re.finditer(r'Aidl\.(\w+)\.([a-z]\w+)', text):
        if text[m.end():m.end() + 5] == '.code':
            continue
        depth, i = 0, m.start()
        while i > 0:
            i -= 1
            if text[i] == ')':
                depth += 1
            elif text[i] == '(':
                if depth == 0:
                    break
                depth -= 1
        fn, end = re.search(r'(\w+)$', text[:i])[1], close(text, i)
        args, lambdas = split_args(text[i + 1:end - 1]), []
        lambdas += [a for a in args if a.startswith('{')]
        k = end
        while True:
            n = re.match(r'\s*(?=\{)', text[k:])
            if not n:
                break
            k += n.end()
            e = close(text, k)
            lambdas.append(text[k:e])
            k = e
            break
        yield fn, args, lambdas, m[1], m[2]


def check():
    """(ошибки, сколько вызовов сверено, методы карты без вызова)"""
    known, errors, seen = contract(), [], set()
    sources = {f.name: re.sub(r'//[^\n]*', '', f.read_text(encoding='utf-8')) for f in sorted(CAR.glob('*.kt')) if f.name != 'Aidl.kt'}
    everything = re.sub(r'\s+', ' ', ' '.join(sources.values()))
    errors += ['тело обёртки %s изменилось, пересмотрите parcel_check.py' % k for k, v in BODY.items() if v not in everything]
    errors += check_callback(sources['HardKeyClient.kt'])
    n = 0
    for name, text in sources.items():
        for fn, args, lambdas, group, method in sites(text):
            where = '%s %s.%s' % (name, group, method)
            if (group, method) not in known:
                errors.append(where + ': нет в карте')
                continue
            types, ret, oneway = known[group, method]
            want = [WRITE.get(t, '?' + t) for t in types]
            if fn in WRAP:
                wrote, read = WRAP[fn]
            elif fn == 'hv':
                wrote, read = ['Int'] * (len(args) - 2), 'readInt'
            elif fn == 'call':
                last = lambdas[-1] if lambdas else '{}'
                wrote = re.findall(r'\bwrite(\w+)\(', lambdas[0]) if len(lambdas) > 1 else []
                got = re.search(r'\b(read\w+)\(', last)
                read = got[1] if got else None
            elif fn in READS:
                wrote, read = re.findall(r'\bwrite(\w+)\(', ' '.join(lambdas)), READS[fn]
            else:
                errors.append(where + ': незнакомая обёртка ' + fn)
                continue
            n += 1
            seen.add((group, method))
            if wrote != want:
                errors.append('%s: пишет %s, контракт %s' % (where, wrote, want))
            if fn == 'send' and not oneway or fn == 'call' and oneway or oneway and fn not in ('send', 'order'):
                errors.append('%s: oneway=%s, вызов через %s' % (where, oneway, fn))
            if read != READ.get(ret) and not (fn == 'order' and ret == 'void'):
                errors.append('%s: читает %s, контракт %s' % (where, read, ret))
    unused = sorted('%s.%s' % k for k in known if k not in seen and k[0] != 'KeyCallback')
    return errors, n, unused


if __name__ == '__main__':
    for s in (sys.stdout, sys.stderr):
        s.reconfigure(encoding='utf-8', errors='replace')
    errors, n, unused = check()
    print('\n'.join('ОШИБКА ' + e for e in errors) or 'Посылки Binder: сверено вызовов %d, расхождений нет' % n)
    if unused:
        print('В карте, но не вызываются: ' + ', '.join(unused))
    sys.exit(1 if errors else 0)
