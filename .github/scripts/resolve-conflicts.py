#!/usr/bin/env python3
"""LLM-assisted merge conflict and Tailscale Go bridge repair helper."""

from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import urllib.error
import urllib.request
from pathlib import Path

API_URL = os.environ.get("LLM_BASE_URL", "https://ai.cgxyserver.xyz/v1").rstrip("/") + "/chat/completions"
# Default model for upstream sync / conflict repair; override via LLM_MODEL when needed.
MODEL_NAME = os.environ.get("LLM_MODEL", "DeepSeek-V4.1-Flash")
# Whole-file conflict resolution can take a while on reasoning models.
LLM_TIMEOUT_SECONDS = int(os.environ.get("LLM_TIMEOUT_SECONDS", "600"))


def call_llm(system_prompt: str, user_prompt: str) -> str:
    api_key = os.environ.get("LLM_API_KEY", "").strip()
    if not api_key:
        raise RuntimeError("LLM_API_KEY environment variable is empty")

    payload = {
        "model": MODEL_NAME,
        "temperature": 0.1,
        "messages": [
            {"role": "system", "content": system_prompt},
            {"role": "user", "content": user_prompt},
        ],
    }

    req = urllib.request.Request(
        API_URL,
        data=json.dumps(payload).encode("utf-8"),
        headers={
            "Content-Type": "application/json",
            "Authorization": f"Bearer {api_key}",
            "User-Agent": "CatClub-Sync/1.0",
        },
        method="POST",
    )

    try:
        with urllib.request.urlopen(req, timeout=LLM_TIMEOUT_SECONDS) as resp:
            body = json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        err_body = e.read().decode("utf-8", errors="replace")
        raise RuntimeError(f"LLM API HTTP {e.code}: {err_body}") from e

    choices = body.get("choices") or []
    if not choices:
        raise RuntimeError(f"Empty LLM response: {body}")

    content = choices[0]["message"]["content"]
    if isinstance(content, list):
        content = "".join(
            part.get("text", "") for part in content if isinstance(part, dict)
        )
    return str(content)


def strip_markdown_fence(text: str) -> str:
    stripped = text.strip()
    m = re.match(r"^```[a-zA-Z0-9_-]*\n(.*)\n```$", stripped, re.DOTALL)
    if m:
        return m.group(1) + "\n"
    return text


def has_conflict_markers(text: str) -> bool:
    for line in text.splitlines():
        if line.startswith("<<<<<<< ") or line.strip() == "=======" or line.startswith(">>>>>>> "):
            return True
    return False


def run_git(*args: str) -> subprocess.CompletedProcess[str]:
    return subprocess.run(["git", *args], check=True, text=True, capture_output=True)


def resolve_merge_conflicts(root: Path) -> int:
    res = run_git("diff", "--name-only", "--diff-filter=U")
    conflicted = [line.strip() for line in res.stdout.splitlines() if line.strip()]
    if not conflicted:
        print("No merge conflicts detected.")
        return 0

    print(f"Conflicted files ({len(conflicted)}): {conflicted}")

    system_prompt = (
        "You are an expert Android/Kotlin/Go merge conflict resolver for the CatClub (猫猫俱乐部) project.\n"
        "CatClub is a fork of MetaCubeX/ClashMetaForAndroid that integrates official unmodified Tailscale "
        "via a separate ':tailscale' module and ':tailscale' process.\n"
        "Strict rules when resolving conflicts:\n"
        "1. Preserve CatClub branding ('猫猫俱乐部'), applicationId 'com.catclub.network', custom icons, "
        "docs/banner.png, single-image README.md, Updater.kt, and file_paths.xml.\n"
        "2. Preserve all ':tailscale' integration hooks (settings.gradle.kts, build.gradle.kts, "
        "core/src/main/golang/native/config/{tailscale.go,process.go}, config.go, main.c, Bridge.kt, Clash.kt, "
        "Intents.kt, ServiceStore.kt, TailscaleModule.kt, ConfigurationModule.kt, TunService.kt, ClashService.kt, "
        "MainApplication.kt, MainActivity.kt, MainDesign.kt, SettingsActivity.kt, SettingsDesign.kt, "
        "TailscaleActivity.kt, TailscaleDesign.kt, AndroidManifest.xml, strings.xml, upstream-versions.json, "
        "and Linux-only CI workflows).\n"
        "3. Keep official upstream MetaCubeX/mihomo submodule URL in .gitmodules and upstream CFMA bugfixes/features.\n"
        "4. Return ONLY the complete resolved file contents with NO markdown fences and NO conflict markers."
    )

    for rel_path in conflicted:
        file_path = root / rel_path
        if rel_path == ".gitmodules" or rel_path == "core/src/foss/golang/clash":
            # Always keep upstream's exact official mihomo submodule URL & SHA.
            run_git("checkout", "--theirs", rel_path)
            run_git("add", rel_path)
            print(f"Resolved {rel_path} using upstream (--theirs).")
            continue

        if rel_path in {"app/src/main/res/mipmap-hdpi/ic_launcher.png", "docs/banner.png"} or rel_path.endswith(".png"):
            run_git("checkout", "--ours", rel_path)
            run_git("add", rel_path)
            print(f"Resolved binary {rel_path} using CatClub (--ours).")
            continue

        raw_text = file_path.read_text(encoding="utf-8", errors="strict")
        user_prompt = (
            f"Resolve all git merge conflicts in file `{rel_path}`.\n"
            "Output ONLY the complete resolved file content.\n\n"
            f"--- FILE START ---\n{raw_text}\n--- FILE END ---"
        )

        resolved = strip_markdown_fence(call_llm(system_prompt, user_prompt))
        if has_conflict_markers(resolved):
            raise RuntimeError(f"LLM output for {rel_path} still contains conflict markers")
        if not resolved.strip():
            raise RuntimeError(f"LLM output for {rel_path} is empty")

        file_path.write_text(resolved, encoding="utf-8")
        run_git("add", rel_path)
        print(f"Resolved {rel_path} via {MODEL_NAME}.")

    return 0


def repair_tailscale_go(root: Path, error_file: Path) -> int:
    go_dir = root / "tailscale" / "src" / "main" / "golang"
    error_text = error_file.read_text(encoding="utf-8", errors="replace")[-12000:]

    go_files: dict[str, str] = {}
    for p in sorted(go_dir.glob("*.go")):
        go_files[p.name] = p.read_text(encoding="utf-8")

    go_mod = (go_dir / "go.mod").read_text(encoding="utf-8")

    system_prompt = (
        "You are an expert Go engineer maintaining CatClub's thin Go bridge in tailscale/src/main/golang/.\n"
        "A new upstream tailscale.com release changed an internal Go API and broke compilation.\n"
        "Output ONLY a valid JSON object mapping filename (e.g. 'engine.go', 'android_net.go', 'main.go') "
        "to its complete updated Go source code string. Do NOT wrap JSON in markdown fences."
    )

    files_blob = "\n\n".join(f"=== {name} ===\n{src}" for name, src in go_files.items())
    user_prompt = (
        f"go.mod:\n{go_mod}\n\n"
        f"Compiler error output:\n{error_text}\n\n"
        f"Current Go files:\n{files_blob}\n\n"
        "Fix ONLY what is needed for compilation with the new tailscale.com version while keeping "
        "all exported C symbols and JSON fields identical. Return JSON mapping updated filenames to full contents."
    )

    raw = strip_markdown_fence(call_llm(system_prompt, user_prompt)).strip()
    m = re.search(r"\{.*\}", raw, re.DOTALL)
    if not m:
        raise RuntimeError(f"LLM did not return JSON object: {raw[:500]}")

    updates = json.loads(m.group(0))
    if not isinstance(updates, dict) or not updates:
        raise RuntimeError("LLM returned empty or invalid patch map")

    for name, content in updates.items():
        if name not in go_files or not isinstance(content, str) or "package main" not in content:
            raise RuntimeError(f"Invalid Go file patch target or content for {name}")
        (go_dir / name).write_text(content if content.endswith("\n") else content + "\n", encoding="utf-8")
        print(f"Updated tailscale/src/main/golang/{name} via {MODEL_NAME}.")

    return 0


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--mode", required=True, choices=["merge", "go-fix"])
    parser.add_argument("--error-file", default="")
    args = parser.parse_args()

    root = Path(args.root).resolve()
    if args.mode == "merge":
        return resolve_merge_conflicts(root)
    if args.mode == "go-fix":
        if not args.error_file:
            raise RuntimeError("--error-file is required for --mode go-fix")
        return repair_tailscale_go(root, Path(args.error_file))
    return 1


if __name__ == "__main__":
    sys.exit(main())
