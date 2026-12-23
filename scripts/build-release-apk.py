#!/usr/bin/env python3
"""Build a release APK signed with the release key and write SHA256SUMS.txt beside it."""

import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys


ROOT = Path(__file__).resolve().parent.parent
BUILD_TOOLS_VERSION = "36.0.0"
LINEAGE = ROOT / "signing/amule-android-release-lineage.bin"


def signing_properties(path: Path) -> dict[str, str]:
    properties: dict[str, str] = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith(("#", "!")):
            continue
        key, separator, value = line.partition("=")
        if not separator:
            raise ValueError(f"Invalid signing property in {path}")
        properties[key.strip()] = value.strip()
    required = {"storeFile", "storePassword", "keyAlias", "keyPassword"}
    if not required.issubset(properties):
        raise ValueError(f"Signing properties file must define: {', '.join(sorted(required))}")
    return properties


def sdk_directory() -> Path:
    for name in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        value = os.environ.get(name)
        if value:
            return Path(value)
    local_properties = ROOT / "local.properties"
    if local_properties.exists():
        for line in local_properties.read_text(encoding="utf-8").splitlines():
            if line.startswith("sdk.dir="):
                return Path(line.partition("=")[2].replace("\\:", ":"))
    raise RuntimeError("Set ANDROID_HOME or ANDROID_SDK_ROOT, or configure sdk.dir in local.properties")


def main() -> int:
    properties_path = os.environ.get("AMULE_RELEASE_SIGNING_PROPERTIES")
    if not properties_path:
        raise RuntimeError("Set AMULE_RELEASE_SIGNING_PROPERTIES to the protected signing properties file")
    properties = signing_properties(Path(properties_path).expanduser())
    keystore = Path(properties["storeFile"]).expanduser()
    if not keystore.is_file() or not LINEAGE.is_file():
        raise RuntimeError("The release keystore or checked-in signing lineage is missing")

    env = os.environ.copy()
    env["AMULE_RELEASE_STORE_PASSWORD"] = properties["storePassword"]
    env["AMULE_RELEASE_KEY_PASSWORD"] = properties["keyPassword"]
    subprocess.run([str(ROOT / "gradlew"), "assembleRelease"], cwd=ROOT, env=env, check=True)

    output_dir = ROOT / "app/build/outputs/apk/release"
    metadata = json.loads((output_dir / "output-metadata.json").read_text(encoding="utf-8"))
    element = metadata["elements"][0]
    source = output_dir / element["outputFile"]
    target = output_dir / f"amule-android-v{element['versionName']}.apk"
    apksigner = sdk_directory() / "build-tools" / BUILD_TOOLS_VERSION / "apksigner"
    if not apksigner.is_file():
        raise RuntimeError(f"Android build tools {BUILD_TOOLS_VERSION} are required ({apksigner} not found)")
    target.unlink(missing_ok=True)

    subprocess.run(
        [
            str(apksigner), "sign", "--ks", str(keystore), "--ks-type", "JKS",
            "--ks-key-alias", properties["keyAlias"],
            "--ks-pass", "env:AMULE_RELEASE_STORE_PASSWORD",
            "--key-pass", "env:AMULE_RELEASE_KEY_PASSWORD",
            "--lineage", str(LINEAGE),
            # This app requires Android 13+, which supports v3 signatures and rotation.
            "--v1-signing-enabled", "false", "--v2-signing-enabled", "false",
            "--v3-signing-enabled", "true", "--out", str(target), str(source),
        ],
        cwd=ROOT,
        env=env,
        check=True,
    )
    subprocess.run([str(apksigner), "verify", "--verbose", str(target)], cwd=ROOT, check=True)
    digest = hashlib.sha256(target.read_bytes()).hexdigest()
    checksum_file = output_dir / "SHA256SUMS.txt"
    checksum_file.unlink(missing_ok=True)
    # The two-space separator marks text mode in coreutils, so `sha256sum -c` accepts it.
    checksum_file.write_text(f"{digest}  {target.name}\n", encoding="ascii")
    print(f"Release APK: {target}")
    print(f"SHA-256: {digest}")
    print(f"Checksums: {checksum_file}")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, RuntimeError, subprocess.CalledProcessError) as error:
        print(f"Release build failed: {error}", file=sys.stderr)
        sys.exit(1)
