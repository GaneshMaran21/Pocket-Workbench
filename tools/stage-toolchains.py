#!/usr/bin/env python3
"""Build optional Android-native development toolchains from verified Termux packages."""
import argparse
import hashlib
import json
import lzma
from pathlib import Path, PurePosixPath
import posixpath
import re
import shutil
import struct
import subprocess
import tarfile
import tempfile
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parents[1]
REPO = "https://packages.termux.dev/apt/termux-main/"
KEY_SOURCE = "https://raw.githubusercontent.com/termux/termux-packages/master/packages/termux-keyring/"
PREFIX = "data/data/com.termux/files/usr/"
ARCHITECTURES = {
    "aarch64": ("arm64-v8a", "aarch64-linux-android", 183),
    "x86_64": ("x86_64", "x86_64-linux-android", 62),
}
ROOT_PACKAGES = ("git", "python", "python-pip", "nodejs-lts", "npm", "termux-licenses")
KEYS = ("agnostic-apollo", "grimler", "kcubeterm", "landfillbaby", "mradityaalok", "2096779623", "termux-autobuilds")
SYSTEM_LIBRARIES = {"libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so", "libz.so", "libstdc++.so"}


def run(*arguments, **kwargs):
    return subprocess.run(arguments, check=True, **kwargs)


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def download(url, output):
    with urllib.request.urlopen(url, timeout=60) as response, output.open("wb") as destination:
        if not response.geturl().startswith("https://"):
            raise ValueError("Download redirected to an insecure URL")
        shutil.copyfileobj(response, destination)


def package_records(text):
    for paragraph in text.split("\n\n"):
        fields = {}
        current = None
        for line in paragraph.splitlines():
            if line.startswith((" ", "\t")) and current:
                fields[current] += "\n" + line[1:]
            elif ": " in line:
                current, value = line.split(": ", 1)
                fields[current] = value
        if "Package" in fields:
            yield fields


def verified_index(architecture, temporary, keyring):
    if shutil.which("gpg") is None:
        raise RuntimeError("GnuPG is required to verify the Termux repository. On macOS: brew install gnupg")
    gpg_home = temporary / "gpg"
    gpg_home.mkdir(mode=0o700)
    if keyring:
        keys = [keyring]
    else:
        keys = []
        for name in KEYS:
            path = temporary / (name + ".gpg")
            download(KEY_SOURCE + path.name, path)
            keys.append(path)
    for key in keys:
        run("gpg", "--batch", "--homedir", str(gpg_home), "--import", str(key))
    signed = temporary / "InRelease"
    release = temporary / "Release"
    download(REPO + "dists/stable/InRelease", signed)
    result = run("gpg", "--batch", "--homedir", str(gpg_home), "--status-fd", "1",
                 "--output", str(release), "--decrypt", str(signed), capture_output=True, text=True)
    if "[GNUPG:] VALIDSIG " not in result.stdout:
        raise RuntimeError("Repository metadata does not have a valid signature")
    hashes = {}
    in_hashes = False
    for line in release.read_text().splitlines():
        if line == "SHA256:":
            in_hashes = True
            continue
        if in_hashes and not line.startswith(" "):
            break
        if in_hashes:
            checksum, size, filename = line.split()
            hashes[filename] = (checksum, int(size))
    records = {}
    for abi in ("all", architecture):
        base = f"main/binary-{abi}/Packages"
        filename = next((base + ext for ext in (".xz", ".gz", "") if base + ext in hashes), None)
        if not filename:
            if abi == "all":
                continue
            raise RuntimeError(f"Verified index missing for {abi}")
        index = temporary / f"Packages-{abi}"
        download(REPO + "dists/stable/" + filename, index)
        expected, size = hashes[filename]
        if index.stat().st_size != size or digest(index) != expected:
            raise ValueError("Package index checksum mismatch")
        data = index.read_bytes()
        if filename.endswith(".xz"):
            data = lzma.decompress(data)
        elif filename.endswith(".gz"):
            import gzip
            data = gzip.decompress(data)
        for entry in package_records(data.decode("utf-8")):
            if entry.get("Architecture") in ("all", architecture):
                records[entry["Package"]] = entry
    return records


def version_order(char):
    if char == "~":
        return -1
    if not char or char.isdigit():
        return 0
    return ord(char) if char.isalpha() else ord(char) + 256


def compare_part(left, right):
    while left or right:
        while (left and not left[0].isdigit()) or (right and not right[0].isdigit()):
            a, b = version_order(left[:1]), version_order(right[:1])
            if a != b:
                return (a > b) - (a < b)
            if left and not left[0].isdigit():
                left = left[1:]
            if right and not right[0].isdigit():
                right = right[1:]
        a = re.match(r"\d*", left).group()
        b = re.match(r"\d*", right).group()
        av, bv = a.lstrip("0"), b.lstrip("0")
        if len(av) != len(bv):
            return (len(av) > len(bv)) - (len(av) < len(bv))
        if av != bv:
            return (av > bv) - (av < bv)
        left, right = left[len(a):], right[len(b):]
    return 0


def compare_versions(left, right):
    def parts(version):
        epoch, delimiter, remaining = version.partition(":")
        if not delimiter:
            epoch, remaining = "0", epoch
        upstream, delimiter, revision = remaining.rpartition("-")
        if not delimiter:
            upstream, revision = revision, "0"
        return int(epoch), upstream, revision
    a, b = parts(left), parts(right)
    if a[0] != b[0]:
        return (a[0] > b[0]) - (a[0] < b[0])
    return compare_part(a[1], b[1]) or compare_part(a[2], b[2])


def choose_packages(records, packages=ROOT_PACKAGES):
    selected = {}

    def add(name):
        if name in selected:
            return
        entry = records.get(name)
        if entry is None:
            raise RuntimeError(f"Missing dependency: {name}")
        selected[name] = entry
        for field in ("Pre-Depends", "Depends"):
            for group in entry.get(field, "").replace("\n", " ").split(","):
                if not group.strip():
                    continue
                candidates = []
                for alternative in group.split("|"):
                    match = re.fullmatch(r"\s*([a-z0-9+.-]+)(?::(?:any|native))?\s*(?:\((<<|<=|=|>=|>>)\s*([^)]*)\))?\s*", alternative)
                    if not match:
                        raise RuntimeError(f"Unsupported dependency expression: {alternative}")
                    package, operation, version = match.groups()
                    candidate = records.get(package)
                    if not candidate:
                        continue
                    if operation:
                        comparison = compare_versions(candidate["Version"], version.strip())
                        if not {"<<": comparison < 0, "<=": comparison <= 0, "=": comparison == 0,
                                ">=": comparison >= 0, ">>": comparison > 0}[operation]:
                            continue
                    candidates.append(package)
                if not candidates:
                    raise RuntimeError(f"No compatible dependency for {name}: {group}")
                add(next((candidate for candidate in candidates if candidate in selected), candidates[0]))

    # Register the preferred Node distribution before npm resolves its alternatives.
    for name in packages:
        add(name)
    return [{ "package": name, "version": item["Version"], "architecture": item["Architecture"],
              "url": REPO + item["Filename"].removeprefix("./"), "sha256": item["SHA256"],
              "size": int(item["Size"]), "requested": name in packages } for name, item in sorted(selected.items())]


def native_toolchain(ndk, architecture):
    _, triple, _ = ARCHITECTURES[architecture]
    for host in sorted((ndk / "toolchains/llvm/prebuilt").glob("*/bin")):
        compiler = host / (triple + "28-clang")
        reader = host / "llvm-readelf"
        if compiler.is_file() and reader.is_file():
            return compiler, reader
    raise RuntimeError(f"Android NDK compiler not found in {ndk}")


def normalize(path):
    value = posixpath.normpath(path)
    if value in (".", "..") or value.startswith(("../", "/")):
        raise ValueError(f"Invalid package path: {path}")
    return value


def included(path):
    if path.endswith(".pyc") or path.startswith(("share/man/", "share/info/")):
        return False
    return path.startswith(("bin/", "lib/", "libexec/", "share/", "include/", "etc/"))


def data_payload(archive, directory):
    members = run("tar", "-tf", str(archive), capture_output=True, text=True).stdout.splitlines()
    member = next(name for name in members if name.startswith("data.tar."))
    payload = directory / member
    with payload.open("wb") as output:
        run("tar", "-xOf", str(archive), member, stdout=output)
    return payload


def stage(entries, architecture, ndk, temporary):
    abi, _, machine = ARCHITECTURES[architecture]
    compiler, reader = native_toolchain(ndk, architecture)
    cache = ROOT / ".tools/toolchains/downloads"
    cache.mkdir(parents=True, exist_ok=True)
    native = temporary / "native"
    native.mkdir()
    assets = temporary / "assets"
    assets.mkdir()
    links, aliases, data, owners = {}, {}, set(), {}
    min_alignment = None
    with zipfile.ZipFile(assets / "files.zip", "w", zipfile.ZIP_DEFLATED, compresslevel=6) as bundle:
        for entry in entries:
            if not entry["url"].startswith(REPO + "pool/") or not re.fullmatch(r"[a-f0-9]{64}", entry["sha256"]):
                raise ValueError("Invalid package lock entry")
            if entry["architecture"] not in (architecture, "all"):
                raise ValueError("Package lock contains an incompatible architecture")
            archive = cache / (entry["sha256"] + ".deb")
            if not archive.exists() or archive.stat().st_size != entry["size"] or digest(archive) != entry["sha256"]:
                download(entry["url"], archive)
            if archive.stat().st_size != entry["size"] or digest(archive) != entry["sha256"]:
                raise ValueError(f"Checksum mismatch: {entry['package']}")
            payload = data_payload(archive, temporary)
            with tarfile.open(payload, "r:*") as tar:
                for member in tar:
                    raw = member.name.removeprefix("./")
                    if not raw.startswith(PREFIX) or raw == PREFIX:
                        continue
                    path = normalize(raw.removeprefix(PREFIX))
                    if not included(path):
                        continue
                    if path.startswith("bin/"):
                        owners[path] = entry["package"]
                    if member.issym() or member.islnk():
                        target = member.linkname.removeprefix("./")
                        if target.lstrip("/").startswith(PREFIX):
                            target = target.lstrip("/").removeprefix(PREFIX)
                        elif target.startswith("/"):
                            continue
                        elif member.issym():
                            target = posixpath.join(posixpath.dirname(path), target)
                        try:
                            aliases[path] = normalize(target)
                        except ValueError:
                            # System or package-external aliases are not part of the private tool bundle.
                            continue
                        continue
                    if not member.isfile():
                        continue
                    if path in data or path in links:
                        raise ValueError(f"Duplicate package payload: {path}")
                    stream = tar.extractfile(member)
                    if stream is None:
                        continue
                    with stream:
                        head = stream.read(64)
                        if head.startswith(b"\x7fELF") and len(head) >= 64 and struct.unpack_from("<H", head, 16)[0] == 3:
                            if head[4:6] != b"\x02\x01" or struct.unpack_from("<H", head, 18)[0] != machine:
                                raise ValueError(f"Unexpected ELF architecture: {path}")
                            name = "libpwtool_" + hashlib.sha256(path.encode()).hexdigest()[:20] + ".so"
                            output = native / name
                            with output.open("wb") as dest:
                                dest.write(head)
                                shutil.copyfileobj(stream, dest)
                            with output.open("rb") as elf:
                                elf.seek(struct.unpack_from("<Q", head, 32)[0])
                                for _ in range(struct.unpack_from("<H", head, 56)[0]):
                                    header = elf.read(struct.unpack_from("<H", head, 54)[0])
                                    if len(header) >= 56 and struct.unpack_from("<I", header)[0] == 1:
                                        alignment = struct.unpack_from("<Q", header, 48)[0]
                                        min_alignment = alignment if min_alignment is None else min(min_alignment, alignment)
                            links[path] = name
                        elif path.startswith("bin/"):
                            continue
                        else:
                            with bundle.open(path, "w") as dest:
                                dest.write(head)
                                shutil.copyfileobj(stream, dest)
                            data.add(path)
            payload.unlink()
            print(f"Verified and staged {entry['package']} {entry['version']}", flush=True)

    def resolve(path, seen=None):
        seen = set() if seen is None else seen
        if path in seen:
            raise ValueError(f"Cyclic package symlink: {path}")
        if path in links:
            return ("native", links[path])
        if path in data:
            return ("data", path)
        if path in aliases:
            return resolve(aliases[path], seen | {path})
        return None

    commands = {}
    for name, paths in {"git": ["bin/git"], "python": ["bin/python3", "bin/python"], "node": ["bin/node"]}.items():
        resolved = next((value for path in paths if (value := resolve(path)) and value[0] == "native"), None)
        if not resolved:
            raise RuntimeError(f"The verified packages do not include an executable for {name}")
        commands[name] = resolved[1]
    command_packages = {"git": "git", "python": "python", "node": "nodejs-lts"}
    for path in sorted(set(links) | set(aliases)):
        if not re.fullmatch(r"bin/[A-Za-z0-9][A-Za-z0-9._+\-]*", path):
            continue
        name = path.removeprefix("bin/")
        if name in ("git", "python", "python3", "node", "npm", "npx", "pip", "pip3") or re.fullmatch(r"python3\.\d+", name):
            continue
        resolved = resolve(path)
        if resolved and resolved[0] == "native":
            commands[name] = resolved[1]
            command_packages[name] = owners[path]
    command_packages.update({"python3": "python", "pip": "python-pip", "pip3": "python-pip", "npm": "npm", "npx": "npm"})
    npm_cli = "lib/node_modules/npm/bin/npm-cli.js"
    npx_cli = "lib/node_modules/npm/bin/npx-cli.js"
    if npm_cli not in data or npx_cli not in data:
        raise RuntimeError("npm CLI data is missing")
    link_manifest = [{"path": path, "native": name} for path, name in sorted(links.items()) if not path.startswith("bin/")]
    for path in sorted(aliases):
        if path.startswith("bin/") or path in links or path in data:
            continue
        resolved = resolve(path)
        if resolved:
            kind, target = resolved
            link_manifest.append({"path": path, kind: target})

    available = {PurePosixPath(item["path"]).name for item in link_manifest if PurePosixPath(item["path"]).parent.as_posix() == "lib"}
    for file in native.iterdir():
        dynamic = run(str(reader), "-d", str(file), capture_output=True, text=True).stdout
        needed = set(re.findall(r"NEEDED.*?\[([^]]+)\]", dynamic))
        missing = needed - available - SYSTEM_LIBRARIES
        if missing:
            raise RuntimeError(f"Missing ELF dependencies for {file.name}: {', '.join(sorted(missing))}")
    for command, name in list(commands.items()):
        program = run(str(reader), "-l", str(native / name), capture_output=True, text=True).stdout
        if "/system/bin/linker64" not in program:
            if command in ("git", "python", "node"):
                raise RuntimeError(f"Unexpected Android executable interpreter: {name}")
            print(f"Skipping unsupported executable: {command}")
            del commands[command]
            del command_packages[command]
    launcher = "libpwtool_launcher.so"
    run(str(compiler), "-fPIE", "-pie", "-O2", "-Wl,-z,max-page-size=16384",
        str(ROOT / "tools/toolchain-launcher.c"), "-o", str(native / launcher))
    manifest = {"version": 2, "abi": abi, "packages": entries, "commands": commands, "commandPackages": command_packages, "launcher": launcher,
                "links": link_manifest, "npmCli": npm_cli, "npxCli": npx_cli,
                "dataSha256": digest(assets / "files.zip"), "minPageAlignment": min_alignment}
    (assets / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
    with zipfile.ZipFile(assets / "files.zip") as bundle, (assets / "licenses.txt").open("w") as notices:
        notices.write("Android development tool bundle\n\n")
        for entry in entries:
            notices.write(f"{entry['package']} {entry['version']}\n")
            notices.write(f"Package build recipe: https://github.com/termux/termux-packages/tree/master/packages/{entry['package']}\n")
        for path in sorted(data):
            if path.startswith(("share/termux-licenses/", "share/common-licenses/")) or (
                path.startswith("share/doc/") and PurePosixPath(path).name.lower() in ("license", "license.md", "license.txt", "copying", "notice", "notice.txt", "copyright")
            ):
                notices.write("\n\n" + path + "\n\n")
                notices.write(bundle.read(path).decode("utf-8", errors="replace"))
    native_destination = ROOT / "app/src/main/jniLibs" / abi
    asset_destination = ROOT / "app/src/main/assets/toolchains" / abi
    native_destination.mkdir(parents=True, exist_ok=True)
    asset_destination.mkdir(parents=True, exist_ok=True)
    for old in native_destination.glob("libpwtool_*.so"):
        old.unlink()
    for file in native.iterdir():
        shutil.copy2(file, native_destination / file.name)
    for file in assets.iterdir():
        shutil.copy2(file, asset_destination / file.name)
    print(f"Staged {abi} toolchains; Android device verification is still required.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--architecture", choices=ARCHITECTURES, default="aarch64")
    parser.add_argument("--ndk", type=Path, help="Installed Android NDK directory")
    parser.add_argument("--keyring", type=Path, help="Optional locally trusted Termux GPG keyring")
    parser.add_argument("--refresh-lock", action="store_true", help="Resolve a new signed package snapshot")
    parser.add_argument("--packages", nargs="+", default=[], help="Additional official Termux packages to include in the APK")
    parser.add_argument("--list-packages", action="store_true", help="List package names from the verified repository index")
    args = parser.parse_args()
    if not args.list_packages:
        if args.ndk is None:
            parser.error("--ndk is required when staging executable packages")
        native_toolchain(args.ndk, args.architecture)
    lock = ROOT / "runtime" / f"toolchain-lock-{args.architecture}.json"
    with tempfile.TemporaryDirectory(prefix="pocket-toolchains-") as folder:
        temporary = Path(folder)
        if args.list_packages:
            print("\n".join(sorted(verified_index(args.architecture, temporary, args.keyring))))
            return
        previous = json.loads(lock.read_text()) if lock.exists() else []
        retained = tuple(entry["package"] for entry in previous if entry.get("requested"))
        requested = tuple(dict.fromkeys((*ROOT_PACKAGES, *retained, *args.packages)))
        if args.refresh_lock or not lock.exists():
            entries = choose_packages(verified_index(args.architecture, temporary, args.keyring), requested)
            lock.write_text(json.dumps(entries, indent=2) + "\n")
        else:
            entries = previous
            missing = set(requested) - {entry["package"] for entry in entries}
            if missing:
                raise RuntimeError("Refresh the lock to add packages: " + ", ".join(sorted(missing)))
        stage(entries, args.architecture, args.ndk, temporary)


if __name__ == "__main__":
    main()
