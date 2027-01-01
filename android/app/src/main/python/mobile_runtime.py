"""APK runtime with separately verified publisher task updates. Visual packs are data only."""
from io import BytesIO
import gc
import importlib
import json
import os
import re
import sys
from pathlib import Path
from zipfile import ZipFile
from tempfile import TemporaryDirectory
from shutil import copyfileobj, rmtree

os.environ["OPENBLAS_NUM_THREADS"] = "1"
os.environ["OMP_NUM_THREADS"] = "1"

_MODELS = {
    "resources/hero_live.npz", "merlin/models/arena_price.npz",
    "merlin/models/warehouse_layout.npz", "merlin/models/hero_encoder.onnx",
    "merlin/models/warehouse_rim.onnx", "merlin/models/ch_PP-OCRv3_rec_infer.onnx",
}
_VISUAL = re.compile(r"(?:templates/[a-zA-Z0-9_-]{1,96}\.png|resources/scenes/[0-9a-f]{32}/"
                     r"(?:labels\.json|[a-zA-Z0-9_-]{1,96}\.png))")
_VERSION = r"[0-9]{1,12}(?:\.[0-9]{1,9}){1,3}"
_GENERATION = re.compile(r"engine-[a-f0-9]{8}(?:-[a-f0-9]{8}-[a-f0-9]{24})?")
_RECONNECT = "resources/scenes/0efb1425785749e9825724c8c276591f/"


def _selection(directory, override):
    pointer = directory / "current"
    raw = str(override) if override is not None else (
        pointer.read_text("utf8") if pointer.exists() else "-\n-")
    if len(raw) > 512 or len(raw.splitlines()) != 2:
        raise ValueError("资源配置异常，请运行设备自检")
    result = []
    for kind, key in zip(("full", "scenes"), raw.splitlines()):
        if key == "-":
            result.append(None)
        elif re.fullmatch(kind + "_" + _VERSION + r"_[0-9a-f-]{36}\.zip", key):
            result.append(directory / key)
        else:
            raise ValueError("资源标识无效，请运行设备自检")
    return result


def _extract_data(path, folder, kind, include_visual):
    # External archives are private, normalized copies of individually verified
    # JAR entries. Recheck the allowed paths with the consumer's own ZIP reader.
    with ZipFile(path) as archive:
        names = archive.namelist()
        if len(names) > 4096 or len(set(names)) != len(names):
            raise ValueError("资源条目无效")
        if sum(i.file_size for i in archive.infolist()) > 128 << 20:
            raise ValueError("资源过大")
        rows = archive.read("version.txt").decode("utf8").strip().splitlines()
        if (len(rows) != 3 or rows[0] != "AJA-RES-1" or not re.fullmatch(_VERSION, rows[1])
                or rows[2] != kind):
            raise ValueError("不支持的资源格式")
        if set(names) & _MODELS != (_MODELS if kind == "full" else set()):
            raise ValueError("模型不完整")
        for name in names:
            if name == "version.txt":
                continue
            if _VISUAL.fullmatch(name):
                if not include_visual:
                    continue
            elif name not in _MODELS:
                raise ValueError("不支持的资源文件")
            target = folder / name
            target.parent.mkdir(parents=True, exist_ok=True)
            with archive.open(name) as src, target.open("xb") as dst:
                copyfileobj(src, dst, length=256 * 1024)


def _validate(folder):
    scenes = set()
    for label in (folder / "resources/scenes").glob("*/labels.json"):
        doc = json.loads(label.read_text("utf8"))
        scenes.add(doc["scene"])
        for item in doc["items"]:
            if "file" in item:
                name = item["file"]
                if (not re.fullmatch(r"[A-Za-z0-9_-]{1,96}\.png", name)
                        or not (label.parent / name).is_file()):
                    raise ValueError("场景缺少对应图片")
    if not {"目录", "家园", "邮件", "好友列表", "战斗结束-失败", "竞技场",
            "通关阵容", "挂机关卡", "英雄厅堂", "狩猎悬赏", "女神试炼", "结社战线"} <= scenes:
        raise ValueError("缺少任务所需场景")
    if not any((folder / "templates").glob("*.png")):
        raise ValueError("缺少角色模板")
    return scenes


def _supplement(archive, base, folder, available):
    # An older external visual pack can predate new tasks. Fill gaps locally.
    required = {
        "网络断连": _RECONNECT,
        "任务-翻翻乐": "resources/scenes/181122d5ae3649eab193ee3f422d807a/",
        "任务-每日任务": "resources/scenes/f98e4fea6f854504878c2574f99191aa/",
        "任务-翻翻乐-种族事件": "resources/scenes/c8377f10c3d9438eaf8ac51ad2a3a157/",
    }
    missing = tuple(v for k, v in required.items() if k not in available)
    with archive.open(base) as payload, ZipFile(payload) as bundled:
        extra = (
            "resources/scenes/d922a2c3003e4bcbbef1797f53e4a923/",
            "resources/scenes/ac20666c2ee249028990db143cd690e5/",
            "resources/scenes/42fb9ed464c646368556a9bff6376a96/",
            "resources/scenes/6dbddd5aeebf4dbe877d0e28e987af33/",
            "resources/scenes/0a94eae1ec004a95b42ed051139a93cd/",
            "resources/scenes/df75e6c826f24d968e6d2afb08fec099/",
            "resources/scenes/dc11d3ad4a844cc7ae7e2de90473e6f0/",
            "resources/scenes/a605ebaf532f47dd96906c822d0b094d/",
        )
        # Preserve an installed pack's templates while filling in new controls
        # added to the shared atlas by a newer APK.
        atlas = extra[0]
        label = atlas + "labels.json"
        target_label = folder / label
        if target_label.exists() and label in bundled.namelist():
            existing = json.loads(target_label.read_text("utf8"))
            names = {item["name"] for item in existing["items"]}
            for item in json.loads(bundled.read(label))["items"]:
                if item["name"] in names:
                    continue
                entry = atlas + item["file"]
                if not _VISUAL.fullmatch(entry):
                    raise ValueError("内置控件路径无效")
                if not (folder / entry).exists():
                    (folder / entry).write_bytes(bundled.read(entry))
                existing["items"].append(item)
            target_label.write_text(json.dumps(existing, ensure_ascii=False), encoding="utf8")
        pending = missing + tuple(d for d in extra if not (folder/d/"labels.json").exists())
        for name in bundled.namelist():
            if name.startswith(pending) and _VISUAL.fullmatch(name):
                target = folder / name
                target.parent.mkdir(parents=True, exist_ok=True)
                with bundled.open(name) as src, target.open("xb") as dst:
                    copyfileobj(src, dst)


def _unload(home, dest):
    # The Java runtime lock guarantees no running task or self-test here.
    # Drop packages as well as leaf modules (notably merlin and merlin.tasks
    # are namespace packages, so they have no __file__).
    old = [s for s in sys.path if s and Path(s).parent == home
           and _GENERATION.fullmatch(Path(s).name) and s != str(dest)]
    if not old:
        return
    prefixes = tuple(s + os.sep for s in old)
    for name, module in tuple(sys.modules.items()):
        file = getattr(module, "__file__", None)
        if name in ("merlin", "merlin.tasks") or (file and str(file).startswith(prefixes)):
            sys.modules.pop(name, None)
    sys.path[:] = [p for p in sys.path if p not in old]
    for p in list(sys.path_importer_cache):
        if p in old or str(p).startswith(prefixes):
            sys.path_importer_cache.pop(p, None)
    importlib.invalidate_caches()
    gc.collect()


_TASKS = {"navigation.py", "navigation.json", "scene_outcomes.json"} | {
    "merlin/tasks/" + name + ".py" for name in ("arena","daily","guild","push","roster_scan","routine")
}


def _tasks(payload):
    # Only TaskPack.verify can supply this in-memory stream. Never open a code
    # file named by a visual pack, URI, user setting or remote endpoint.
    if payload is None:
        return {}
    with ZipFile(BytesIO(bytes(payload))) as package:
        names = package.namelist()
        if set(names) != _TASKS or len(names) != len(_TASKS):
            raise ValueError("任务模块清单错误")
        modules = {name:package.read(name) for name in names}
    for name, content in modules.items():
        if name.endswith(".py"):
            compile(content, name, "exec")
        elif not isinstance(json.loads(content), dict):
            raise ValueError("导航配置错误")
    return modules


def load(home, apk, candidate=None, fresh=False, task_bytes=None, checking_tasks=False):
    import hashlib
    home = Path(str(home))
    full, scenes = _selection(home / "aja-data", candidate)
    external = full is not None or scenes is not None
    modules = _tasks(task_bytes)
    digest = hashlib.sha256(f"{full}\n{scenes}".encode())
    for name in sorted(modules):
        digest.update(hashlib.sha256(modules[name]).digest())
    key = digest.hexdigest()[:24]
    with ZipFile(str(apk)) as archive:
        code = archive.getinfo("assets/engine.zip")
        base = archive.getinfo("assets/baseline.zip")
        dest = home / f"engine-{code.CRC:08x}-{base.CRC:08x}-{key}"
        if not dest.is_dir():
            with TemporaryDirectory(dir=home) as temporary:
                folder = Path(temporary) / "engine"
                cache = Path(temporary) / "engine.zip"
                with archive.open(code) as src, cache.open("wb") as out:
                    copyfileobj(src, out, length=256 * 1024)
                with ZipFile(cache) as engine:
                    engine.extractall(folder)
                for name, content in modules.items():
                    target = folder / name
                    if not target.is_file():
                        raise ValueError("任务与当前 AJA 不兼容")
                    target.write_bytes(content)
                if full is None:
                    full = Path(temporary) / "baseline.zip"
                    with archive.open(base) as src, full.open("wb") as out:
                        copyfileobj(src, out, length=256 * 1024)
                _extract_data(full, folder, "full", scenes is None)
                if scenes:
                    _extract_data(scenes, folder, "scenes", True)
                available = _validate(folder)
                if external:
                    _supplement(archive, base, folder, available)
                    _validate(folder)
                folder.rename(dest)
    if any((dest / name).read_bytes() != content for name, content in modules.items()):
        raise ValueError("任务文件已损坏，请运行设备自检")
    # A new queue may follow SCREEN_OFF without restarting the interpreter.
    # Reload only the extracted AJA modules while holding TaskEngine.pythonLock.
    # Native packages, extracted files and user configuration stay in place.
    _unload(home, None if fresh else dest)
    if str(dest) not in sys.path:
        sys.path.insert(0, str(dest))
    import phone_session
    if candidate is None and not checking_tasks:
        # Never remove the current generation during a prospective self-test.
        # Only our direct engine caches qualify. User config is outside these.
        for entry in home.glob("engine-*"):
            if entry != dest and _GENERATION.fullmatch(entry.name) and not entry.is_symlink():
                rmtree(entry, ignore_errors=True)
    return phone_session
