#!/usr/bin/env python3
"""Verify APK selection and staging with dummy Android signing tools."""

import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


VERSION = "1.2.3"
ARM64 = f"yomoku-{VERSION}-arm64-v8a"
UNIVERSAL = f"yomoku-{VERSION}-universal"

FAKE_TOOL = """#!/usr/bin/env python3
import json
import os
from pathlib import Path
import shutil
import sys

tool = Path(sys.argv[0]).name
with open(os.environ["SIGNING_CALLS"], "a", encoding="utf-8") as log:
    print(json.dumps([tool, *sys.argv[1:]]), file=log)
if tool == "aapt":
    payload = json.loads(Path(sys.argv[3]).read_text(encoding="utf-8"))
    print(
        "package: name='{package}' versionCode='{code}' versionName='{version}' "
        "platformBuildVersionName='17'".format(**payload)
    )
    print("native-code:", *(repr(abi) for abi in payload["abis"]))
elif tool == "apksigner" and sys.argv[1] == "sign":
    shutil.copyfile(sys.argv[6], sys.argv[5])
"""


class SignAndroidReleaseTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="yomoku signing ")
        self.addCleanup(temporary.cleanup)
        root = Path(temporary.name)
        self.script = root / "tools/sign-android-release.sh"
        self.script.parent.mkdir()
        shutil.copy2(Path(__file__).with_name(self.script.name), self.script)
        self.release_dir = root / "android/app/build/outputs/apk/release"
        self.release_dir.mkdir(parents=True)
        self.output_dir = root / ".local/apks"
        self.calls = root / "signing-calls.jsonl"
        self.keystore = root / "dummy keystore.p12"
        self.keystore.touch()
        sdk = root / "sdk"
        build_tools = sdk / "build-tools/36.0.0"
        build_tools.mkdir(parents=True)
        for name in ("aapt", "zipalign", "apksigner"):
            tool = build_tools / name
            tool.write_text(FAKE_TOOL, encoding="utf-8")
            tool.chmod(0o755)
        self.env = dict(os.environ, ANDROID_HOME=str(sdk), SIGNING_CALLS=str(self.calls))
        self.outputs = [
            self.make_output(UNIVERSAL, "UNIVERSAL", []),
            self.make_output(ARM64, "ONE_OF_MANY", [{"filterType": "ABI", "value": "arm64-v8a"}]),
        ]

    def make_output(self, name, output_type, filters):
        filename = f"{name}-unsigned.apk"
        payload = {
            "package": "app.yomoku",
            "code": 7,
            "version": VERSION,
            "abis": ["arm64-v8a"] if filters else ["arm64-v8a", "x86_64"],
        }
        (self.release_dir / filename).write_text(json.dumps(payload), encoding="utf-8")
        return {
            "type": output_type,
            "filters": filters,
            "versionName": VERSION,
            "versionCode": 7,
            "outputFile": filename,
        }

    def run_signer(self):
        (self.release_dir / "output-metadata.json").write_text(
            json.dumps({"elements": self.outputs}), encoding="utf-8"
        )
        return subprocess.run(
            [self.script, VERSION, self.keystore], env=self.env, capture_output=True, text=True
        )

    def recorded_calls(self):
        if not self.calls.exists():
            return []
        return [json.loads(line) for line in self.calls.read_text(encoding="utf-8").splitlines()]

    def assert_rejected(self, message, inspected=0):
        result = self.run_signer()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn(message, result.stderr)
        self.assertEqual(self.recorded_calls(), [
            ["aapt", "dump", "badging", str(self.release_dir / f"{name}-unsigned.apk")]
            for name in (ARM64, UNIVERSAL)[:inspected]
        ])
        self.assertFalse(self.output_dir.exists())

    def test_signs_only_the_expected_pair(self):
        (self.release_dir / "yomoku-1.2.2-universal-unsigned.apk").touch()
        result = self.run_signer()
        self.assertEqual(result.returncode, 0, result.stderr)
        calls = self.recorded_calls()
        staging_dir = Path(calls[3][5]).parent
        self.assertEqual(staging_dir.parent, self.output_dir)
        expected = [
            ["aapt", "dump", "badging", str(self.release_dir / f"{name}-unsigned.apk")]
            for name in (ARM64, UNIVERSAL)
        ]
        for name in (ARM64, UNIVERSAL):
            unsigned = str(self.release_dir / f"{name}-unsigned.apk")
            staged = str(staging_dir / f"{name}.apk")
            expected.extend([
                ["zipalign", "-c", "-P", "16", "4", unsigned],
                ["apksigner", "sign", "--ks", str(self.keystore), "--out", staged, unsigned],
                ["apksigner", "verify", staged],
            ])
            self.assertEqual((self.output_dir / f"{name}.apk").read_bytes(), Path(unsigned).read_bytes())
        self.assertEqual(calls, expected)
        self.assertEqual(sorted(path.name for path in self.output_dir.iterdir()), [
            f"{ARM64}.apk", f"{UNIVERSAL}.apk",
        ])

    def test_rejects_missing_apk(self):
        (self.release_dir / f"{UNIVERSAL}-unsigned.apk").unlink()
        self.assert_rejected("Missing unsigned release APK")

    def test_rejects_duplicate_abi(self):
        self.outputs[0] = self.outputs[1].copy()
        self.assert_rejected("Duplicate release APK")

    def test_rejects_version_mismatch(self):
        self.outputs[0]["versionName"] = "1.2.2"
        self.assert_rejected(f"Expected version {VERSION!r}")

    def test_rejects_mixed_version_codes(self):
        self.outputs[0]["versionCode"] = 6
        self.assert_rejected("must have the same version code")

    def test_rejects_swapped_payloads(self):
        arm64 = self.release_dir / f"{ARM64}-unsigned.apk"
        universal = self.release_dir / f"{UNIVERSAL}-unsigned.apk"
        arm64_bytes = arm64.read_bytes()
        arm64.write_bytes(universal.read_bytes())
        universal.write_bytes(arm64_bytes)
        self.assert_rejected("Unexpected APK ABIs", inspected=1)

    def test_checks_second_payload_before_signing_either(self):
        universal = self.release_dir / f"{UNIVERSAL}-unsigned.apk"
        original = json.loads(universal.read_text(encoding="utf-8"))
        for field, value, message in (
            ("abis", ["arm64-v8a"], "Unexpected APK ABIs"),
            ("package", "app.other", "Unexpected APK package or version"),
            ("code", 8, "Unexpected APK package or version"),
            ("version", "1.2.2", "Unexpected APK package or version"),
        ):
            with self.subTest(field=field):
                universal.write_text(json.dumps(original | {field: value}), encoding="utf-8")
                self.assert_rejected(message, inspected=2)
                self.calls.unlink()


if __name__ == "__main__":
    unittest.main()
