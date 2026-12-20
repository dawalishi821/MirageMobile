#!/usr/bin/env python3
"""Generates update.json for MirageMobile Android releases via the GitHub CLI."""

import datetime
import json
import os
import re
import subprocess
import sys

APK_RE = re.compile(r"^Mirage-(\d+)-([0-9a-fA-F]{7,40})-Android-(arm64-v8a|universal)\.apk$")
SHA_RE = re.compile(r"^([0-9a-fA-F]{64})\s+\*?(\S+)$")
SHA256_HEX_RE = re.compile(r"^[0-9a-f]{64}$")


def fetch_all_releases(repo: str) -> list[dict]:
    raw = subprocess.check_output(
        ["gh", "api", "--paginate", "--slurp", f"repos/{repo}/releases?per_page=100"],
        text=True,
    )
    pages = json.loads(raw)
    releases: list[dict] = []
    for page in pages:
        if isinstance(page, list):
            releases.extend(page)
        elif isinstance(page, dict):
            releases.append(page)
    return releases


def fetch_sha256_map(repo: str, assets: list[dict]) -> dict[str, str]:
    sums: dict[str, str] = {}
    for asset in assets:
        digest = asset.get("digest") or ""
        if isinstance(digest, str) and digest.startswith("sha256:"):
            candidate = digest[len("sha256:"):].strip().lower()
            if SHA256_HEX_RE.fullmatch(candidate):
                sums[asset["name"]] = candidate
    for asset in assets:
        if asset.get("name") == "SHA256SUMS.txt":
            txt = subprocess.check_output(
                [
                    "gh",
                    "api",
                    "-H",
                    "Accept: application/octet-stream",
                    f"repos/{repo}/releases/assets/{asset['id']}",
                ],
                text=True,
            )
            for line in txt.splitlines():
                match = SHA_RE.match(line.strip())
                if match:
                    fname = os.path.basename(match.group(2))
                    sha_hex = match.group(1).lower()
                    existing = sums.get(fname)
                    if existing and existing != sha_hex:
                        raise ValueError(
                            f"SHA256 mismatch for {fname}: digest={existing} vs SHA256SUMS={sha_hex}"
                        )
                    sums[fname] = sha_hex
            break
    return sums


def build_entry(repo: str, rel: dict) -> dict | None:
    if rel.get("draft"):
        return None
    tag = rel.get("tag_name") or ""
    assets = rel.get("assets") or []
    groups: dict[tuple[int, str], dict[str, dict]] = {}
    for asset in assets:
        name = asset.get("name") or ""
        match = APK_RE.match(name)
        if not match:
            continue
        vc = int(match.group(1))
        cm = match.group(2).lower()
        abi = match.group(3)
        groups.setdefault((vc, cm), {})[abi] = asset
    if not groups:
        return None
    if len(groups) > 1:
        if tag != "prerelease":
            keys = sorted(groups.keys())
            raise ValueError(
                f"Mismatched APK metadata in release {tag}: found groups {keys}"
            )
        # Rolling prerelease can briefly hold old and new APKs during upload-before-prune.
        ver_code, commit = max(groups.keys(), key=lambda key: (key[0], key[1]))
    else:
        ver_code, commit = next(iter(groups.keys()))
    matched = groups[(ver_code, commit)]

    sums = fetch_sha256_map(repo, assets)
    out_assets: dict[str, dict] = {}
    for abi, asset in matched.items():
        sha = sums.get(asset["name"], "")
        if not SHA256_HEX_RE.fullmatch(sha):
            continue
        out_assets[abi] = {
            "name": asset["name"],
            "url": asset["browser_download_url"],
            "size": int(asset.get("size") or 0),
            "sha256": sha,
        }
    if not out_assets:
        return None

    published_at = rel.get("published_at") or rel.get("created_at") or ""
    version_name = (
        f"beta-{commit[:7]}"
        if tag == "prerelease" and commit
        else tag
    )
    return {
        "tagName": tag,
        "title": rel.get("name") or f"Mirage {tag}",
        "versionCode": ver_code,
        "versionName": version_name,
        "commit": commit or "",
        "prerelease": bool(rel.get("prerelease")),
        "publishedAt": published_at,
        "htmlUrl": rel.get("html_url") or f"https://github.com/{repo}/releases/tag/{tag}",
        "notes": (rel.get("body") or "").strip(),
        "assets": out_assets,
    }


def rank_key(entry: dict) -> tuple[int, str]:
    return (entry["versionCode"], entry["publishedAt"])


def build_feed(repo: str, releases: list[dict]) -> dict:
    stable_candidates: list[dict] = []
    beta_candidates: list[dict] = []
    for rel in releases:
        entry = build_entry(repo, rel)
        if not entry:
            continue
        if entry["prerelease"]:
            beta_candidates.append(entry)
        else:
            stable_candidates.append(entry)

    stable = max(stable_candidates, key=rank_key) if stable_candidates else None
    beta = max(beta_candidates, key=rank_key) if beta_candidates else None
    if stable and beta and rank_key(beta) <= rank_key(stable):
        beta = None

    return {
        "schemaVersion": 1,
        "repository": repo,
        "generatedAt": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "stable": stable,
        "beta": beta,
    }


def main(argv: list[str]) -> int:
    if len(argv) != 2:
        print(f"Usage: {argv[0]} <output-path>", file=sys.stderr)
        return 2
    out_path = argv[1]
    repo = os.environ["REPO"]
    feed = build_feed(repo, fetch_all_releases(repo))
    with open(out_path, "w", encoding="utf-8") as handle:
        json.dump(feed, handle, ensure_ascii=False, indent=2)
        handle.write("\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
