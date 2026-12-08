from __future__ import annotations

from bz3x_studio.twin.parity import parse_user_list

# Вывод `pm list users` с именами, которые встречаются у владельцев: китайские буквы, пробел,
# двоеточие. Если водитель выпадет из списка, кнопка 2 ложно напишет СТОП.
USERS = (
    "Users:\n"
    "\tUserInfo{0:Driver:c13} running\n"
    "\tUserInfo{10:驾驶员 张三:c13} running\n"
    "\tUserInfo{11:Гость: 2:c13}\n"
)


def test_every_user_is_parsed_whatever_the_name() -> None:
    users = parse_user_list(USERS)
    assert [(u.user_id, u.name, u.flags_hex, u.running) for u in users] == [
        (0, "Driver", "c13", True),
        (10, "驾驶员 张三", "c13", True),
        (11, "Гость: 2", "c13", False),
    ]
