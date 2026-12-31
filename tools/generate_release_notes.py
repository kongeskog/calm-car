#!/usr/bin/env python3
"""
Generates concise, user-facing Markdown release notes for a git tag range using
GitHub Models (https://models.github.ai/inference/chat/completions) with the
built-in GITHUB_TOKEN (`models: read`).

Stdlib-only Python 3. Designed to fail softly (non-zero exit with a warning on
stderr) so CI workflows can seamlessly fall back to `gh release create --generate-notes`.
"""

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

MODELS_ENDPOINT = "https://models.github.ai/inference/chat/completions"
DEFAULT_MODEL = "openai/gpt-4o-mini"
USER_AGENT = "CalmCar-ReleaseNotes/1.0 (+https://github.com/kongeskog/calm-car)"
REPO_URL = "https://github.com/kongeskog/calm-car"
MAX_CONTEXT_CHARS = 6000
HTTP_TIMEOUT = 30

SYSTEM_PROMPT = (
    "You write concise, factual, user-facing release notes for Calm Car, a minimalist "
    "E Ink Tesla remote and Bluetooth phone key app for the Mudita Kompakt (Android).\n"
    "Rules:\n"
    "- Output Markdown starting with `### What's changed` followed by 2 to 6 bullet points.\n"
    "- Start each bullet with a short **bold lead-in:** followed by a plain-English summary.\n"
    "- Focus on user-visible fixes and improvements (Bluetooth phone key, unlock on approach, "
    "walk-away lock, Fleet API, multi-car, controls, UI). Omit trivial version-bump or internal "
    "CI commits unless there are no user-facing changes.\n"
    "- Be strictly faithful to the provided commits and diff summary; never invent features.\n"
    "- Do not wrap the response in code fences or add a release title/preamble.\n"
    "- Keep total output under 180 words."
)


def run_git(*args: str) -> str:
    proc = subprocess.run(
        ["git", *args],
        capture_output=True,
        text=True,
        check=False,
    )
    if proc.returncode != 0:
        return ""
    return proc.stdout.strip()


def find_previous_tag(current_ref: str) -> str | None:
    prev = run_git("describe", "--tags", "--abbrev=0", "--match", "v*", f"{current_ref}^")
    if prev:
        return prev
    tags = [
        t.strip()
        for t in run_git("tag", "--list", "v*", "--sort=-v:refname").splitlines()
        if t.strip()
    ]
    for t in tags:
        if t != current_ref:
            return t
    return None


def collect_release_context(current_ref: str, prev_tag: str | None) -> str:
    rev_range = f"{prev_tag}..{current_ref}" if prev_tag else current_ref
    commits = run_git("log", "--no-merges", "--format=- %s%n%b", rev_range)
    if not commits:
        commits = run_git("log", "-n", "15", "--format=- %s", current_ref)
    diff_stat = run_git("diff", "--stat", prev_tag, current_ref) if prev_tag else ""

    parts = [f"Release ref: {current_ref}"]
    if prev_tag:
        parts.append(f"Previous tag: {prev_tag}")
    parts.append("\nCommits:\n" + (commits or "(none)"))
    if diff_stat:
        parts.append("\nChanged files:\n" + diff_stat)
    text = "\n".join(parts).strip()
    if len(text) > MAX_CONTEXT_CHARS:
        text = text[:MAX_CONTEXT_CHARS] + "\n... (truncated)"
    return text


def clean_model_output(raw: str) -> str:
    s = raw.strip()
    m = re.match(r"^```(?:markdown|md)?\s*\n([\s\S]*?)\n```$", s, re.IGNORECASE)
    if m:
        s = m.group(1).strip()
    return s


def call_github_models(
    prompt: str, token: str, model: str, endpoint: str = MODELS_ENDPOINT
) -> str:
    payload = {
        "model": model,
        "temperature": 0.2,
        "max_tokens": 350,
        "messages": [
            {"role": "system", "content": SYSTEM_PROMPT},
            {"role": "user", "content": prompt},
        ],
    }
    req = urllib.request.Request(
        endpoint,
        data=json.dumps(payload).encode("utf-8"),
        headers={
            "Authorization": f"Bearer {token}",
            "Content-Type": "application/json",
            "Accept": "application/json",
            "User-Agent": USER_AGENT,
        },
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=HTTP_TIMEOUT) as resp:
        data = json.loads(resp.read().decode("utf-8"))
    choices = data.get("choices") or []
    if not choices:
        raise RuntimeError("GitHub Models returned no choices")
    content = (choices[0].get("message") or {}).get("content") or ""
    cleaned = clean_model_output(str(content))
    if not cleaned:
        raise RuntimeError("GitHub Models returned empty content")
    return cleaned


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Generate Calm Car release notes via GitHub Models")
    parser.add_argument("--ref", default="HEAD", help="Target git tag or ref (default: HEAD)")
    parser.add_argument("--prev-tag", default="", help="Previous tag (auto-detected if omitted)")
    parser.add_argument(
        "--model", default=os.environ.get("RELEASE_NOTES_MODEL") or DEFAULT_MODEL
    )
    parser.add_argument(
        "--out", type=Path, default=None, help="Output file path (prints to stdout if omitted)"
    )
    parser.add_argument(
        "--print-context", action="store_true", help="Print collected git context and exit"
    )
    args = parser.parse_args(argv)

    prev = args.prev_tag.strip() or find_previous_tag(args.ref)
    context = collect_release_context(args.ref, prev)
    if args.print_context:
        print(context)
        return 0

    token = (os.environ.get("GITHUB_TOKEN") or os.environ.get("GH_TOKEN") or "").strip()
    if not token:
        print("WARNING: GITHUB_TOKEN not set; skipping AI release notes.", file=sys.stderr)
        return 1

    try:
        notes = call_github_models(context, token=token, model=args.model)
    except urllib.error.HTTPError as e:
        print(
            f"WARNING: GitHub Models HTTP {e.code}; falling back to GitHub generated notes.",
            file=sys.stderr,
        )
        return 1
    except Exception as e:
        print(
            f"WARNING: GitHub Models failed ({e}); falling back to GitHub generated notes.",
            file=sys.stderr,
        )
        return 1

    if args.ref.startswith("v"):
        ver = args.ref[1:]
        notes = (
            f"{notes}\n\n"
            f"### Installing\n\n"
            f"```bash\nadb install -r Calm-Car-{ver}.apk\n```\n\n"
            f"Installs over any earlier version and keeps your setup, keys, and vehicles."
        )
        if prev:
            notes = f"{notes}\n\n**Full Changelog**: {REPO_URL}/compare/{prev}...{args.ref}"

    if args.out:
        args.out.parent.mkdir(parents=True, exist_ok=True)
        args.out.write_text(notes + "\n", encoding="utf-8")
    else:
        print(notes)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
