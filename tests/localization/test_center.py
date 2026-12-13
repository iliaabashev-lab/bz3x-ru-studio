from __future__ import annotations

import pytest

from bz3x_studio.contracts.rollback_manifest import (
    OverlaySetEnabled,
    PackageSetEnabled,
    PackageSetHidden,
    SettingPut,
    SettingRestore,
)
from bz3x_studio.contracts.vehicle_profile import LocalizationLevel
from bz3x_studio.localization.center import (
    CenterState,
    LocalizationPlanError,
    hide_candidates,
    hide_protected,
    plan_center,
    read_center_state,
    safe_hide_list,
)
from tests.conftest import make_profile
from tests.fake_car import FakeCar

MEDIA = "com.example.media"


def second_media(**extra: object) -> dict[str, object]:
    return {
        "name": "cn.example.radio",
        "version_code": 3,
        "system": True,
        "enabled_for_driver": True,
        "category": "media",
        "hide_policy": "hideable_confirmed",
        "hide_confirmation": "att-hide-media",
        **extra,
    }


def test_plan_sets_driver_locales_and_hides_confirmed_media() -> None:
    profile = make_profile()
    plan = plan_center(profile, CenterState(system_locales="zh-CN"))
    assert plan.level is LocalizationLevel.L1B
    ids = [step.step_id for step in plan.steps]
    assert ids == ["center-locale", "center-hide-01", "center-disable-01"]
    locale, hide, disable = plan.steps
    assert locale.canary
    assert not hide.canary
    assert hide.optional
    assert disable.optional
    assert disable.fallback_for == "center-hide-01"
    assert disable.action == PackageSetEnabled(package=MEDIA, user_id=11, state="disabled_user")
    assert disable.compensation == PackageSetEnabled(package=MEDIA, user_id=11, state="default")
    assert locale.action == SettingPut(
        namespace="system", key="system_locales", user_id=11, value="ru-RU,en-US"
    )
    assert locale.compensation == SettingRestore(
        namespace="system", key="system_locales", user_id=11, previous_value="zh-CN"
    )
    assert hide.action == PackageSetHidden(package=MEDIA, user_id=11, hidden=True)
    assert hide.compensation == PackageSetHidden(package=MEDIA, user_id=11, hidden=False)
    assert plan.problems == ()


def test_launcher_and_disabled_media_are_never_hidden() -> None:
    profile = make_profile(
        **{"packages.1": second_media(enabled_for_driver=False)},
    )
    assert [package.name for package in hide_candidates(profile)] == [MEDIA]


def test_done_work_is_not_planned_again() -> None:
    state = CenterState(system_locales="ru-RU,en-US", hidden=frozenset({MEDIA}))
    plan = plan_center(make_profile(), state)
    assert plan.steps == ()
    assert len(plan.notes) == 2


def test_stale_profile_blocks_plan() -> None:
    plan = plan_center(make_profile(), CenterState(None, missing=frozenset({MEDIA})))
    assert [step.step_id for step in plan.steps] == ["center-locale"]
    assert "паспорт устарел" in plan.problems[0]


def test_levels() -> None:
    profile = make_profile()
    bare = plan_center(profile, CenterState(None), level=LocalizationLevel.L1A)
    assert bare.level is LocalizationLevel.L1A
    assert bare.steps[0].step_id == "center-locale"
    assert any("overlays-enable.txt пуст" in note for note in bare.notes)
    state = CenterState(
        None,
        overlays=(
            ("com.android.theme.ru", "STATE_DISABLED"),
            ("com.android.theme.on", "STATE_ENABLED"),
            ("com.android.theme.gone", None),
        ),
    )
    plan = plan_center(profile, state, level=LocalizationLevel.L1A)
    overlay_steps = [step for step in plan.steps if step.step_id.startswith("center-overlay")]
    assert len(overlay_steps) == 1
    assert isinstance(overlay_steps[0].action, OverlaySetEnabled)
    assert overlay_steps[0].action.enabled
    assert overlay_steps[0].compensation == OverlaySetEnabled(
        overlay_name="com.android.theme.ru",
        enabled=False,
        user_id=profile.users.driver_user_id,
    )
    assert any("уже включено" in note for note in plan.notes)
    assert any("com.android.theme.gone" in problem for problem in plan.problems)
    with pytest.raises(LocalizationPlanError, match="недоступен"):
        plan_center(profile, CenterState(None), level=LocalizationLevel.L2)
    rooted = make_profile(**{"security.root_available": True, "security.verity_enabled": True})
    refused = plan_center(rooted, CenterState(None), level=LocalizationLevel.L2)
    assert not refused.steps
    assert "root не использует" in refused.problems[0]


def test_protected_packages_never_hidden() -> None:
    for name in (
        "android",
        "com.android.systemui",
        "com.android.car.settings",
        "com.gac.camera360",
        "com.toyota.hvac",
        "com.gac.cluster.service",
        "com.gac.adas",
        "com.gac.tbox",
        "com.android.bluetooth",
        "com.gac.settings",
        "com.gac.launcher3",
    ):
        assert hide_protected(name), name
    assert not hide_protected("com.example.music")
    assert safe_hide_list(["com.example.music", "com.gac.launcher"]) == {"com.example.music"}


def test_android_11_without_overlays_still_gets_level_1b() -> None:
    profile = make_profile(
        **{
            "overlays.fabricated_overlays": "absent",
            "overlays.fabricated_string_values": "absent",
            "localization_level": "1B",
            "build.release": "11",
            "build.sdk_int": 30,
        }
    )
    assert len(plan_center(profile, CenterState(None)).steps) == 3


def test_closed_pm_hide_leaves_only_disable_user() -> None:
    state = CenterState("ru-RU,en-US", enabled=((MEDIA, 1),))
    plan = plan_center(make_profile(), state, can_hide=False)
    (step,) = plan.steps
    assert step.step_id == "center-disable-01"
    assert step.canary
    assert step.optional
    assert step.fallback_for is None
    assert step.compensation == PackageSetEnabled(package=MEDIA, user_id=11, state="enabled")
    assert any("disable-user" in note for note in plan.notes)


def test_read_center_state_from_car() -> None:
    profile = make_profile(**{"packages.1": second_media()})
    car = FakeCar()
    car.settings[("system", 11, "system_locales")] = "zh-CN,en-US"
    car.install(MEDIA, 0, 11, hidden=True)
    state = read_center_state(car, profile)
    assert state == CenterState(
        "zh-CN,en-US",
        hidden=frozenset({MEDIA}),
        missing=frozenset({"cn.example.radio"}),
        enabled=((MEDIA, 0),),
    )
    assert all(command[0] in {"settings", "dumpsys"} for command in car.log)
    assert car.writes() == []
