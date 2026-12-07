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


if __name__ == "__main__":
    unittest.main()
