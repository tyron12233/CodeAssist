#!/usr/bin/env python3
"""The catalog entry for one release of a CodeAssist plugin, as JSON on stdout.

    release_payload.py <release.json> <codeassist_plugin.toml>

release.json is `gh release view <tag> --json tagName,url,body,assets,isPrerelease,isDraft`; the manifest is the one
at that tag. Fails, saying why, on a release the "Get plugins" page could not offer.
"""
import json
import re
import sys
import tomllib

# The order an app that knows nothing about ABIs is served in: the first one present is the plain download.
ABIS = ["arm64-v8a", "armeabi-v7a", "x86_64", "x86"]
MAX_LINES = 6
MAX_CHARS = 700


def plain(text: str) -> str:
    """One line of markdown as plain text."""
    text = re.sub(r"!\[[^\]]*\]\([^)]*\)", "", text)
    text = re.sub(r"\[([^\]]+)\]\([^)]*\)", r"\1", text)
    text = re.sub(r"\s*\((?:[\w.-]+/[\w.-]+)?#\d+\)", "", text)
    text = re.sub(r"(\*\*|__|`)(.+?)\1", r"\2", text)
    return re.sub(r"\s+", " ", text).strip()


def whats_new(body: str) -> str:
    """The release notes' first bullets, or their first paragraph when there are none, as short plain lines."""
    bullets: list[str] = []
    paragraph: list[str] = []
    in_paragraph, in_bullet = True, False
    for line in body.replace("\r\n", "\n").split("\n"):
        bullet = re.match(r"[-*] +(.*)", line)
        if bullet:
            bullets.append(bullet[1])
            in_paragraph, in_bullet = False, True
        elif not line.strip():
            in_bullet = False
            in_paragraph = in_paragraph and not paragraph
        elif in_bullet and line.startswith("  ") and not re.match(r"\s*[-*] ", line):
            bullets[-1] += " " + line.strip()
        elif re.match(r"\s*([-*] |#|<!--|```|\|)", line):
            in_bullet = False
        elif in_paragraph:
            paragraph.append(line.strip())
    lines = [f"• {b}" for b in map(plain, bullets) if b] or [p for p in [plain(" ".join(paragraph))] if p]
    out = ""
    for line in lines[:MAX_LINES]:
        room = MAX_CHARS - len(out) - 1
        if len(line) > room:
            if not out:
                out = line[: room - 1].rsplit(" ", 1)[0] + "…"
            break
        out += ("\n" if out else "") + line
    return out


def payload(release: dict, manifest: dict) -> dict:
    plugin = manifest["plugin"]
    version = plugin["version"]
    if release.get("isDraft") or release.get("isPrerelease"):
        raise ValueError(f"{release['tagName']} is a draft or a prerelease")
    if release["tagName"] != f"v{version}":
        raise ValueError(f"the manifest at {release['tagName']} says version {version}")
    builds = {}
    for abi in ABIS:
        named = [a for a in release["assets"] if a["name"].endswith(f"-{version}-{abi}.apk")]
        if len(named) > 1:
            raise ValueError(f"more than one APK for {abi}: {[a['name'] for a in named]}")
        if named:
            builds[abi] = {"url": named[0]["url"], "size": named[0]["size"]}
    if not builds:
        raise ValueError(f"{release['tagName']} has no APK named *-{version}-<abi>.apk")
    first = next(iter(builds.values()))
    return {
        "id": plugin["id"],
        "version": version,
        "min_host_version": plugin.get("minHostVersion"),
        "size_bytes": first["size"],
        "download_url": first["url"],
        "page_url": release["url"],
        "abi_downloads": builds,
        "whats_new": whats_new(release.get("body") or ""),
        "capabilities": plugin.get("capabilities", []),
    }


if __name__ == "__main__":
    with open(sys.argv[1], encoding="utf-8") as r, open(sys.argv[2], "rb") as m:
        try:
            print(json.dumps(payload(json.load(r), tomllib.load(m)), ensure_ascii=False, indent=2))
        except (ValueError, KeyError) as e:
            sys.exit(f"cannot publish to the catalog: {e}")
