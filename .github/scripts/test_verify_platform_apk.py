#!/usr/bin/env python3
"""签名发布门禁测试：拒绝旧证书、多签名及未通过 APK 自校验的产物。"""

import importlib.util
import os
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch


def load_script(name):
    spec = importlib.util.spec_from_file_location(name, Path(__file__).with_name(f"{name}.py"))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


signing = load_script("verify_platform_apk")
provenance = load_script("apk_provenance")


class PlatformApkSigningTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.apk_dir = self.root / "apk"
        self.apk_dir.mkdir()
        self.apk = self.apk_dir / "xiaoji-prod.apk"
        self.apk.write_bytes(b"test-apk")
        self.expected = "2D370C21F5DFD553D2A796314B70925FB38ADEEF90864C920BBBBB12887D3522"
        self.fingerprint = self.root / "platform-signing.sha256"
        self.fingerprint.write_text(self.expected + "\n")
        self.sdk = self.root / "sdk"
        for version in ("9.0.0", "35.0.0", "36.0.0"):
            signer = self.sdk / "build-tools" / version / "apksigner"
            signer.parent.mkdir(parents=True)
            signer.touch()

    def completed(self, *certificates):
        output = "Verifies\n" + "\n".join(
            f"Signer #{index} certificate SHA-256 digest: {digest.lower()}"
            for index, digest in enumerate(certificates, 1)
        )
        return subprocess.CompletedProcess([], 0, output, "")

    def verify(self):
        return signing.verify(self.apk_dir, self.fingerprint, self.sdk)

    def test_verified_platform_certificate_passes_and_uses_latest_build_tools(self):
        with patch.object(signing.subprocess, "run", return_value=self.completed(self.expected)) as run:
            self.assertEqual(self.verify(), self.expected)
        command = run.call_args.args[0]
        self.assertEqual(command[0], str(self.sdk / "build-tools/36.0.0/apksigner"))
        self.assertEqual(command[1:4], ["verify", "--verbose", "--print-certs"])
        self.assertTrue(run.call_args.kwargs["check"])

    def test_build_tools_37_v3_signer(self):
        line = f"V3.0 Signer: certificate SHA-256 digest: {self.expected.lower()}"
        stamp = "Source Stamp Signer certificate SHA-256 digest: " + "ab" * 32
        for output, passes in (
            (line, True),
            (line + "\n" + stamp, True),
            (line.replace(self.expected.lower(), "ab" * 32), False),
            (line + "\n" + line, False),
            (line + "\n" + line.replace("V3.0 Signer:", "Unknown Signer:"), False),
            (stamp, False),
        ):
            with self.subTest(output=output), patch.object(
                signing.subprocess, "run", return_value=subprocess.CompletedProcess([], 0, output, "")
            ):
                if passes:
                    self.assertEqual(self.verify(), self.expected)
                else:
                    with self.assertRaises(ValueError):
                        self.verify()

    def test_legacy_or_debug_certificate_is_rejected(self):
        with patch.object(signing.subprocess, "run", return_value=self.completed("AB" * 32)):
            with self.assertRaises(ValueError):
                self.verify()

    def test_additional_signer_is_rejected(self):
        with patch.object(signing.subprocess, "run", return_value=self.completed(self.expected, "AB" * 32)):
            with self.assertRaises(ValueError):
                self.verify()

    def test_missing_signer_is_rejected(self):
        with patch.object(signing.subprocess, "run", return_value=self.completed()):
            with self.assertRaises(ValueError):
                self.verify()

    def test_invalid_apk_cannot_pass_by_printing_expected_certificate(self):
        error = subprocess.CalledProcessError(1, ["apksigner"], output=self.completed(self.expected).stdout)
        with patch.object(signing.subprocess, "run", side_effect=error):
            with self.assertRaises(subprocess.CalledProcessError):
                self.verify()

    def test_missing_apk_is_rejected(self):
        self.apk.unlink()
        with self.assertRaises(ValueError):
            self.verify()

    def test_ambiguous_apk_is_rejected(self):
        (self.apk_dir / "old.apk").write_bytes(b"old")
        with self.assertRaises(ValueError):
            self.verify()

    def test_invalid_fingerprint_is_rejected_before_running_signer(self):
        self.fingerprint.write_text("not-a-certificate")
        with patch.object(signing.subprocess, "run") as run:
            with self.assertRaises(ValueError):
                self.verify()
            run.assert_not_called()

    def test_missing_sdk_tool_is_rejected(self):
        with self.assertRaises(ValueError):
            signing.verify(self.apk_dir, self.fingerprint, self.root / "missing-sdk")

    def test_provenance_records_verified_certificate(self):
        environment = {
            "GITHUB_REPOSITORY": "caikaidev/xiaoji",
            "GITHUB_RUN_ID": "123",
            "GITHUB_RUN_ATTEMPT": "1",
            "GITHUB_EVENT_NAME": "workflow_dispatch",
            "GITHUB_SHA": "a" * 40,
            "PLATFORM_APK_CERT_SHA256": self.expected,
        }
        with patch.dict(os.environ, environment, clear=True), \
                patch.object(provenance, "checkout_sha", return_value="a" * 40):
            info = provenance.build_info(self.apk, "456", "https://github.com/example/artifact/456")
        self.assertEqual(info["apk_signer_sha256"], self.expected)
        self.assertIn(self.expected, provenance.summary_markdown(info))

    def test_verify_all_passes_for_both_xiaoji_and_driver_flavors(self):
        driver_dir = self.root / "driver-apk"
        driver_dir.mkdir()
        driver_apk = driver_dir / "xiaoji-driver-prod.apk"
        driver_apk.write_bytes(b"driver-test-apk")
        with patch.object(signing.subprocess, "run", return_value=self.completed(self.expected)) as run:
            verified = signing.verify_all([self.apk_dir, driver_dir], self.fingerprint, self.sdk)
        self.assertEqual(verified, [(self.apk, self.expected), (driver_apk, self.expected)])
        self.assertEqual(run.call_count, 2)

    def test_verify_all_rejects_when_driver_flavor_has_wrong_certificate(self):
        driver_dir = self.root / "driver-apk"
        driver_dir.mkdir()
        (driver_dir / "xiaoji-driver-prod.apk").write_bytes(b"driver-test-apk")
        with patch.object(
            signing.subprocess,
            "run",
            side_effect=[self.completed(self.expected), self.completed("AB" * 32)],
        ):
            with self.assertRaises(ValueError):
                signing.verify_all([self.apk_dir, driver_dir], self.fingerprint, self.sdk)

    def test_verify_all_rejects_when_driver_apk_is_missing(self):
        driver_dir = self.root / "driver-apk"
        driver_dir.mkdir()
        with patch.object(signing.subprocess, "run", return_value=self.completed(self.expected)):
            with self.assertRaises(ValueError):
                signing.verify_all([self.apk_dir, driver_dir], self.fingerprint, self.sdk)

    def test_main_verifies_multiple_apk_dirs_and_writes_env_and_summary(self):
        driver_dir = self.root / "driver-apk"
        driver_dir.mkdir()
        (driver_dir / "xiaoji-driver-prod.apk").write_bytes(b"driver-test-apk")
        env_file = self.root / "github.env"
        summary_file = self.root / "summary.md"
        environment = {
            "ANDROID_HOME": str(self.sdk),
            "GITHUB_ENV": str(env_file),
            "GITHUB_STEP_SUMMARY": str(summary_file),
        }
        with patch.dict(os.environ, environment, clear=True), \
                patch.object(signing.subprocess, "run", return_value=self.completed(self.expected)):
            code = signing.main([
                "--apk-dir", str(self.apk_dir),
                "--apk-dir", str(driver_dir),
                "--fingerprint-file", str(self.fingerprint),
            ])
        self.assertEqual(code, 0)
        self.assertEqual(env_file.read_text(encoding="utf-8"), f"PLATFORM_APK_CERT_SHA256={self.expected}\n")
        summary = summary_file.read_text(encoding="utf-8")
        self.assertIn("xiaoji-prod.apk", summary)
        self.assertIn("xiaoji-driver-prod.apk", summary)

    def test_provenance_distinguishes_xiaoji_and_driver_artifacts(self):
        driver_dir = self.root / "driver-apk"
        driver_dir.mkdir()
        driver_apk = driver_dir / "xiaoji-driver-v0.1.8-20261223-113000-prod.apk"
        driver_apk.write_bytes(b"driver-test-apk")
        xiaoji_staging = self.root / "staging" / "xiaoji"
        driver_staging = self.root / "staging" / "driver"
        output_file = self.root / "github.output"
        environment = {
            "GITHUB_REPOSITORY": "caikaidev/xiaoji",
            "GITHUB_RUN_ID": "123",
            "GITHUB_RUN_ATTEMPT": "2",
            "GITHUB_EVENT_NAME": "workflow_dispatch",
            "GITHUB_SHA": "b" * 40,
            "PLATFORM_APK_CERT_SHA256": self.expected,
            "GITHUB_OUTPUT": str(output_file),
        }
        with patch.dict(os.environ, environment, clear=True), \
                patch.object(provenance, "checkout_sha", return_value="1234567" + "0" * 33):
            provenance.cmd_stage(type("Args", (), {
                "apk_dir": str(self.apk_dir),
                "staging_dir": str(xiaoji_staging),
            })())
            provenance.cmd_stage(type("Args", (), {
                "apk_dir": str(driver_dir),
                "staging_dir": str(driver_staging),
            })())
            staged_xiaoji = next(xiaoji_staging.iterdir())
            staged_driver = next(driver_staging.iterdir())
            self.assertNotEqual(staged_xiaoji.name, staged_driver.name)
            self.assertTrue(staged_xiaoji.name.startswith("xiaoji-prod-1234567-run123-attempt2"))
            self.assertTrue(staged_driver.name.startswith("xiaoji-driver-v0.1.8-20261223-113000-prod-1234567-run123-attempt2"))

            xiaoji_info_out = self.root / "build-info-xiaoji.json"
            driver_info_out = self.root / "build-info-driver.json"
            provenance.cmd_build_info(type("Args", (), {
                "apk": str(staged_xiaoji),
                "artifact_id": "101",
                "artifact_url": "https://github.com/example/artifact/101",
                "output": str(xiaoji_info_out),
                "flavor": "xiaoji",
            })())
            provenance.cmd_build_info(type("Args", (), {
                "apk": str(staged_driver),
                "artifact_id": "102",
                "artifact_url": "https://github.com/example/artifact/102",
                "output": str(driver_info_out),
                "flavor": "driver",
            })())

        outputs = output_file.read_text(encoding="utf-8")
        self.assertIn("artifact_name=build-info-xiaoji-1234567-run123-attempt2", outputs)
        self.assertIn("artifact_name=build-info-driver-1234567-run123-attempt2", outputs)
        self.assertIn('"flavor": "xiaoji"', xiaoji_info_out.read_text(encoding="utf-8"))
        self.assertIn('"flavor": "driver"', driver_info_out.read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()
