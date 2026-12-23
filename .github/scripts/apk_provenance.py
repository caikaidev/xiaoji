#!/usr/bin/env python3
"""CI 辅助脚本：暂存 APK，并生成构建溯源信息 build-info.json。

子命令：
  stage       在 APK 输出目录中要求恰好一个 *.apk，原样复制到暂存目录，
              文件名追加 checkout 短 SHA、run ID 与 run attempt。
  build-info  读取本次运行的事件 payload 与环境变量，生成 build-info.json，
              并写入 Actions Summary。

所有来自事件的值都通过文件 / 环境变量读取并用 json 模块序列化，不拼接进 shell。
仅依赖 Python 标准库。
"""

from __future__ import annotations

import argparse
import datetime
import hashlib
import json
import os
import shutil
import subprocess
import sys
from pathlib import Path

SCHEMA_VERSION = 1
SHORT_SHA_LEN = 7


def fail(message: str) -> None:
    print(f"::error::{message}", file=sys.stderr)
    sys.exit(1)


def require_env(name: str) -> str:
    value = os.environ.get(name, "")
    if not value:
        fail(f"缺少环境变量 {name}")
    return value


def checkout_sha() -> str:
    """实际检出的提交（PR 事件下通常是 GitHub 生成的合并提交，不是 PR head）。"""
    result = subprocess.run(
        ["git", "rev-parse", "HEAD"], capture_output=True, text=True, check=True
    )
    sha = result.stdout.strip()
    if len(sha) != 40:
        fail(f"git rev-parse HEAD 返回了异常值: {sha!r}")
    return sha


def sha256_of(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def write_outputs(values: dict) -> None:
    output_file = os.environ.get("GITHUB_OUTPUT")
    lines = "".join(f"{k}={v}\n" for k, v in values.items())
    if output_file:
        with open(output_file, "a", encoding="utf-8") as f:
            f.write(lines)
    else:
        sys.stdout.write(lines)


def cmd_stage(args: argparse.Namespace) -> None:
    apk_dir = Path(args.apk_dir)
    matches = sorted(p for p in apk_dir.glob("*.apk") if p.is_file())
    if len(matches) == 0:
        fail(f"在 {apk_dir} 中没有找到 APK")
    if len(matches) > 1:
        names = ", ".join(p.name for p in matches)
        fail(f"在 {apk_dir} 中找到 {len(matches)} 个 APK（{names}），要求恰好一个")
    source = matches[0]

    run_id = require_env("GITHUB_RUN_ID")
    run_attempt = require_env("GITHUB_RUN_ATTEMPT")
    short_sha = checkout_sha()[:SHORT_SHA_LEN]
    staged_name = f"{source.stem}-{short_sha}-run{run_id}-attempt{run_attempt}.apk"

    staging_dir = Path(args.staging_dir)
    staging_dir.mkdir(parents=True, exist_ok=True)
    if any(staging_dir.iterdir()):
        fail(f"暂存目录 {staging_dir} 非空")
    staged = staging_dir / staged_name
    # 仅复制字节，不修改 APK 内容，也不改动 Gradle 原始输出
    shutil.copyfile(source, staged)
    if sha256_of(source) != sha256_of(staged):
        fail("暂存后的 APK 与原文件内容不一致")

    print(f"源 APK：{source}")
    print(f"暂存 APK：{staged}")
    write_outputs({"apk_path": str(staged), "apk_filename": staged_name})


def load_event() -> dict:
    path = os.environ.get("GITHUB_EVENT_PATH")
    if not path or not Path(path).is_file():
        return {}
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def pr_metadata(event_name: str, event: dict) -> dict:
    """PR 信息取自本次运行的事件 payload（触发时的快照），不查询 PR 当前状态。"""
    pr = event.get("pull_request") if event_name.startswith("pull_request") else None
    if not isinstance(pr, dict):
        return {"pr_number": None, "pr_head_sha": None, "pr_base_sha": None}
    number = pr.get("number", event.get("number"))
    return {
        "pr_number": int(number) if number is not None else None,
        "pr_head_sha": (pr.get("head") or {}).get("sha"),
        "pr_base_sha": (pr.get("base") or {}).get("sha"),
    }


def build_info(
    apk: Path,
    artifact_id: str,
    artifact_url: str,
    flavor: str | None = None,
) -> dict:
    repository = require_env("GITHUB_REPOSITORY")
    run_id = require_env("GITHUB_RUN_ID")
    server_url = os.environ.get("GITHUB_SERVER_URL", "https://github.com")
    event_name = require_env("GITHUB_EVENT_NAME")
    info = {
        "schema_version": SCHEMA_VERSION,
        "repository": repository,
        "event_name": event_name,
        **pr_metadata(event_name, load_event()),
        "checkout_sha": checkout_sha(),
        "github_sha": require_env("GITHUB_SHA"),
        "run_id": int(run_id),
        "run_attempt": int(require_env("GITHUB_RUN_ATTEMPT")),
        "run_url": f"{server_url}/{repository}/actions/runs/{run_id}",
        "generated_at": datetime.datetime.now(datetime.timezone.utc)
        .replace(microsecond=0)
        .strftime("%Y-%m-%dT%H:%M:%SZ"),
        **({"flavor": flavor} if flavor else {}),
        "apk_filename": apk.name,
        "apk_size_bytes": apk.stat().st_size,
        # 对暂存的 APK 字节本身求 SHA-256，而不是 artifact 压缩包摘要
        "apk_sha256": sha256_of(apk),
        "apk_signer_sha256": require_env("PLATFORM_APK_CERT_SHA256"),
        "apk_artifact_id": int(artifact_id),
        "apk_artifact_url": artifact_url,
    }
    return info


def summary_markdown(info: dict) -> str:
    def code(value) -> str:
        return "—" if value is None else f"`{value}`"

    rows = []
    if info.get("flavor"):
        rows.append(("Flavor", code(info["flavor"])))
    if info["pr_number"] is not None:
        rows += [
            ("PR", f"#{info['pr_number']}"),
            ("PR head SHA（PR 分支最新提交）", code(info["pr_head_sha"])),
        ]
    rows += [
        ("实际 checkout SHA（本次构建的源码）", code(info["checkout_sha"])),
        ("Run ID / attempt", f"`{info['run_id']}` / `{info['run_attempt']}`"),
        ("APK 文件名", code(info["apk_filename"])),
        ("APK SHA-256", code(info["apk_sha256"])),
        ("APK 签名证书 SHA-256", code(info["apk_signer_sha256"])),
        ("APK artifact ID", code(info["apk_artifact_id"])),
        ("APK artifact", f"[下载]({info['apk_artifact_url']})"),
    ]
    heading = f"## APK 构建溯源（{info['flavor']}）" if info.get("flavor") else "## APK 构建溯源"
    lines = [heading, "", "| 项 | 值 |", "| --- | --- |"]
    lines += [f"| {k} | {v} |" for k, v in rows]
    if info["pr_number"] is not None:
        note = (
            "相同：本次直接构建了 PR head。"
            if info["pr_head_sha"] == info["checkout_sha"]
            else "不同：本次构建的是 GitHub 生成的 PR 合并提交（PR head 合入 base），不是 PR head 本身。"
        )
        lines += ["", f"PR head 与实际 checkout：{note}"]
    return "\n".join(lines) + "\n"


def cmd_build_info(args: argparse.Namespace) -> None:
    apk = Path(args.apk)
    if not apk.is_file():
        fail(f"APK 不存在：{apk}")
    if not args.artifact_id.isdigit():
        fail(f"APK artifact ID 无效：{args.artifact_id!r}")
    if not args.artifact_url.startswith("https://"):
        fail("APK artifact URL 无效")

    info = build_info(apk, args.artifact_id, args.artifact_url, flavor=args.flavor)
    output = Path(args.output)
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(info, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(output.read_text(encoding="utf-8"))

    # 元数据 artifact 名按 flavor（若指定）与短 SHA / run ID / attempt 区分，保证多包构建唯一。
    prefix = f"build-info-{args.flavor}" if args.flavor else "build-info"
    artifact_name = "{}-{}-run{}-attempt{}".format(
        prefix, info["checkout_sha"][:SHORT_SHA_LEN], info["run_id"], info["run_attempt"]
    )
    write_outputs({"artifact_name": artifact_name})

    summary_file = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary_file:
        with open(summary_file, "a", encoding="utf-8") as f:
            f.write(summary_markdown(info))


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)

    stage = sub.add_parser("stage", help="暂存唯一的 APK")
    stage.add_argument("--apk-dir", required=True)
    stage.add_argument("--staging-dir", required=True)
    stage.set_defaults(func=cmd_stage)

    info = sub.add_parser("build-info", help="生成 build-info.json 与 Summary")
    info.add_argument("--apk", required=True)
    info.add_argument("--artifact-id", required=True)
    info.add_argument("--artifact-url", required=True)
    info.add_argument("--output", required=True)
    info.add_argument("--flavor", default=None, help="可选 flavor 名称，用于多包构建区分产物名与溯源")
    info.set_defaults(func=cmd_build_info)

    args = parser.parse_args()
    args.func(args)


if __name__ == "__main__":
    main()
