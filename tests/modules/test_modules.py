"""Модули 2–4 на поддельной машине Android 11 (машина) и 14 (двойник): план, запись, повтор."""

from __future__ import annotations

from pathlib import Path

from bz3x_studio.apps.catalog import AppCatalog, add_app, asset_resolver, load_catalog
from bz3x_studio.contracts.common import sha256_hex
from bz3x_studio.contracts.rollback_manifest import (
    AppLaunch,
    FactoryOriginalRef,
    InstallPackage,
    NotificationListenerSet,
    PermissionGrant,
)
from bz3x_studio.contracts.vehicle_profile import VehicleProfile
from bz3x_studio.modules import ModulePlan
from bz3x_studio.modules.apps import plan_apps, read_apps_state
from bz3x_studio.modules.cluster import plan_cluster, read_cluster_state
from bz3x_studio.modules.packages import GIB, space_problem
from bz3x_studio.modules.voice import plan_voice, read_voice_state
from bz3x_studio.orchestrator.actions import ActionContext, SecretResolver
from bz3x_studio.orchestrator.executor import Executor, RunResult
from bz3x_studio.orchestrator.journal import WalJournal
from bz3x_studio.orchestrator.plan import build_manifest
from tests.apk_builder import (
    ASSISTANT,
    COARSE,
    FINE,
    MIC,
    MUSIC,
    NAVI,
    assistant_apk,
    music_apk,
    navi_apk,
)
from tests.car.test_phase0_profile import passport
from tests.conftest import NOW
from tests.fake_car import FakeCar

DRIVER = 10
FACTORY = FactoryOriginalRef.model_validate(
    {
        "backup_id": "7d7a0c1e-55c7-4ad9-9df2-0a3a1f3c9b10",
        "content": "state_snapshot",
        "archive_relpath": "vehicles/v-0123456789abcdef0123/backups/FACTORY_ORIGINAL",
        "index_sha256": "a" * 64,
        "created_at": NOW.isoformat(),
    }
)


def repo_with(tmp_path: Path, *items: tuple[bytes, bool]) -> tuple[Path, AppCatalog]:
    repo = tmp_path / "offline_repo"
    for index, (data, assistant) in enumerate(items):
        source = tmp_path / "in" / f"{index}.apk"
        source.parent.mkdir(parents=True, exist_ok=True)
        source.write_bytes(data)
        add_app(repo, source, assistant=assistant, now=NOW)
    return repo, load_catalog(repo)


def profile_of(car: FakeCar) -> VehicleProfile:
    return passport(car, trust_vhal_vin=False).profile


def run(
    car: FakeCar,
    plan: ModulePlan,
    profile: VehicleProfile,
    repo: Path,
    tmp: Path,
    *,
    secrets: SecretResolver | None = None,
    rollback: bool = False,
) -> RunResult:
    catalog = load_catalog(repo)
    manifest = build_manifest(profile, plan.steps, FACTORY)
    ctx = ActionContext(car, assets=asset_resolver(repo, catalog))
    if secrets is not None:
        ctx = ActionContext(car, assets=asset_resolver(repo, catalog), secrets=secrets)
    journal = WalJournal(tmp / f"{manifest.manifest_id}.jsonl", manifest)
    executor = Executor(manifest, journal, ctx, notify=lambda _text: None)
    result = executor.apply()
    if rollback:
        executor.rollback()
    return result


def kinds(plan: ModulePlan) -> list[str]:
    return [step.action.kind for step in plan.steps]


# --- модуль 2, приборка -----------------------------------------------------------------


def test_cluster_on_qnx_only_reports_interfaces(tmp_path: Path) -> None:
    car = FakeCar.android11()
    _repo, catalog = repo_with(tmp_path, (assistant_apk(), True))
    profile = profile_of(car)
    state = read_cluster_state(car, profile, catalog.assistant)
    plan = plan_cluster(profile, state, catalog.assistant, can_hash=True)
    assert plan.steps == ()
    assert plan.skipped is not None
    assert "QNX" in plan.skipped
    services = next(note for note in plan.notes if note.startswith("Службы"))
    assert services == (
        "Службы, связанные с машиной: car_service, vendor.gac.vehicle@1.0::IVehicleExt/default."
    ), "activity не попадает: «ivi» ищется словом"
    assert car.writes() == []


def test_cluster_bridge_on_android_display(tmp_path: Path) -> None:
    car = FakeCar.android14()
    repo, catalog = repo_with(tmp_path, (assistant_apk(), True))
    profile = profile_of(car)
    app = catalog.assistant
    plan = plan_cluster(profile, read_cluster_state(car, profile, app), app, can_hash=True)
    assert kinds(plan) == ["install_package", "notification_listener", "app_launch"]
    assert plan.steps[0].canary
    launch = plan.steps[2].action
    assert isinstance(launch, AppLaunch)
    assert launch.display_id == 2, "номер дисплея приборки из паспорта, не 0"
    result = run(car, plan, profile, repo, tmp_path)
    assert result.outcome == "applied"
    assert [seq for seq, _detail in result.skipped] == [3], "закрытый дисплей: шаг пропущен"
    assert car.packages[ASSISTANT][DRIVER].installed
    assert not car.packages[ASSISTANT][0].installed, "только водителю"
    listeners = car.settings[("secure", DRIVER, "enabled_notification_listeners")]
    assert listeners == f"{ASSISTANT}/{ASSISTANT}.cluster.NavListener"

    again = plan_cluster(profile, read_cluster_state(car, profile, app), app, can_hash=True)
    assert again.steps == (), "ассистент уже стоит: запуск из shell не планируется"
    assert any("открывает само приложение ассистента" in note for note in again.notes)


def test_cluster_launch_where_system_allows_it(tmp_path: Path) -> None:
    car = FakeCar.android14(private_display_launch=True)
    profile = profile_of(car)
    repo, catalog = repo_with(tmp_path, (assistant_apk(), True))
    app = catalog.assistant
    assert app is not None
    plan = plan_cluster(profile, read_cluster_state(car, profile, app), app, can_hash=True)
    result = run(car, plan, profile, repo, tmp_path)
    assert result.outcome == "applied"
    assert not result.skipped
    assert f"{ASSISTANT}/.cluster.ClusterActivity" in car.activities[2]
    last = plan_cluster(profile, read_cluster_state(car, profile, app), app, can_hash=True)
    assert last.steps == ()


def test_cluster_refuses_stale_passport_and_missing_assistant(tmp_path: Path) -> None:
    car = FakeCar.android14()
    profile = profile_of(car)
    _repo, catalog = repo_with(tmp_path, (assistant_apk(), True))
    car.zones = {0: 1, 2: 5}
    stale = plan_cluster(
        profile,
        read_cluster_state(car, profile, catalog.assistant),
        catalog.assistant,
        can_hash=True,
    )
    assert stale.problems
    assert "AUXILIARY" in stale.problems[0]
    car.zones = {0: 1, 2: 2}
    none = plan_cluster(profile, read_cluster_state(car, profile, None), None, can_hash=True)
    assert none.skipped is not None
    assert "MISSING_ASSETS" in none.skipped
    no_hash = plan_cluster(
        profile,
        read_cluster_state(car, profile, catalog.assistant),
        catalog.assistant,
        can_hash=False,
    )
    assert no_hash.skipped is not None
    assert "sha256sum" in no_hash.skipped


# --- модуль 3, голос --------------------------------------------------------------------


def test_voice_installs_grants_background_and_launches(tmp_path: Path) -> None:
    car = FakeCar.android11(recording=("com.gac.voiceassistant",), focus_owners=("com.gac.media",))
    repo, catalog = repo_with(tmp_path, (assistant_apk(), True))
    profile = profile_of(car)
    app = catalog.assistant
    plan = plan_voice(profile, read_voice_state(car, profile, app), app, sdk=30, can_hash=True)
    assert kinds(plan) == [
        "install_package",
        "permission_grant",
        "appop_set",
        "appop_set",
        "appop_set",
        "appop_set",
        "deviceidle_whitelist",
        "setting_put",
        "setting_put",
        "app_launch",
    ]
    assert any("config/toy-token.txt" in note for note in plan.notes)
    assert any("com.gac.voiceassistant" in note for note in plan.notes)
    assert any("программа её не меняет" in note for note in plan.notes)
    assert run(car, plan, profile, repo, tmp_path).outcome == "applied"
    state = car.packages[ASSISTANT][DRIVER]
    assert state.granted[MIC]
    assert state.appops["RUN_ANY_IN_BACKGROUND"] == "allow"
    assert state.stopped is False
    assert state.appops["WRITE_SETTINGS"] == "allow"
    assert "user" in car.deviceidle[ASSISTANT]
    assert car.settings[("secure", DRIVER, A11Y)] == CARUI
    assert car.settings[("secure", DRIVER, "accessibility_enabled")] == "1"
    again = plan_voice(profile, read_voice_state(car, profile, app), app, sdk=30, can_hash=True)
    assert again.steps == ()


A11Y = "enabled_accessibility_services"
CARUI = f"{ASSISTANT}/{ASSISTANT}.CarUi"
TOKEN = "toy-test-token-0123456789abcdef"


def test_voice_keeps_other_services_delivers_token_and_rolls_back(tmp_path: Path) -> None:
    car = FakeCar.android11()
    car.settings[("secure", DRIVER, A11Y)] = "com.gac.reader/.Reader"
    car.settings[("secure", DRIVER, "accessibility_enabled")] = "1"
    repo, catalog = repo_with(tmp_path, (assistant_apk(), True))
    profile = profile_of(car)
    app = catalog.assistant
    digest = sha256_hex(TOKEN.encode())
    state = read_voice_state(car, profile, app)
    plan = plan_voice(profile, state, app, sdk=30, can_hash=True, token_sha256=digest)
    assert kinds(plan)[-3:] == ["setting_put", "app_launch", "app_configure"]
    manifest = build_manifest(profile, plan.steps, FACTORY)
    assert TOKEN not in manifest.model_dump_json(), "в плане только имя и SHA-256 ключа"

    result = run(car, plan, profile, repo, tmp_path, secrets={"toy_token": TOKEN}.get)
    assert result.outcome == "applied"
    assert car.settings[("secure", DRIVER, A11Y)] == "com.gac.reader/.Reader:" + CARUI
    marker = f"/storage/emulated/{DRIVER}/Android/data/{ASSISTANT}/files/token.sha256"
    assert car.packages[ASSISTANT][DRIVER].token_sha == digest, "ключ принял ConfigReceiver"
    assert marker not in car.files, "приложение версии 9 отметку в папку не пишет"
    for journal in tmp_path.glob("*.jsonl"):
        assert TOKEN not in journal.read_text(encoding="utf-8")
    again = plan_voice(
        profile,
        read_voice_state(car, profile, app),
        app,
        sdk=30,
        can_hash=True,
        token_sha256=digest,
    )
    assert again.steps == (), "ключ принят и службы включены: повторный визит ничего не делает"

    other = FakeCar.android11()
    other.settings[("secure", DRIVER, A11Y)] = "com.gac.reader/.Reader"
    plan = plan_voice(
        profile_of(other),
        read_voice_state(other, profile_of(other), app),
        app,
        sdk=30,
        can_hash=True,
        token_sha256=digest,
    )
    run(
        other,
        plan,
        profile_of(other),
        repo,
        tmp_path,
        secrets={"toy_token": TOKEN}.get,
        rollback=True,
    )
    assert other.settings[("secure", DRIVER, A11Y)] == "com.gac.reader/.Reader"
    assert ("secure", DRIVER, "accessibility_enabled") not in other.settings


def test_voice_token_changed_after_plan_rolls_back_without_leak(tmp_path: Path) -> None:
    car = FakeCar.android11()
    repo, catalog = repo_with(tmp_path, (assistant_apk(), True))
    profile = profile_of(car)
    app = catalog.assistant
    plan = plan_voice(
        profile,
        read_voice_state(car, profile, app),
        app,
        sdk=30,
        can_hash=True,
        token_sha256=sha256_hex(TOKEN.encode()),
    )
    changed = run(car, plan, profile, repo, tmp_path, secrets={"toy_token": TOKEN + "x"}.get)
    assert changed.outcome != "applied", "ключ изменился после плана: шаг не выполняется"
    assert "изменился" in (changed.reason or "")
    assert TOKEN not in (changed.reason or "")


def test_voice_grant_refusal_is_skipped_and_other_version_refused(tmp_path: Path) -> None:
    car = FakeCar.android11()
    car.fail["pm grant"] = (
        "Exception occurred while executing 'grant':\njava.lang.SecurityException: "
        "grantRuntimePermission: Neither user 2000 nor current process has "
        "android.permission.GRANT_RUNTIME_PERMISSIONS."
    )
    repo, catalog = repo_with(tmp_path, (assistant_apk(), True))
    profile = profile_of(car)
    app = catalog.assistant
    plan = plan_voice(profile, read_voice_state(car, profile, app), app, sdk=30, can_hash=True)
    result = run(car, plan, profile, repo, tmp_path)
    assert result.outcome == "applied"
    assert [seq for seq, _ in result.skipped] == [2], "отказ выдачи разрешения: шаг пропущен"
    assert not car.packages[ASSISTANT][DRIVER].granted.get(MIC)

    other = FakeCar.android11()
    other.add_package(ASSISTANT, DRIVER, version_code=9)
    profile = profile_of(other)
    refused = plan_voice(profile, read_voice_state(other, profile, app), app, sdk=30, can_hash=True)
    assert refused.skipped is not None
    assert "версии 9" in refused.skipped


def test_dry_run_does_not_install_twice(tmp_path: Path) -> None:
    car = FakeCar.android14()
    _repo, catalog = repo_with(tmp_path, (assistant_apk(), True))
    profile = profile_of(car)
    app = catalog.assistant
    plan = plan_voice(
        profile,
        read_voice_state(car, profile, app),
        app,
        sdk=34,
        can_hash=True,
        planned=frozenset({ASSISTANT}),
    )
    assert "install_package" not in kinds(plan)
    assert any("предыдущего модуля" in note for note in plan.notes)


# --- модуль 4, приложения ---------------------------------------------------------------


def test_apps_install_with_location_and_background(tmp_path: Path) -> None:
    car = FakeCar.android11()
    repo, catalog = repo_with(tmp_path, (navi_apk(), False), (music_apk(), False))
    profile = profile_of(car)
    apps = catalog.regular
    plan = plan_apps(profile, read_apps_state(car, profile, apps), apps, sdk=30, can_hash=True)
    assert [s.step_id for s in plan.steps if isinstance(s.action, InstallPackage)] == [
        "app-01-install",
        "app-02-install",
    ]
    granted = {s.action.permission for s in plan.steps if isinstance(s.action, PermissionGrant)}
    assert granted == {FINE, COARSE, MIC}, "POST_NOTIFICATIONS на Android 11 не выдаётся"
    assert run(car, plan, profile, repo, tmp_path).outcome == "applied"
    navi = car.packages[NAVI][DRIVER]
    assert navi.granted[FINE]
    assert navi.appops["RUN_ANY_IN_BACKGROUND"] == "allow"
    assert car.packages[MUSIC][DRIVER].installed
    assert "user" in car.deviceidle[MUSIC]
    again = plan_apps(profile, read_apps_state(car, profile, apps), apps, sdk=30, can_hash=True)
    assert again.steps == ()
    assert any("уже установлен" in note for note in again.notes)


def test_apps_skip_incompatible_system_and_other_builds(tmp_path: Path) -> None:
    car = FakeCar.android11()
    _repo, catalog = repo_with(tmp_path, (navi_apk(), False), (music_apk(), False))
    car.add_package(NAVI, 0, DRIVER, system=True, version_code=812)
    car.add_package(MUSIC, 0, version_code=950, apks=[b"other build"])
    profile = profile_of(car)
    # Каталог такой набор не примет; запись могла остаться от каталога под другую машину.
    x86 = catalog.regular[1].model_copy(
        update={"package": "ru.example.x86only", "abis": ("x86_64",)}
    )
    apps = (*catalog.regular, x86)
    plan = plan_apps(profile, read_apps_state(car, profile, apps), apps, sdk=30, can_hash=True)
    assert plan.steps == ()
    joined = " ".join(plan.notes)
    assert f"{NAVI} не ставится: {NAVI} в машине системный" in joined
    assert "другой сборки или подписи" in joined
    assert "x86_64" in joined


def test_same_build_for_other_user_uses_install_existing(tmp_path: Path) -> None:
    car = FakeCar.android11()
    data = music_apk()
    repo, catalog = repo_with(tmp_path, (data, False))
    car.add_package(MUSIC, 0, version_code=950, apks=[data])
    profile = profile_of(car)
    apps = catalog.regular
    plan = plan_apps(profile, read_apps_state(car, profile, apps), apps, sdk=30, can_hash=True)
    install = plan.steps[0].action
    assert isinstance(install, InstallPackage)
    assert install.method == "existing"
    assert install.apk_sha256 == (sha256_hex(data),)
    assert run(car, plan, profile, repo, tmp_path).outcome == "applied"
    assert ("pm", "install-existing", "--user", "10", MUSIC) in car.log


def test_space_reserve_blocks_module(tmp_path: Path) -> None:
    car = FakeCar.android11(data_free_kib=1024)
    _repo, catalog = repo_with(tmp_path, (navi_apk(), False))
    profile = profile_of(car)
    apps = catalog.regular
    plan = plan_apps(profile, read_apps_state(car, profile, apps), apps, sdk=30, can_hash=True)
    assert plan.problems
    assert "5 ГиБ запаса" in plan.problems[0]
    assert space_problem(10 * GIB, 1 * GIB) is None
    assert space_problem(None, 1) is not None
    assert space_problem(None, 0) is None


def test_listener_step_targets_driver(tmp_path: Path) -> None:
    car = FakeCar.android14()
    repo, catalog = repo_with(tmp_path, (assistant_apk(), True))
    profile = profile_of(car)
    app = catalog.assistant
    plan = plan_cluster(profile, read_cluster_state(car, profile, app), app, can_hash=True)
    listener = plan.steps[1].action
    assert isinstance(listener, NotificationListenerSet)
    assert listener.user_id == profile.users.driver_user_id == DRIVER
    assert repo.is_dir()
