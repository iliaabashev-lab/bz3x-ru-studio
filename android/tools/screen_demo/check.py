#!/usr/bin/env python3
"""Сверка снимков «до» и «после» перевода: check.py <папка>. Рисовать можно только у китайских надписей."""
import os
import sys

from PIL import Image, ImageChops

D = sys.argv[1]
bad = 0


size = Image.open(os.path.join(D, 'night-zh.png')).size
if size != (1920, 1080):
    sys.exit('[нет] снимок %dx%d, а сверка рассчитана на 1920x1080' % size)


def load(name):
    return Image.open(os.path.join(D, name + '.png')).convert('RGB')


def changed(a, b, box=None, level=24):
    """Сколько точек различается заметно для глаза."""
    if box:
        a, b = a.crop(box), b.crop(box)
    d = ImageChops.difference(a, b).convert('L').point(lambda v: 255 if v > level else 0)
    return d.histogram()[255], d.getbbox()


def rule(text, ok, more=''):
    global bad
    bad += not ok
    print('%s %s%s' % ('[да] ' if ok else '[нет]', text, ': ' + str(more) if more != '' else ''))


def flat(im, box, want, text):
    """Доля точек цвета фона: плашка не отличается от кнопки, на которой лежит."""
    a = im.crop(box)
    px = list(a.getdata())
    near = sum(max(abs(c - w) for c, w in zip(p, want)) <= 3 for p in px)
    rule(text, near > len(px) * 0.45, '%d %% точек цвета фона' % (near * 100 // len(px)))


BACK = (0, 0, 340, 1000)
# Кнопки ночного экрана: их рамка без скруглений должна остаться нетронутой.
BTN = [(60, 130 + i * 104, 260, 88) for i in range(8)] + [(1176 + i * 220, 220, 208, 80) for i in range(3)] \
    + [(1176 + i * 120, 400, 108, 72) for i in range(4)] + [(1170 + i * 168, 630, 156, 120) for i in range(4)]


def edges(a, b):
    """Точек, изменившихся у самого края кнопок и рядом с ними."""
    n = 0
    for x, y, w, h in BTN:
        for box in ((x - 5, y, x + 2, y + h), (x + w - 2, y, x + w + 5, y + h), (x, y - 5, x + w, y + 2), (x, y + h - 2, x + w, y + h + 5)):
            n += changed(a, b, box, 12)[0]
    return n


def center(im, box):
    """Середина букв внутри кнопки."""
    a = im.crop(box).convert('L')
    b = a.point(lambda v: 255 if v > 170 else 0).getbbox()
    return box[0] + (b[0] + b[2]) // 2 if b else 0


def level(im, box):
    """Яркость самых ярких точек: цвет букв на тёмном фоне."""
    px = sorted(im.crop(box).convert('L').getdata())
    return sum(px[-60:]) / 60


def haze(im, box, fill):
    """Точек, которые чуть-чуть отличаются от фона: след подложки не своего цвета."""
    a = im.crop(box)
    b = Image.new('RGB', a.size, fill) if isinstance(fill, tuple) else fill.crop(box)
    h = ImageChops.difference(a, b).convert('L').histogram()
    return sum(h[4:25])


def tall(im, box):
    """Высота букв на тёмном фоне."""
    b = im.crop(box).convert('L').point(lambda v: 255 if v > 205 else 0).getbbox()
    return b[3] - b[1] if b else 0


def ink(im, box):
    """Сколько точек закрашено буквами: у жирного шрифта больше."""
    return sum(im.crop(box).convert('L').histogram()[140:])


def same(a, b, box):
    return changed(a, b, box)[0] < 1500


n, where = changed(load('ru-zh'), load('ru-ru'))
rule('русский экран не изменился', n == 0, n)
night, done = load('night-zh'), load('night-ru')
n, where = changed(night, done)
rule('китайский экран переведён', n > 5000, n)
# Переключатели, строка на латинице и место между карточками остаются как были.
for name, box in (('переключатели', (970, 150, 1080, 1000)), ('латиница и русская строка', (380, 850, 940, 960)), ('ADiGO 2.0', (1650, 40, 1900, 90)), ('поля экрана', (322, 130, 358, 1010))):
    rule('не тронуто: ' + name, changed(night, done, box)[0] == 0, changed(night, done, box)[0])
flat(done, (70, 140, 310, 208), (0, 0x78, 0xd4), 'активная вкладка в своём цвете')
flat(done, (70, 244, 310, 312), (0x2c, 0x30, 0x3a), 'обычная вкладка в своём цвете')
flat(load('tab-ru'), (70, 244, 310, 312), (0, 0x78, 0xd4), 'нажатая вкладка перекрасилась')
flat(load('tab-ru'), (70, 140, 310, 208), (0x2c, 0x30, 0x3a), 'прежняя вкладка погасла')
rule('края кнопок не закрыты', edges(load('tab-zh'), load('tab-ru')) + edges(night, done) == 0, edges(night, done))
mid = [center(done, (64, 134 + i * 104, 316, 214 + i * 104)) for i in range(8)]
rule('подписи вкладок по центру', all(abs(m - 190) <= 4 for m in mid), mid)
tone = [round(level(night, b) / max(1, level(done, b)), 2) for b in ((1176, 1040 - 130, 1824, 960), (396, 165, 700, 195), (396, 212, 560, 236))]
rule('яркость букв как у китайских', all(0.85 <= t <= 1.18 for t in tone), tone)
pz, pr = load('panel-zh'), load('panel-ru')
tone = [round(level(pr, b) / max(1, level(pz, b)), 2) for b in ((1310, 20, 1700, 90), (1310, 120, 1700, 175), (1310, 325, 1700, 375))]
rule('яркость букв на панели', all(0.85 <= t <= 1.18 for t in tone), tone)
cz, cr = load('color-zh'), load('color-ru')
for name, box, fill in (('переход цвета', (100, 100, 900, 300), None), ('светлая карточка', (110, 530, 890, 710), (0xf0, 0xf2, 0xf6)), ('чёрный фон', (1050, 100, 1700, 420), (0, 0, 0))):
    n = haze(cr, box, fill or cz)
    rule('подложки не видно: ' + name, n < 900, n)
for name, box in (('Зарядка', (130, 165, 480, 235)), ('Массаж', (510, 165, 890, 230)), ('Автозакрытие окон', (1090, 235, 1600, 285))):
    a, b = tall(cz, box), tall(cr, box)
    rule('кегль не меньше заводского: ' + name, b >= a * 0.68, '%d и %d' % (a, b))
thin, bold = ink(cr, (1090, 450, 1390, 530)), ink(cr, (1395, 450, 1700, 530))
rule('жирная надпись осталась жирной, обычная обычной', bold > thin * 1.12, '%d и %d' % (thin, bold))
flat(load('day-ru'), (70, 244, 310, 312), (0xdc, 0xdf, 0xe8), 'светлая тема: вкладка в своём цвете')
# Панель справа: под ней перевод заднего окна не виден, а слева он тот же, что без панели.
rule('перевод заднего окна не лезет на панель', changed(pz, pr, (1290, 420, 1920, 1080))[0] == 0, changed(pz, pr, (1290, 420, 1920, 1080)))
rule('слева от панели перевод заднего окна на месте', changed(done, pr, (0, 0, 1130, 1080))[0] < 3000, changed(done, pr, (0, 0, 1130, 1080)))
rule('сама панель переведена', changed(pz, pr, (1290, 0, 1920, 420))[0] > 800, changed(pz, pr, (1290, 0, 1920, 420))[0])
for name, text in (('dialog', 'диалог'), ('veil', 'прозрачное окно')):
    z, r = load(name + '-zh'), load(name + '-ru')
    rule(text + ': переведён сам', changed(z, r, (560, 320, 1360, 760))[0] > 800, changed(z, r, (560, 320, 1360, 760))[0])
    rule(text + ': экран позади остаётся переведённым', changed(z, r, BACK, 12)[0] > 800, changed(z, r, BACK, 12)[0])
    dim = done.crop(BACK).point(lambda v: int(v * 0.4 + 0.5))
    rule(text + ': позади тот же перевод, затемнённый', changed(dim, r.crop(BACK), None, 12)[0] < 1500, changed(dim, r.crop(BACK), None, 12)[0])
    rule(text + ': перевод заднего окна не лезет на передний', same(load(name + '-ru'), load('ghost-ru') if name == 'dialog' else load('dialog-ru'), (560, 320, 1360, 760)))
    rule(text + ': после закрытия экран тот же', changed(done, load('after-' + name))[0] < 3000, changed(done, load('after-' + name))[0])
    print('      сразу после открытия позади переведено точек:', changed(z, load(name + '-first'), BACK, 12)[0])
g = changed(load('dialog-ru'), load('ghost-ru'), (1370, 0, 1920, 1000), 12)
rule('закрытая панель под диалогом не всплывает', g[0] < 1500, g)
g = changed(load('dialog-ru'), load('ghost-first'), (1370, 0, 1920, 1000), 12)
rule('надписи из-под закрытой панели переведены сразу, как открылся диалог', g[0] < 1500, g)
rule('экран открылся вместе с диалогом: после закрытия перевод верный', changed(done, load('after-quick'))[0] < 3000, changed(done, load('after-quick'))[0])
rule('повторное открытие даёт тот же вид', changed(done, load('night-again'))[0] < 3000, changed(done, load('night-again'))[0])
sys.exit(1 if bad else 0)
