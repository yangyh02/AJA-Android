"""Fetch only pinned official build inputs, verify both AARs and classes.jar.

Usage: python -B shizuku_deps.py --output PATH [--offline] [--cache PATH]
"""
import argparse
from hashlib import sha256
from io import BytesIO
from pathlib import Path
from tempfile import NamedTemporaryFile
from urllib.request import urlopen
from zipfile import ZipFile

VERSION = "13.1.5"
MAVEN = "https://repo.maven.apache.org/maven2/dev/rikka/shizuku"
GOOGLE = "https://dl.google.com/dl/android/maven2/androidx/annotation/annotation/1.3.0"
# SHA256 of the original AAR from Maven Central's Gradle module metadata,
# then SHA256 of the exact classes.jar contained in that archive.
SHIZUKU = {
    "api": ("4def9bde498ef8626614c2fc5db9af4749c86f16f6c33e3f5658d35e70bab59b",
            "4315fcd853f487321548be5a997749fe43105fa29aaaa6f6e7a8cdc958a38357"),
    "provider": ("b0f18cd9812464ec171c53cac93a819fe411718a3965c311f01eb4de265381b3",
                 "35aee86b938cb8d06b315c9d73c30f41ec7cfdc10009a5de83733bc5c4db5051"),
    "aidl": ("33fe7191cdd69fcb66d649264f3b0c47acb2f3d6343afc05b98dbbff6f221963",
             "584945c98f21b0c4e3ccdb74b51528f89852174c30bb2a4786c43a8ca456e496"),
    "shared": ("4659642c9339be0a26e9c65bb8648f7ad6d8f4a465f557993ccbc78802381635",
               "8557b8c715d374f8da18e148ca5b971d1c7435e91447e6d4f7664403c7328760"),
}
ANNOTATION = "97dc45afefe3a1e421da42b8b6e9f90491477c45fc6178203e3a5e8a05ee8553"


def verified(blob, digest, filename):
    if sha256(blob).hexdigest() != digest:
        raise ValueError(f"SHA-256 mismatch: {filename}")
    return blob


def write(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    with NamedTemporaryFile(dir=path.parent, delete=False) as tmp:
        tmp.write(data)
    Path(tmp.name).replace(path)


def prepare(output, cache=None, offline=False):
    files = []
    def ensure(url, archive_hash, jar_hash):
        name = url.rsplit("/", 1)[-1]
        jar = output / Path(name).with_suffix(".jar")
        if jar.exists():
            verified(jar.read_bytes(), jar_hash, jar)
        else:
            cached = cache / name if cache is not None else None
            if cached and cached.is_file():
                blob = verified(cached.read_bytes(), archive_hash, cached)
            elif offline:
                raise FileNotFoundError(f"Missing offline dependency: {name}")
            else:
                with urlopen(url, timeout=30) as response:
                    blob = verified(response.read(1024 * 1024), archive_hash, name)
                if cached:
                    write(cached, blob)
            if name.endswith(".aar"):
                with ZipFile(BytesIO(blob)) as archive:
                    blob = archive.read("classes.jar")
            write(jar, verified(blob, jar_hash, jar))
        files.append(jar)
    for artifact, hashes in SHIZUKU.items():
        ensure(f"{MAVEN}/{artifact}/{VERSION}/{artifact}-{VERSION}.aar", *hashes)
    ensure(f"{GOOGLE}/annotation-1.3.0.jar", ANNOTATION, ANNOTATION)
    return files


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--cache", type=Path)
    parser.add_argument("--offline", action="store_true")
    args = parser.parse_args()
    for file in prepare(args.output, args.cache, args.offline):
        print(file.resolve())
