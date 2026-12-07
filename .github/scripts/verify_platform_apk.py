#!/usr/bin/env python3
"""校验实际产物的签名；不读取或打印私钥与签名口令。"""

import os
import re
import subprocess
import sys
from pathlib import Path


def verify(apk_dir: Path, fingerprint_file: Path, sdk: Path) -> str:
    apks = sorted(apk_dir.glob("*.apk"))
    if len(apks) != 1:
        raise ValueError("签名验证要求恰好一个 Prod APK")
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
    certificates = re.findall(
        r"^Signer #\d+ certificate SHA-256 digest:\s*([0-9a-fA-F]+)\s*$",
        result.stdout, re.MULTILINE,
    )
    if len(certificates) != 1 or certificates[0].upper() != expected:
        raise ValueError("APK 的实际签名与车机平台证书不一致")
    return expected


def main() -> int:
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if not sdk:
        print("::error::缺少 Android SDK 路径", file=sys.stderr)
        return 1
    try:
        actual = verify(Path("app/build/outputs/apk/prod"), Path("config/platform-signing.sha256"), Path(sdk))
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        # 不转储构建进程环境，防止 CI 凭据进入失败日志。
        print(f"::error::平台 APK 签名验证失败：{type(error).__name__}", file=sys.stderr)
        return 1
    print(f"平台 APK 签名 SHA-256：{actual}")
    if env_file := os.environ.get("GITHUB_ENV"):
        with open(env_file, "a", encoding="utf-8") as output:
            output.write(f"PLATFORM_APK_CERT_SHA256={actual}\n")
    if summary := os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(summary, "a", encoding="utf-8") as output:
            output.write(f"- 平台 APK 签名验证通过：`{actual}`\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
