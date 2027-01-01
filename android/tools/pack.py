"""Assemble an offline mobile distribution from a clean AJA checkout."""
import argparse
import ast
import hashlib
import json
import runpy
import tempfile
from pathlib import Path
from urllib.request import urlopen
from zipfile import ZipFile, ZIP_DEFLATED

ANDROID = Path(__file__).resolve().parents[1]
PYTHON = ANDROID / "app/src/main/python"
BUILD = ANDROID.parent / "build"
DEPS = BUILD / "wheels"
ABIS = ("arm64-v8a", "x86_64")
BOOT = {"_bz2", "_ctypes", "_datetime", "_lzma", "_random", "_sha512", "_struct",
        "binascii", "math", "mmap", "zlib"}


def write(file, data):
    file.parent.mkdir(parents=True, exist_ok=True)
    file.write_bytes(data)


def dependencies():
    specs = json.loads(Path(__file__).with_name("deps.json").read_text())
    for spec in specs:
        url = spec["url"]
        dest = DEPS / url.split("/")[-1]
        if not dest.exists():
            print("Fetching", dest.name, flush=True)
            with urlopen(url, timeout=100) as response:
                data = response.read()
            if hashlib.sha256(data).hexdigest() != spec["sha256"]:
                raise ValueError(dest)
            write(dest, data)
        if hashlib.sha256(dest.read_bytes()).hexdigest() != spec["sha256"]:
            raise ValueError(dest)
    return [DEPS / spec["url"].split("/")[-1] for spec in specs]


def runtime(out):
    deps = dependencies()
    assets = out / "assets/chaquopy"
    assets.mkdir(parents=True, exist_ok=True)
    def cp(src, dst):
        write(dst, (DEPS / src).read_bytes())
    cp("bootstrap-16.1.0-3.10.imy", assets / "bootstrap.imy")
    cp("target-3.10.15-1-stdlib-pyc.zip", assets / "stdlib-common.imy")
    cp("chaquopy_java-16.1.0.jar", out / "chaquopy.jar")
    with ZipFile(DEPS / "gradle-16.1.0-sources.jar") as gradle:
        write(assets / "cacert.pem", gradle.read("com/chaquo/python/cacert.pem"))
    with ZipFile(DEPS / "onnxruntime-android-1.22.0.aar") as ort:
        write(out / "ort.jar", ort.read("classes.jar"))
        for path in ort.namelist():
            if path.endswith(".so") and path.split("/")[1] in ABIS:
                write(out / path.replace("jni/", "lib/"), ort.read(path))
    # Use the bootstrap and import layout of Chaquopy 16.1 with CPython 3.10.
    with ZipFile(assets / "requirements-common.imy", "w"):
        pass
    for abi in ABIS:
        lib = out / "lib" / abi
        boot = assets / "bootstrap-native" / abi
        cp(f"libchaquopy_java-16.1.0-3.10-{abi}.so", lib / "libchaquopy_java.so")
        cp(f"chaquopy-16.1.0-3.10-{abi}.so", boot / "java/chaquopy.so")
        with ZipFile(DEPS / f"target-3.10.15-1-{abi}.zip") as target, \
                ZipFile(assets / f"stdlib-{abi}.imy", "w", ZIP_DEFLATED) as std:
            for p in target.namelist():
                if not p.endswith(".so"):
                    continue
                name = p.split("/")[-1]
                if p.startswith("jniLibs/"):
                    write(lib / name, target.read(p))
                elif p.startswith("lib-dynload/"):
                    if name.split(".")[0] in BOOT:
                        write(boot / name, target.read(p))
                    else:
                        std.writestr(name, target.read(p))
        with ZipFile(assets / f"requirements-{abi}.imy", "w", ZIP_DEFLATED) as req:
            for wheel in deps:
                if not wheel.name.endswith(abi.replace("-", "_") + ".whl"):
                    continue
                with ZipFile(wheel) as archive:
                    for name in archive.namelist():
                        if name.endswith("/") or "/tests/" in name or name.startswith("cv2/data/haarcascade_"):
                            continue
                        req.writestr(name, archive.read(name))


def checked(src, old, new):
    if src.count(old) != 1:
        raise ValueError("Desktop adapter out of sync: " + old)
    return src.replace(old, new)


def pack_resources(out, root, model, version):
    """Keep executable modules in the APK. Export independently signable data."""
    import re
    if not re.fullmatch(r"[0-9]{1,12}(?:\.[0-9]{1,9}){1,3}", version):
        raise ValueError("Invalid resource version")
    assets = out / "assets"
    note = "AJA-RES-1\n" + version + "\n"
    (assets / "version.txt").write_text(note + "full\n", encoding="utf8", newline="\n")
    with ZipFile(assets / "baseline.zip", "w", ZIP_DEFLATED) as full, \
            ZipFile(out / "scenes.zip", "w", ZIP_DEFLATED) as scenes:
        full.writestr("version.txt", note + "full\n")
        scenes.writestr("version.txt", note + "scenes\n")
        for folder in ("templates", "resources/scenes"):
            for file in sorted((root / folder).rglob("*")):
                if file.suffix not in (".png", ".json") or file.name == "frame.png":
                    continue
                name = file.relative_to(root).as_posix()
                scenes.write(file, name)
                full.write(file, name)
        full.write(root / "resources/hero_live.npz", "resources/hero_live.npz")
        for file in sorted((root / "merlin/models").glob("*")):
            if file.suffix in (".npz", ".onnx") and file.name != "ch_PP-OCRv3_rec_infer.onnx":
                full.write(file, file.relative_to(root).as_posix())
        full.write(model, "merlin/models/ch_PP-OCRv3_rec_infer.onnx")
        for name in ("merlin/models/hero_encoder.onnx", "merlin/models/warehouse_rim.onnx"):
            if name not in full.namelist():
                raise ValueError("Missing public resource: " + name)
    print("Resource version", version, "scenes", len(scenes.namelist()), "full", len(full.namelist()))


def package(out, root, model, version, task_version="20270101.6"):
    assets = out / "assets"
    chaquo = assets / "chaquopy"
    with ZipFile(chaquo / "app.imy", "w", ZIP_DEFLATED) as z:
        z.write(PYTHON / "mobile_runtime.py", "mobile_runtime.py")
    build = dict(python_version="3.10", extract_packages=[], assets={
        p.relative_to(chaquo).as_posix(): hashlib.sha1(p.read_bytes()).hexdigest()
        for p in sorted(chaquo.rglob("*")) if p.is_file() and p.name != "build.json"
    })
    (chaquo / "build.json").write_text(json.dumps(build, indent=2), encoding="utf8")
    meta = runpy.run_path(str(root / "hero_metadata.py"))
    races = dict(yg="耀光", ly="绿裔", mx="蛮血", wl="亡灵", bs="半神", em="恶魔", xk="虚空")
    jobs = dict(tk="坦克", fz="辅助", ss="射手", fs="法师", yx="游侠", zs="战士")
    heroes = [dict(id=k, name=v, race=races.get(meta["HERO_RACE"].get(k), "其他"),
                   job=jobs.get(meta["HERO_JOB"].get(k), "其他"), common=k in meta["PUSH_COMMON_HEROES"])
              for k, v in meta["HERO_CN_NAMES"].items()]
    (assets / "heroes.json").write_text(json.dumps(heroes, ensure_ascii=False), encoding="utf8")
    # No private annotations, personal roster, configuration, game frames or logs.
    (assets / "task-version.txt").write_text(task_version, encoding="ascii")
    with ZipFile(assets / "engine.zip", "w", ZIP_DEFLATED) as z:
        z.write(root / "recognition.py", "desktop_recognition.py")
        z.write(PYTHON / "phone_recognition.py", "recognition.py")
        z.write(PYTHON / "phone_layout.py", "phone_layout.py")
        z.write(PYTHON / "phone_hall.py", "phone_hall.py")
        for file in ("hero_metadata.py", "navigation.py",
                     "navigation.json", "scene_outcomes.json"):
            z.write(root / file, file)
        for file in sorted((root / "merlin").glob("**/*.py")):
            rel = file.relative_to(root).as_posix()
            if rel.startswith("merlin/ui/") or file.name == "device.py":
                continue
            src = file.read_text(encoding="utf8")
            if file.name in ("metric.py", "warehouse_rim.py"):
                src = "\n".join(l for l in src.splitlines() if "data = np.frombuffer(" not in l) + "\n"
                src = checked(src, "self.net = cv2.dnn.readNetFromONNX(data)",
                              "from onnxruntime import Net\n        self.net = Net(path)")
            if rel in ("merlin/tasks/daily.py", "merlin/tasks/push.py"):
                if file.name == "daily.py":
                    src = checked(src, "frame = device.read(vision)",
                                  "frame = device.read(vision)\n            if frame is None:\n                continue")
                # Desktop logs intent before ADB. On Android, carry that label
                # to the bridge so the log says whether dispatch was accepted.
                push = file.name == "push.py"
                prefix = '\n            f"{display_scene} · {action}' if push else 'f"{scene} · {label}'
                src = checked(src, "log(" + prefix, "gesture_label = (" + prefix)
                for call in ("device.swipe(*swipe)", "device.tap(hit.box)"):
                    revert = "                vars(task).update(previous_state)\n" if push else ""
                    src = checked(src, call, "if not " + call[:-1] + ", label=gesture_label):\n" + revert + "                continue")
                observe = "obs = task.navigator.observe(vision, frame" + (", args.mode)" if file.name == "push.py" else ")")
                src = checked(src, observe, observe + "\n        device.diagnose(obs, frame)")
            if file.name == "roster_data.py":
                src = checked(src, 'Path(__file__).resolve().parents[1]', 'Path(__file__).resolve().parents[2]')
            ast.parse(src, feature_version=(3, 10))
            z.writestr(rel, src)
        z.write(PYTHON / "phone_device.py", "merlin/device.py")
        for name in ("rapidocr_onnxruntime.py", "onnxruntime.py", "phone_session.py",
                     "phone_progress.py", "stage_reader.py"):
            z.write(PYTHON / name, name)
        if "merlin/tasks/push.py" not in z.namelist():
            raise ValueError("Missing push task")
    with ZipFile(assets / "engine.zip") as engine, ZipFile(out / "tasks.zip", "w", ZIP_DEFLATED) as tasks:
        tasks.writestr("version.txt", "AJA-TASK-1\n" + task_version + "\n")
        for name in ("navigation.json", "scene_outcomes.json", "navigation.py",
                     *(f"merlin/tasks/{m}.py" for m in ("arena","daily","guild","push","roster_scan","routine"))):
            payload = engine.read(name)
            if name == "merlin/tasks/guild.py":
                # AJA-TASK-1 allows no extra modules. Carry the current board
                # reader with the guild task so older APKs skip footer OCR too.
                reader = checked(engine.read("merlin/bounty.py").decode("utf8"),
                                 "from merlin.hunt_counter import read_search",
                                 engine.read("merlin/hunt_counter.py").decode("utf8"))
                payload = checked(payload.decode("utf8"),
                                  "from merlin.bounty import BountyReader, green", reader)
                ast.parse(payload, feature_version=(3, 10))
            tasks.writestr(name, payload)
    pack_resources(out, root, model, version)
    print("Android engine", len(heroes), "heroes", len(z.namelist()), "files")


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", type=Path, default=ANDROID.parent)
    ap.add_argument("--ocr-model", type=Path)
    ap.add_argument("--resource-version", default="20270101.6")
    ap.add_argument("--task-version", default="20270101.6")
    ap.add_argument("--resources-only", action="store_true")
    ap.add_argument("--runtime-only", action="store_true")
    args = ap.parse_args()
    out = BUILD / "mobile-runtime"
    if not (out / "complete").is_file():
        out.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=out.parent) as tmp:
            stage = Path(tmp) / "runtime"
            runtime(stage)
            (stage / "complete").touch()
            stage.rename(out)
    if not args.runtime_only:
        model = args.ocr_model
        if not model:
            import importlib.util
            ocr = importlib.util.find_spec("rapidocr_onnxruntime")
            model = Path(ocr.origin).parent / "models/ch_PP-OCRv3_rec_infer.onnx"
        if args.resources_only:
            pack_resources(out, args.root.resolve(), model, args.resource_version)
        else:
            import re
            if not re.fullmatch(r"[0-9]{1,12}(?:\.[0-9]{1,9}){1,3}", args.task_version):
                raise ValueError("Invalid task version")
            package(out, args.root.resolve(), model, args.resource_version, args.task_version)
