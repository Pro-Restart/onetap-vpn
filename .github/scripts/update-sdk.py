"""Find, verify and pin a stable FreeTurn Android SDK."""

import hashlib
import json
import os
import re
import subprocess
import sys
from pathlib import Path

ANDROID = "hackdiaz-dev/turn-proxy-android"
CORE = "hackdiaz-dev/free-turn-proxy"
NUMBER = r"(?:0|[1-9][0-9]*)"
VERSION = rf"{NUMBER}\.{NUMBER}\.{NUMBER}"
PINS = {
    "repository": r'^(val freeTurnRepository = ")(hackdiaz-dev/(?:turn-proxy-android|free-turn-proxy))(")$',
    "tag": rf'^(val freeTurnVersion = ")(v{VERSION})(")$',
    "digest": r'^(    val expected = ")([a-f0-9]{64})(")$',
    "code": rf'^(        versionCode = providers\.gradleProperty\("onetapReleaseVersionCode"\)\.orElse\(")({NUMBER})("\)\.get\(\)\.toInt\(\))$',
    "name": rf'^(        versionName = providers\.gradleProperty\("onetapReleaseVersion"\)\.orElse\(")({VERSION})("\)\.get\(\))$',
}


def output(**values):
    with open(os.environ["GITHUB_OUTPUT"], "a") as stream:
        for key, value in values.items():
            print(f"{key}={value}", file=stream)


def get_pin(text, pin):
    (_, value, _), = re.findall(PINS[pin], text, re.M)
    return value


def replace_pins(text, **values):
    for pin, value in values.items():
        get_pin(text, pin)
        text = re.sub(PINS[pin], lambda match: match[1] + value + match[3], text, flags=re.M)
    return text


def version(tag):
    if not re.fullmatch("v" + VERSION, tag):
        raise SystemExit(f"Expected a stable vMAJOR.MINOR.PATCH tag, got {tag!r}")
    return tuple(map(int, tag[1:].split(".")))


def gh(path, *args):
    return subprocess.check_output(["gh", "api", path, *args], text=True, encoding="utf-8")


def stable_release(repository, release_ref="latest"):
    release = json.loads(gh(f"repos/{repository}/releases/{release_ref}"))
    if release["draft"] or release["prerelease"]:
        raise SystemExit("Expected a published stable release")
    version(release["tag_name"])
    return release


def check(gradle_file, text):
    current_repo = get_pin(text, "repository")
    current_tag = get_pin(text, "tag")
    repo = ANDROID
    release = stable_release(ANDROID)
    android_tag = release["tag_name"]
    if not any(asset["name"] == "freeturn.aar" for asset in release["assets"]):
        if current_repo == ANDROID:
            print("The latest Android release has no AAR. Keeping the current pin.")
            return
        # Use the SDK from the tagged Android build even if the core repo has a newer release.
        properties = gh(f"repos/{ANDROID}/contents/gradle.properties?ref={android_tag}",
                        "-H", "Accept: application/vnd.github.raw+json")
        core_version, = re.findall(rf"^freeturnAar[^\S\n]*=[^\S\n]*v?({VERSION})[^\S\n]*$", properties, re.M)
        tag = f"v{core_version}"
        repo = CORE
        if version(tag) <= version(current_tag):
            print(f"Android {android_tag} pins {tag}; the local pin is already {current_tag}.")
            return
        output(repository=repo, tag=tag, android_tag=android_tag)
        release = stable_release(repo, f"tags/{tag}")
        if release["tag_name"] != tag:
            raise SystemExit("Unexpected SDK tag")
    else:
        tag = release["tag_name"]
        if repo == current_repo and version(tag) <= version(current_tag):
            print(f"SDK is already up to date at {current_tag}.")
            return
        output(repository=repo, tag=tag, android_tag=android_tag)

    url = f"https://github.com/{repo}/releases/download/{tag}/freeturn.aar"
    asset, = (asset for asset in release["assets"] if asset["name"] == "freeturn.aar")
    if asset["browser_download_url"] != url:
        raise SystemExit("Unexpected SDK download URL")
    expected = asset.get("digest")
    if not expected or not re.fullmatch(r"sha256:[a-f0-9]{64}", expected):
        raise SystemExit("The upstream release asset has no valid SHA-256 digest")
    if not 0 < asset["size"] <= 100 * 1024 * 1024:
        raise SystemExit("Unexpected SDK download size")

    archive = gradle_file.parent / "build" / "freeturn" / tag / "freeturn.aar"
    archive.parent.mkdir(parents=True, exist_ok=True)
    subprocess.run(
        ["curl", "--fail", "--silent", "--show-error", "--location", "--proto", "=https",
         "--proto-redir", "=https", "--retry", "2", "--max-time", "180",
         "--max-filesize", str(asset["size"]), "--output", str(archive), url], check=True
    )
    with archive.open("rb") as stream:
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
    if archive.stat().st_size != asset["size"] or expected != f"sha256:{digest}":
        raise SystemExit("SDK digest differs from the upstream release metadata")
    updated, app_tag = bump_pins(text, repo, tag, digest)
    gradle_file.write_bytes(updated)
    output(digest=digest, aar=archive, app_tag=app_tag, gradle_sha=hashlib.sha256(updated).hexdigest())


def bump_pins(text, repo, tag, digest):
    if repo not in (ANDROID, CORE) or not re.fullmatch(r"[a-f0-9]{64}", digest):
        raise SystemExit("Invalid SDK release metadata")
    version(tag)
    major, minor, patch = version("v" + get_pin(text, "name"))
    code = int(get_pin(text, "code")) + 1
    if code > 2_100_000_000:
        raise SystemExit("Android versionCode limit reached")
    name = f"{major}.{minor}.{patch + 1}"
    updated = replace_pins(text, repository=repo, tag=tag, digest=digest, code=str(code), name=name)
    return updated.encode("utf-8"), f"v{name}"


def bump(gradle_file, text):
    repo, tag, digest = (os.environ[key] for key in ("SDK_REPOSITORY", "SDK_TAG", "SDK_DIGEST"))
    updated, app_tag = bump_pins(text, repo, tag, digest)
    if hashlib.sha256(updated).hexdigest() != os.environ["GRADLE_SHA"]:
        raise SystemExit("Gradle file differs from the tested candidate")
    gradle_file.write_bytes(updated)
    output(tag=app_tag)


if __name__ == "__main__":
    gradle_file = Path("app/build.gradle.kts")
    {"check": check, "bump": bump}[sys.argv[1]](gradle_file, gradle_file.read_text(encoding="utf-8"))
