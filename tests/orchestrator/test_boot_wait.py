"""Ожидание магнитолы после adb reboot: засчитывается только новая загрузка."""

from __future__ import annotations

from collections.abc import Sequence

from bz3x_studio.orchestrator.visit import wait_until_booted
from bz3x_studio.twin.runner import CommandResult


class Head:
    """Магнитола, которая после adb reboot ещё shutdown_polls опросов отвечает старой системой."""

    def __init__(self, shutdown_polls: int, *, ignores_reboot: bool = False) -> None:
        self.boot = "old-boot"
        self.left = shutdown_polls
        self.rebooting = False
        self.ignores_reboot = ignores_reboot
        self.events: list[str] = []

    def reboot(self) -> CommandResult:
        self.rebooting = not self.ignores_reboot
        return CommandResult(("reboot",), 0, "", "")

    def wait_for_device(self, timeout_s: float) -> CommandResult:
        return CommandResult(("wait-for-device",), 0, "", "")

    def __call__(self, args: Sequence[str]) -> CommandResult:
        argv = tuple(args)
        if self.rebooting:
            if self.left > 0:
                self.left -= 1
            else:
                self.boot, self.rebooting = "new-boot", False
        if argv == ("cat", "/proc/sys/kernel/random/boot_id"):
            return CommandResult(argv, 0, self.boot + "\n", "")
        if argv == ("getprop", "sys.boot_completed"):
            return CommandResult(argv, 0, "1\n", "")
        if argv == ("am", "get-current-user"):
            self.events.append(f"driver on {self.boot}")
            return CommandResult(argv, 0, "10\n", "")
        return CommandResult(argv, 0, "", "")


def test_old_system_answering_during_shutdown_is_not_taken_for_new_boot() -> None:
    head = Head(shutdown_polls=12)
    problem = wait_until_booted(head, head, driver_user_id=10, sleep=lambda _s: None, notify=print)
    assert problem is None
    assert head.events, "водитель проверен"
    assert set(head.events) == {"driver on new-boot"}, "проверка только после новой загрузки"


def test_ignored_adb_reboot_is_reported_with_manual_restart() -> None:
    head = Head(shutdown_polls=0, ignores_reboot=True)
    problem = wait_until_booted(head, head, driver_user_id=10, sleep=lambda _s: None, notify=print)
    assert problem is not None
    assert "не перезагрузилась по команде adb reboot" in problem
    assert "заглушите машину" in problem
    assert not head.events, "приёмка на старой системе не начиналась"
