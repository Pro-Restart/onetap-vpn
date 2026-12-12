"""Prepare and reproduce a verified FreeTurn SDK update in GitHub Actions."""

import hashlib
import json
import os
import re
import subprocess
import sys
from pathlib import Path


ANDROID_REPO = "hackdiaz-dev/turn-proxy-android"
CORE_REPO = "hackdiaz-dev/free-turn-proxy"
GRADLE = Path("app/build.gradle.kts")
STABLE = r"(?:0|[1-9][0-9]*)(?:\.(?:0|[1-9][0-9]*)){2}"
SDK_PIN = r'^val freeTurnVersion = "(v[0-9.]+)"$'
SDK_DIGEST = r'^(    val expected = ")[0-9a-f]{64}("$)'
APP_NAME = r'^(        versionName = providers\.gradleProperty\("onetapReleaseVersion"\)\.orElse\(")([0-9.]+)("\)\.get\(\))$'
APP_CODE = r'^(        versionCode = providers\.gradleProperty\("onetapReleaseVersionCode"\)\.orElse\(")([0-9]+)("\)\.get\(\)\.toInt\(\))$'


def version(tag):
    if not re.fullmatch("v" + STABLE, tag):
        raise ValueError("Expected a stable version tag")
    return tuple(map(int, tag[1:].split(".")))


def gh(path, *args):
    return subprocess.check_output(["gh", "api", path, *args], text=True, encoding="utf-8")


def release(path):
    body = json.loads(gh(path))
    if body["draft"] or body["prerelease"]:
        raise ValueError("Upstream release is not stable")
    version(body["tag_name"])
    return body


def output(**values):
    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as stream:
        for name, value in values.items():
            print(f"{name}={value}", file=stream)


def bumped_version(gradle):
    (_, name, _), = re.findall(APP_NAME, gradle, re.M)
    (_, code, _), = re.findall(APP_CODE, gradle, re.M)
    major, minor, patch = version("v" + name)
    if major > 2099 or minor > 999 or patch >= 999:
        raise ValueError("Next patch exceeds the release version code scheme")
    return f"{major}.{minor}.{patch + 1}", int(code) + 1


def pin(gradle, sdk_tag, digest):
    version(sdk_tag)
    if not re.fullmatch(r"[a-f0-9]{64}", digest):
        raise ValueError("Invalid AAR SHA-256")
    name, code = bumped_version(gradle)
    substitutions = (
        (SDK_PIN, lambda _: f'val freeTurnVersion = "{sdk_tag}"'),
        (SDK_DIGEST, lambda match: match[1] + digest + match[2]),
        (APP_NAME, lambda match: match[1] + name + match[3]),
        (APP_CODE, lambda match: match[1] + str(code) + match[3]),
    )
    for pattern, replacement in substitutions:
        gradle, count = re.subn(pattern, replacement, gradle, flags=re.M)
        if count != 1:
            raise ValueError("Expected exactly one Gradle version or digest entry")
    return gradle


def prepare(gradle):
    android = release(f"repos/{ANDROID_REPO}/releases/latest")
    android_tag = android["tag_name"]
    properties = gh(f"repos/{ANDROID_REPO}/contents/gradle.properties?ref={android_tag}",
                    "-H", "Accept: application/vnd.github.raw+json")
    sdk_number, = re.findall(r"^freeturnAar\s*=\s*v?(" + STABLE + r")\s*$", properties, re.M)
    sdk_tag = "v" + sdk_number
    current, = re.findall(SDK_PIN, gradle, re.M)
    if version(sdk_tag) <= version(current):
        print(f"Android {android_tag} pins {sdk_tag}; the local pin is already {current}.")
        return

    output(sdk_tag=sdk_tag, android_tag=android_tag)
    core = release(f"repos/{CORE_REPO}/releases/tags/{sdk_tag}")
    if core["tag_name"] != sdk_tag:
        raise ValueError("Unexpected core release tag")
    url = f"https://github.com/{CORE_REPO}/releases/download/{sdk_tag}/freeturn.aar"
    asset, = (asset for asset in core["assets"]
              if asset["name"] == "freeturn.aar" and asset["browser_download_url"] == url)
    if not 0 < asset["size"] <= 100 * 1024 * 1024:
        raise ValueError("Unexpected AAR download size")
    archive = Path(f"app/build/freeturn/{sdk_tag}/freeturn.aar")
    archive.parent.mkdir(parents=True, exist_ok=True)
    subprocess.run(["curl", "--fail", "--silent", "--show-error", "--location", "--proto", "=https",
                    "--proto-redir", "=https", "--retry", "2", "--max-time", "180",
                    "--max-filesize", str(asset["size"]), "--output", str(archive), url], check=True)
    with archive.open("rb") as stream:
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
    if archive.stat().st_size != asset["size"] or asset.get("digest") != f"sha256:{digest}":
        raise ValueError("AAR differs from the official release metadata")

    release_version, _ = bumped_version(gradle)
    updated = pin(gradle, sdk_tag, digest)
    GRADLE.write_bytes(updated.encode())
    output(aar=archive, digest=digest, release_tag=f"v{release_version}",
           gradle_sha=hashlib.sha256(updated.encode()).hexdigest())


if __name__ == "__main__":
    gradle = GRADLE.read_text(encoding="utf-8")
    if sys.argv[1:] == ["prepare"]:
        prepare(gradle)
    elif sys.argv[1:] == ["pin"]:
        updated = pin(gradle, os.environ["SDK_TAG"], os.environ["SDK_DIGEST"]).encode()
        if hashlib.sha256(updated).hexdigest() != os.environ["GRADLE_SHA"]:
            raise ValueError("Gradle file differs from the tested candidate")
        GRADLE.write_bytes(updated)
    else:
        sys.exit("Expected prepare or pin")
