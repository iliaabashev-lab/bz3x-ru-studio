"""Проверки перед записью и откатом: та ли машина, та ли сборка, тот ли профиль на экране.

Паспорт снимается заранее, а пишется в машину позже. Между ними можно подключить
другую машину, обновить ПО или переключить профиль, поэтому перед записью эти три
факта читаются заново.
"""

from __future__ import annotations

from bz3x_studio.contracts.rollback_manifest import FactoryOriginalRef
from bz3x_studio.orchestrator.actions import DeviceShell, run_checked
from bz3x_studio.registry import Backup, VehicleRegistry, Visit


def check_live_identity(
    shell: DeviceShell, *, device_serial: str, fingerprint: str, driver_user_id: int
) -> list[str]:
    """Расхождения машины с паспортом или манифестом; пустой список, если всё совпало."""
    problems: list[str] = []
    serial = run_checked(shell, "getprop", "ro.serialno").strip()
    if not serial:
        serial = run_checked(shell, "getprop", "ro.boot.serialno").strip()
    if serial != device_serial:
        problems.append(
            f"Серийный номер магнитолы {serial or 'не прочитан'}, в паспорте {device_serial}: "
            "подключена другая машина."
        )
    live = run_checked(shell, "getprop", "ro.build.fingerprint").strip()
    if live != fingerprint:
        problems.append(
            f"В машине ПО {live or 'не прочитано'}, а паспорт снят со сборки {fingerprint}: "
            "снимите паспорт заново."
        )
    current = run_checked(shell, "am", "get-current-user").strip()
    if current != str(driver_user_id):
        problems.append(
            f"На экране пользователь {current or 'не прочитан'}, водитель {driver_user_id}: "
            "войдите в профиль водителя."
        )
    return problems


def open_visit(registry: VehicleRegistry, vehicle_key: str) -> Visit | None:
    return next((visit for visit in registry.history(vehicle_key) if visit.status == "open"), None)


def factory_ref(backup: Backup) -> FactoryOriginalRef:
    if backup.kind != "FACTORY_ORIGINAL":
        raise ValueError(f"бэкап {backup.backup_id} не заводской архив, а {backup.kind}")
    return FactoryOriginalRef.model_validate(
        {
            "backup_id": backup.backup_id,
            "content": backup.content,
            "archive_relpath": backup.archive_relpath,
            "index_sha256": backup.index_sha256,
            "created_at": backup.created_at,
        }
    )
