#!/usr/bin/env python3
"""校验实际产物的签名；不读取或打印私钥与签名口令。"""

from __future__ import annotations

import argparse
import os
import re
import subprocess
import sys
from pathlib import Path


def _verify_single(apk_dir: Path, fingerprint_file: Path, sdk: Path) -> tuple[Path, str]:
    apks = sorted(apk_dir.glob("*.apk"))
    if len(apks) != 1:
        raise ValueError(f"签名验证要求 {apk_dir} 中恰好一个 Prod APK，找到 {len(apks)} 个")
    expected = fingerprint_file.read_text().strip().replace(":", "").upper()
    if not re.fullmatch(r"[0-9A-F]{64}", expected):
        raise ValueError("平台证书指纹配置无效")
    candidates = list((sdk / "build-tools").glob("*/apksigner"))
    if not candidates:
        raise ValueError("Android SDK 中未找到 apksigner")
    signer = max(candidates, key=lambda p: tuple(int(n) for n in re.findall(r"\d+", p.parent.name)))
    result = subprocess.run(
        [str(signer), "verify", "--verbose", "--print-certs", str(apks[0])],
        capture_output=True, text=True, check=True,
    )
    certificates = []
    for line in result.stdout.splitlines():
        label, marker, digest = line.strip().partition(" certificate SHA-256 digest:")
        if not marker or label == "Source Stamp Signer":
            continue
        # 37.0.0 使用带方案的标签，例如 V3.0 Signer:；遇到未知签名者格式时拒绝放行。
        if not re.fullmatch(
            r"(?:V\d+(?:\.\d+)? )?Signer(?: #\d+)?[:]?"
            r"(?: \(minSdkVersion=\d+(?: \(dev release=true\))?, maxSdkVersion=\d+\))?",
            label,
        ) or not re.fullmatch(r"[0-9a-fA-F]{64}", digest.strip()):
            raise ValueError(f"apksigner {signer.parent.name} 返回未识别的证书指纹行")
        certificates.append(digest.strip())
    if len(certificates) != 1:
        raise ValueError(f"要求一个 APK 签名证书指纹，apksigner {signer.parent.name} 解析到 {len(certificates)} 个")
    if certificates[0].upper() != expected:
        raise ValueError(
            f"APK（{apks[0].name}）证书指纹不匹配，实际 {certificates[0].upper()}，预期 {expected}"
        )
    return apks[0], expected


def verify(apk_dir: Path, fingerprint_file: Path, sdk: Path) -> str:
    _, digest = _verify_single(apk_dir, fingerprint_file, sdk)
    return digest


def verify_all(apk_dirs: list[Path], fingerprint_file: Path, sdk: Path) -> list[tuple[Path, str]]:
    if not apk_dirs:
        raise ValueError("至少需要提供一个 APK 输出目录")
    return [_verify_single(apk_dir, fingerprint_file, sdk) for apk_dir in apk_dirs]


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--apk-dir",
        action="append",
        dest="apk_dirs",
        help="待验证的 Prod APK 目录，可重复传入以同时校验多个 flavor",
    )
    parser.add_argument(
        "--fingerprint-file",
        default="config/platform-signing.sha256",
        help="平台签名证书 SHA-256 指纹文件路径",
    )
    args = parser.parse_args(argv)
    apk_dirs = [Path(d) for d in (args.apk_dirs or ["app/build/outputs/apk/xiaoji/prod"])]
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if not sdk:
        print("::error::缺少 Android SDK 路径", file=sys.stderr)
        return 1
    try:
        verified = verify_all(apk_dirs, Path(args.fingerprint_file), Path(sdk))
    except ValueError as error:
        print(f"::error::平台 APK 签名验证失败：{error}", file=sys.stderr)
        return 1
    except (OSError, subprocess.CalledProcessError) as error:
        # 不转储构建进程环境，防止 CI 凭据进入失败日志。
        print(f"::error::平台 APK 签名验证失败：{type(error).__name__}", file=sys.stderr)
        return 1

    digests = {digest for _, digest in verified}
    if len(digests) != 1:
        print("::error::多个 APK 签名证书指纹不一致", file=sys.stderr)
        return 1
    actual = next(iter(digests))

    for apk_path, digest in verified:
        print(f"平台 APK 签名 SHA-256（{apk_path.name}）：{digest}")
    if env_file := os.environ.get("GITHUB_ENV"):
        with open(env_file, "a", encoding="utf-8") as output:
            output.write(f"PLATFORM_APK_CERT_SHA256={actual}\n")
    if summary := os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(summary, "a", encoding="utf-8") as output:
            for apk_path, digest in verified:
                output.write(f"- 平台 APK 签名验证通过（`{apk_path.name}`）：`{digest}`\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
