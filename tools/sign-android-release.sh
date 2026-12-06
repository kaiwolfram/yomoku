#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 2 ]]; then
    echo "Usage: $0 <version> <release-keystore>" >&2
    exit 1
fi

repo_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
release_dir="$repo_dir/android/app/build/outputs/apk/release"
build_tools="${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK directory}/build-tools/36.0.0"
apk_names="$(python3 - "$release_dir" "$1" "$build_tools/aapt" <<'PY'
import json
from pathlib import Path
import re
import subprocess
import sys

release_dir = Path(sys.argv[1])
version = sys.argv[2]
aapt = sys.argv[3]
if not version or "/" in version or "\n" in version:
    sys.exit("Expected a release version name.")

metadata_path = release_dir / "output-metadata.json"
try:
    metadata = json.loads(metadata_path.read_text(encoding="utf-8"))
except FileNotFoundError:
    sys.exit("Build the release APKs with :app:assembleRelease before signing.")
except (OSError, ValueError) as error:
    sys.exit(f"Cannot read release APK metadata: {error}")

expected_filters = {
    f"yomoku-{version}-arm64-v8a-unsigned.apk": [
        {"filterType": "ABI", "value": "arm64-v8a"}
    ],
    f"yomoku-{version}-universal-unsigned.apk": [],
}
expected_abis = {
    f"yomoku-{version}-arm64-v8a-unsigned.apk": {"arm64-v8a"},
    f"yomoku-{version}-universal-unsigned.apk": {"arm64-v8a", "x86_64"},
}
outputs = metadata.get("elements") if isinstance(metadata, dict) else None
if not isinstance(outputs, list) or len(outputs) != len(expected_filters):
    sys.exit("Expected exactly two release APK outputs in output-metadata.json.")

seen = set()
version_codes = set()
for output in outputs:
    if not isinstance(output, dict):
        sys.exit("Invalid release APK entry in output-metadata.json.")
    output_version = output.get("versionName")
    if output_version != version:
        sys.exit(f"Expected version {version!r}, found {output_version!r} in release APK metadata.")
    name = output.get("outputFile")
    if not isinstance(name, str) or name not in expected_filters:
        sys.exit(f"Unexpected release APK filename in output-metadata.json: {name!r}.")
    if output.get("filters") != expected_filters[name]:
        sys.exit(f"Unexpected ABI filter for {name!r} in output-metadata.json.")
    if name in seen:
        sys.exit(f"Duplicate release APK in output-metadata.json: {name!r}.")
    seen.add(name)
    version_code = output.get("versionCode")
    if type(version_code) is not int:
        sys.exit(f"Invalid version code for {name!r}.")
    version_codes.add(version_code)

if len(version_codes) != 1:
    sys.exit("The release APKs must have the same version code.")
for name in expected_filters:
    if not (release_dir / name).is_file():
        sys.exit(f"Missing unsigned release APK: {release_dir / name}")

expected_package = ("app.yomoku", str(version_codes.pop()), version)
for name, abis in expected_abis.items():
    try:
        badging = subprocess.check_output(
            [aapt, "dump", "badging", str(release_dir / name)], encoding="utf-8"
        )
    except (OSError, UnicodeError, subprocess.CalledProcessError) as error:
        sys.exit(f"Cannot inspect {name!r} with aapt: {error}")
    package = re.findall(
        r"^package: name='([^']*)' versionCode='([^']*)' versionName='([^']*)'(?: |$)",
        badging, re.MULTILINE,
    )
    if package != [expected_package]:
        sys.exit(f"Unexpected APK package or version for {name!r}: {package!r}. Expected {expected_package!r}.")
    native_code = re.findall(r"^native-code:((?: '[^']+')+) *$", badging, re.MULTILINE)
    if len(native_code) != 1 or set(re.findall(r"'([^']+)'", native_code[0])) != abis:
        sys.exit(f"Unexpected APK ABIs for {name!r}: {native_code!r}. Expected {sorted(abis)!r}.")

print(*expected_filters, sep="\n")
PY
)"
mapfile -t unsigned_names <<< "$apk_names"

output_dir="$repo_dir/.local/apks"
mkdir -p -- "$output_dir"
staging_dir="$(mktemp -d "$output_dir/.signing.XXXXXX")"
trap 'rm -r -- "$staging_dir"' EXIT

for unsigned_name in "${unsigned_names[@]}"; do
    unsigned_apk="$release_dir/$unsigned_name"
    signed_apk="$staging_dir/${unsigned_name%-unsigned.apk}.apk"
    "$build_tools/zipalign" -c -P 16 4 "$unsigned_apk"
    "$build_tools/apksigner" sign --ks "$2" --out "$signed_apk" "$unsigned_apk"
    "$build_tools/apksigner" verify "$signed_apk"
done

mv -- "$staging_dir"/* "$output_dir/"
