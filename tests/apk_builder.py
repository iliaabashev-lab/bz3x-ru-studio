"""Настоящие APK для тестов: ZIP с двоичным AndroidManifest.xml (AXML) по формату AOSP.

Кодировщик пишет блоки так же, как aapt2: пул строк (UTF-8 или UTF-16), карта
номеров ресурсов для атрибутов android:*, узлы начала и конца элементов.
Даты в ZIP постоянные, поэтому одинаковый APK даёт одинаковый SHA-256.
"""

from __future__ import annotations

import io
import struct
import zipfile
from collections.abc import Sequence
from dataclasses import dataclass, field

from bz3x_studio.apps.catalog import DICTIONARIES

ANDROID_NS = "http://schemas.android.com/apk/res/android"
ATTR_IDS = {
    "name": 0x01010003,
    "permission": 0x01010006,
    "exported": 0x01010010,
    "value": 0x01010024,
    "minSdkVersion": 0x0101020C,
    "versionCode": 0x0101021B,
    "versionName": 0x0101021C,
    "targetSdkVersion": 0x01010270,
    "required": 0x0101028E,
    "foregroundServiceType": 0x01010599,
}
NO_INDEX = 0xFFFFFFFF
ZIP_DATE = (2026, 1, 1, 0, 0, 0)

MIC = "android.permission.RECORD_AUDIO"
FINE = "android.permission.ACCESS_FINE_LOCATION"
COARSE = "android.permission.ACCESS_COARSE_LOCATION"
NOTIFY = "android.permission.POST_NOTIFICATIONS"
ASSISTANT = "ru.bz3x.assistant"
NAVI = "ru.yandex.yandexnavi"
MUSIC = "ru.yandex.music"


@dataclass
class Node:
    tag: str
    # (имя, значение, из пространства android)
    attrs: list[tuple[str, object, bool]] = field(default_factory=list)
    children: list[Node] = field(default_factory=list)


@dataclass(frozen=True)
class Comp:
    kind: str
    name: str
    exported: bool | None = None
    permission: str | None = None
    fgs: int = 0
    actions: tuple[str, ...] = ()


class _Strings:
    def __init__(self, first: Sequence[str]) -> None:
        self.items: list[str] = list(first)

    def index(self, text: str) -> int:
        if text not in self.items:
            self.items.append(text)
        return self.items.index(text)


def _walk(node: Node) -> list[Node]:
    found = [node]
    for child in node.children:
        found += _walk(child)
    return found


def _length_utf8(value: int) -> bytes:
    return bytes([value]) if value < 0x80 else bytes([0x80 | (value >> 8), value & 0xFF])


def _pool(strings: list[str], utf8: bool) -> bytes:
    data = b""
    offsets: list[int] = []
    for text in strings:
        offsets.append(len(data))
        if utf8:
            raw = text.encode("utf-8")
            data += _length_utf8(len(text)) + _length_utf8(len(raw)) + raw + b"\0"
        else:
            data += struct.pack("<H", len(text)) + text.encode("utf-16-le") + b"\0\0"
    data += b"\0" * (-len(data) % 4)
    header = 28
    start = header + 4 * len(strings)
    flags = 0x100 if utf8 else 0
    body = struct.pack(f"<{len(offsets)}I", *offsets) + data
    return (
        struct.pack(
            "<HHIIIIII", 0x0001, header, header + len(body), len(strings), 0, flags, start, 0
        )
        + body
    )


def encode_axml(root: Node, *, utf8: bool = True, obfuscate: bool = False) -> bytes:
    nodes = _walk(root)
    android_names: list[str] = []
    for node in nodes:
        for name, _value, android in node.attrs:
            if android and name not in android_names:
                android_names.append(name)
    strings = _Strings(android_names)
    ns_uri = strings.index(ANDROID_NS)
    ns_prefix = strings.index("android")

    def value_of(value: object) -> tuple[int, int, int]:
        if isinstance(value, bool):
            return NO_INDEX, 0x12, 0xFFFFFFFF if value else 0
        if isinstance(value, int):
            return NO_INDEX, 0x10, value
        index = strings.index(str(value))
        return index, 0x03, index

    def element(node: Node) -> bytes:
        attrs = b""
        for name, value, android in node.attrs:
            name_index = strings.index(name)
            raw, kind, data = value_of(value)
            ns = ns_uri if android else NO_INDEX
            attrs += struct.pack("<IIIHBBI", ns, name_index, raw, 8, 0, kind, data)
        ext = struct.pack(
            "<IIHHHHHH", NO_INDEX, strings.index(node.tag), 20, 20, len(node.attrs), 0, 0, 0
        )
        start_body = ext + attrs
        start = struct.pack("<HHIII", 0x0102, 16, 16 + len(start_body), 1, NO_INDEX) + start_body
        inner = b"".join(element(child) for child in node.children)
        end = struct.pack(
            "<HHIIIII", 0x0103, 16, 24, 1, NO_INDEX, NO_INDEX, strings.index(node.tag)
        )
        return start + inner + end

    body = element(root)
    if obfuscate:
        for index in range(len(android_names)):
            strings.items[index] = ""
    namespace = struct.pack("<HHIIIII", 0x0100, 16, 24, 1, NO_INDEX, ns_prefix, ns_uri)
    namespace_end = struct.pack("<HHIIIII", 0x0101, 16, 24, 1, NO_INDEX, ns_prefix, ns_uri)
    resource_ids = [ATTR_IDS[name] for name in android_names]
    resource_map = struct.pack("<HHI", 0x0180, 8, 8 + 4 * len(resource_ids)) + struct.pack(
        f"<{len(resource_ids)}I", *resource_ids
    )
    content = _pool(strings.items, utf8) + resource_map + namespace + body + namespace_end
    return struct.pack("<HHI", 0x0003, 8, 8 + len(content)) + content


def manifest_node(
    package: str,
    version_code: int,
    *,
    version_name: str = "1.0",
    split: str | None = None,
    min_sdk: int | str = 26,
    target_sdk: int = 30,
    permissions: Sequence[str] = (),
    libraries: Sequence[tuple[str, bool]] = (),
    meta: Sequence[tuple[str, str]] = (),
    components: Sequence[Comp] = (),
) -> Node:
    root = Node(
        "manifest",
        [
            ("versionCode", version_code, True),
            ("versionName", version_name, True),
            ("package", package, False),
        ],
    )
    if split is not None:
        root.attrs.append(("split", split, False))
    root.children.append(
        Node("uses-sdk", [("minSdkVersion", min_sdk, True), ("targetSdkVersion", target_sdk, True)])
    )
    root.children += [Node("uses-permission", [("name", name, True)]) for name in permissions]
    application = Node("application", [("label", "Test", False)])
    application.children += [
        Node("uses-library", [("name", name, True), ("required", required, True)])
        for name, required in libraries
    ]
    application.children += [
        Node("meta-data", [("name", name, True), ("value", value, True)]) for name, value in meta
    ]
    for comp in components:
        node = Node(comp.kind, [("name", comp.name, True)])
        if comp.exported is not None:
            node.attrs.append(("exported", comp.exported, True))
        if comp.permission is not None:
            node.attrs.append(("permission", comp.permission, True))
        if comp.fgs:
            node.attrs.append(("foregroundServiceType", comp.fgs, True))
        if comp.actions:
            node.children.append(
                Node(
                    "intent-filter",
                    children=[Node("action", [("name", a, True)]) for a in comp.actions],
                )
            )
        application.children.append(node)
    root.children.append(application)
    return root


def build_apk(
    package: str,
    version_code: int,
    *,
    abis: Sequence[str] = (),
    utf8: bool = True,
    obfuscate: bool = False,
    payload: int = 2048,
    version_name: str = "1.0",
    split: str | None = None,
    min_sdk: int | str = 26,
    target_sdk: int = 30,
    permissions: Sequence[str] = (),
    libraries: Sequence[tuple[str, bool]] = (),
    meta: Sequence[tuple[str, str]] = (),
    components: Sequence[Comp] = (),
    assets: Sequence[tuple[str, str]] = (),
) -> bytes:
    """APK как ZIP: манифест AXML, classes.dex, assets и библиотеки в lib/<abi>/."""
    node = manifest_node(
        package,
        version_code,
        version_name=version_name,
        split=split,
        min_sdk=min_sdk,
        target_sdk=target_sdk,
        permissions=permissions,
        libraries=libraries,
        meta=meta,
        components=components,
    )
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", zipfile.ZIP_STORED) as archive:
        entries = [("AndroidManifest.xml", encode_axml(node, utf8=utf8, obfuscate=obfuscate))]
        entries.append(
            ("classes.dex", (package.encode() * (payload // len(package) + 1))[:payload])
        )
        entries += [(f"lib/{abi}/libcore.so", b"\x7fELF" + abi.encode()) for abi in abis]
        entries += [(name, text.encode()) for name, text in assets]
        for name, data in entries:
            archive.writestr(zipfile.ZipInfo(name, date_time=ZIP_DATE), data)
    return buffer.getvalue()


def assistant_apk(
    version_code: int = 3, *, bridge: bool = True, mic: bool = True, dictionary: bool = True
) -> bytes:
    permissions = [
        "android.permission.FOREGROUND_SERVICE",
        "android.permission.SYSTEM_ALERT_WINDOW",
        "android.permission.RECEIVE_BOOT_COMPLETED",
        "android.permission.INTERNET",
    ]
    if mic:
        permissions.insert(0, MIC)
    components = [
        Comp("activity", ".MainActivity", True, actions=("android.intent.action.MAIN",)),
        Comp("service", ".voice.VoiceService", False, fgs=0x80),
        Comp(
            "receiver",
            ".BootReceiver",
            True,
            actions=(
                "android.intent.action.BOOT_COMPLETED",
                "android.intent.action.LOCKED_BOOT_COMPLETED",
            ),
        ),
    ]
    if bridge:
        components += [
            Comp(
                "service",
                ".cluster.NavListener",
                True,
                permission="android.permission.BIND_NOTIFICATION_LISTENER_SERVICE",
            ),
            Comp("activity", ".cluster.ClusterActivity", False),
        ]
    return build_apk(
        ASSISTANT,
        version_code,
        abis=("arm64-v8a",),
        min_sdk=29,
        permissions=permissions,
        components=components,
        assets=[(name, "空调\tКлимат\n") for name in DICTIONARIES] if dictionary else (),
    )


def navi_apk(version_code: int = 812) -> bytes:
    return build_apk(
        NAVI,
        version_code,
        abis=("arm64-v8a", "armeabi-v7a"),
        min_sdk=24,
        permissions=(FINE, COARSE, MIC, NOTIFY, "android.permission.INTERNET"),
        meta=(("com.google.android.gms.version", "@0x7f0b0001"),),
        payload=8192,
    )


def music_apk(version_code: int = 950) -> bytes:
    return build_apk(
        MUSIC,
        version_code,
        abis=("arm64-v8a",),
        min_sdk=26,
        permissions=("android.permission.INTERNET",),
        payload=4096,
    )
