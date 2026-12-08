#!/usr/bin/env python3
"""Synchronize upstream-versions.json and build.gradle.kts versionName/versionCode."""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
from pathlib import Path


def parse_semver_tuple(tag: str) -> tuple[int, int, int]:
    cleaned = tag.strip().lstrip("vV")
    nums = [int(x) for x in re.findall(r"\d+", cleaned)[:3]]
    while len(nums) < 3:
        nums.append(0)
    return nums[0], nums[1], nums[2]


def clean_tag(tag: str) -> str:
    return tag.strip().lstrip("vV")


def compute_version_code(cfma_tag: str, build_seq: int) -> int:
    major, minor, patch = parse_semver_tuple(cfma_tag)
    return major * 100_000_000 + minor * 1_000_000 + patch * 10_000 + build_seq


def update_build_gradle(gradle_path: Path, version_name: str, version_code: int) -> None:
    content = gradle_path.read_text(encoding="utf-8")

    new_content, n1 = re.subn(
        r'(versionName\s*=\s*")[^"]+(")',
        rf"\g<1>{version_name}\g<2>",
        content,
        count=1,
    )
    new_content, n2 = re.subn(
        r"(versionCode\s*=\s*)\d+",
        rf"\g<1>{version_code}",
        new_content,
        count=1,
    )

    if n1 != 1 or n2 != 1:
        raise RuntimeError(
            f"Failed to update versionName ({n1}) / versionCode ({n2}) in {gradle_path}"
        )

    gradle_path.write_text(new_content, encoding="utf-8")


def write_github_output(outputs: dict[str, str]) -> None:
    gh_out = os.environ.get("GITHUB_OUTPUT", "").strip()
    if not gh_out:
        return
    with open(gh_out, "a", encoding="utf-8") as f:
        for k, v in outputs.items():
            f.write(f"{k}={v}\n")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".", help="Repository root")
    parser.add_argument("--cfma-tag", default=None)
    parser.add_argument("--cfma-commit", default=None)
    parser.add_argument("--ts-tag", default=None)
    parser.add_argument("--increment-seq", action="store_true")
    parser.add_argument("--reset-seq", action="store_true")
    parser.add_argument("--write", action="store_true")
    args = parser.parse_args()

    root = Path(args.root).resolve()
    versions_path = root / "upstream-versions.json"
    gradle_path = root / "build.gradle.kts"

    data = json.loads(versions_path.read_text(encoding="utf-8"))

    changed_upstream = False
    if args.cfma_tag and args.cfma_tag != data["cfma"]["release_tag"]:
        data["cfma"]["release_tag"] = args.cfma_tag
        changed_upstream = True
    if args.cfma_commit:
        data["cfma"]["commit"] = args.cfma_commit
    if args.ts_tag and args.ts_tag != data["tailscale"]["release_tag"]:
        data["tailscale"]["release_tag"] = args.ts_tag
        changed_upstream = True

    build_seq = int(data.get("build_seq", 1))
    if args.reset_seq or changed_upstream:
        build_seq = 1
    elif args.increment_seq:
        build_seq += 1
    data["build_seq"] = build_seq

    cfma_tag = data["cfma"]["release_tag"]
    ts_tag = data["tailscale"]["release_tag"]

    cfma_ver = clean_tag(cfma_tag)
    ts_ver = clean_tag(ts_tag)
    version_name = f"{cfma_ver}-ts{ts_ver}"
    version_code = compute_version_code(cfma_tag, build_seq)
    release_tag = f"v{version_name}"

    if args.write:
        versions_path.write_text(
            json.dumps(data, indent=2, ensure_ascii=False) + "\n", encoding="utf-8"
        )
        update_build_gradle(gradle_path, version_name, version_code)

    outputs = {
        "version_name": version_name,
        "version_code": str(version_code),
        "release_tag": release_tag,
        "cfma_tag": cfma_tag,
        "ts_tag": ts_tag,
        "build_seq": str(build_seq),
    }
    write_github_output(outputs)
    print(json.dumps(outputs, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())
