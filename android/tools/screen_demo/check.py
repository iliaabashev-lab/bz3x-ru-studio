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
flat(load('day-ru'), (70, 244, 310, 312), (0xdc, 0xdf, 0xe8), 'светлая тема: вкладка в своём цвете')
# Панель справа: под ней перевод заднего окна не виден, а слева он тот же, что без панели.
pz, pr = load('panel-zh'), load('panel-ru')
rule('перевод заднего окна не лезет на панель', changed(pz, pr, (1290, 420, 1920, 1080))[0] == 0, changed(pz, pr, (1290, 420, 1920, 1080)))
rule('слева от панели перевод заднего окна на месте', changed(done, pr, (0, 0, 1130, 1080))[0] < 3000, changed(done, pr, (0, 0, 1130, 1080)))
rule('сама панель переведена', changed(pz, pr, (1290, 0, 1920, 420))[0] > 800, changed(pz, pr, (1290, 0, 1920, 420))[0])
dz, dr = load('dialog-zh'), load('dialog-ru')
rule('диалог переведён', changed(dz, dr, (560, 320, 1360, 760))[0] > 800, changed(dz, dr, (560, 320, 1360, 760))[0])
rule('экран за диалогом остаётся переведённым', changed(dz, dr, (0, 0, 340, 1080), 12)[0] > 800, changed(dz, dr, (0, 0, 340, 1080), 12)[0])
rule('после закрытия диалога экран тот же', changed(done, load('after-dialog'))[0] < 3000, changed(done, load('after-dialog'))[0])
sys.exit(1 if bad else 0)
