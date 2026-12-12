"""Update TrustTunnel credentials on a remote Linux node over SSH stdin."""

import json
import os
import re
import stat
import subprocess
import sys
import tempfile
import tomllib
from pathlib import Path


MAX_BYTES = 2 * 1024 * 1024
CLIENT_NAME = re.compile(r"[A-Za-z0-9._@-]+")


def valid_client_name(name):
    return isinstance(name, str) and 0 < len(name) <= 256 and CLIENT_NAME.fullmatch(name) is not None


def update_credentials(original, clients):
    records = tomllib.loads(original).get("client", [])
    if not isinstance(records, list) or not all(isinstance(record, dict) for record in records):
        raise ValueError("Invalid credentials file")
    existing = {record.get("username") for record in records if isinstance(record.get("username"), str)}
    additions = []
    skipped = 0
    for name, password in clients.items():
        if not valid_client_name(name):
            raise ValueError("Invalid client name")
        if name in existing:
            continue
        if not isinstance(password, str) or not password or len(password) > 1024:
            skipped += 1
            continue
        # JSON strings are also TOML basic strings when Unicode is kept intact.
        quoted_password = json.dumps(password, ensure_ascii=False).replace("\x7f", "\\u007f")
        additions.append(f"[[client]]\nusername = {json.dumps(name)}\npassword = {quoted_password}\n")
        existing.add(name)
    if not additions:
        return original, existing, skipped
    updated = original.rstrip("\r\n") + ("\n\n" if original else "") + "\n".join(additions)
    if len(updated.encode("utf-8")) > MAX_BYTES:
        raise ValueError("Credentials file exceeds the size limit")
    tomllib.loads(updated)
    return updated, existing, skipped


def replace_file(path, content, metadata):
    fd, pending = tempfile.mkstemp(prefix=".onetap-credentials-", dir=path.parent)
    try:
        with os.fdopen(fd, "wb") as stream:
            os.fchown(stream.fileno(), metadata.st_uid, metadata.st_gid)
            os.fchmod(stream.fileno(), stat.S_IMODE(metadata.st_mode))
            stream.write(content.encode("utf-8"))
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(pending, path)
    finally:
        if os.path.exists(pending):
            os.unlink(pending)


def rename_credentials(original, old, new, *, check_only=False):
    if not valid_client_name(old) or not valid_client_name(new) or old == new:
        raise ValueError("Invalid rename")
    clients = tomllib.loads(original).get("client", [])
    names = [row.get("username") for row in clients]
    if new in names:
        if check_only or old in names or names.count(new) != 1:
            raise ValueError("Target username is already present")
        return original
    if check_only or old not in names:
        return original
    if names.count(old) != 1:
        raise ValueError("Ambiguous username")
    sections = re.split(r"(?m)(?=^[ \t]*\[\[\s*client\s*\]\])", original)
    for index in range(1, len(sections)):
        if tomllib.loads(sections[index])["client"][0].get("username") == old:
            sections[index], count = re.subn(r"(?m)^([ \t]*username[ \t]*=)[^\r\n]*",
                                              lambda match: match[1] + " " + json.dumps(new), sections[index], count=1)
            if count != 1:
                break
            updated = "".join(sections)
            records = tomllib.loads(updated)["client"]
            if records == [{**row, "username": new} if row.get("username") == old else row for row in clients]:
                return updated
            break
    raise ValueError("Cannot safely rewrite credentials")


def remove_credentials(original, name):
    if not valid_client_name(name):
        raise ValueError("Invalid client name")
    parsed = tomllib.loads(original)
    remaining = [row for row in parsed.get("client", []) if row.get("username") != name]
    if len(remaining) == len(parsed.get("client", [])):
        return original
    sections = re.split(r"(?m)(?=^[ \t]*\[\[?[^\]\r\n]+\]\]?[ \t]*(?:#.*)?\r?$)", original)
    kept = []
    for section in sections:
        if re.match(r"^[ \t]*\[\[[ \t]*client[ \t]*\]\]", section):
            if tomllib.loads(section)["client"][0].get("username") == name:
                continue
        kept.append(section)
    updated = "".join(kept)
    if remaining:
        parsed["client"] = remaining
    else:
        parsed.pop("client")
    if tomllib.loads(updated) != parsed:
        raise ValueError("Cannot safely remove credentials")
    return updated


def update_node(request):
    import fcntl

    path = Path(request["credentialsPath"])
    lock_path = path.with_name(path.name + ".onetap.lock")
    with os.fdopen(os.open(lock_path, os.O_CREAT | os.O_WRONLY | os.O_NOFOLLOW, 0o600), "wb") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as stream:
            metadata = os.fstat(stream.fileno())
            if not stat.S_ISREG(metadata.st_mode):
                raise ValueError("Credentials path must be a regular file")
            data = stream.read(MAX_BYTES + 1)
        if len(data) > MAX_BYTES:
            raise ValueError("Credentials file exceeds the size limit")
        original = data.decode("utf-8")
        rename = request.get("rename")
        if rename:
            proposed = rename_credentials(original, rename["old"], rename["new"], check_only=rename["check"])
            if rename["check"]:
                return {"link": None, "failures": 0}
        else:
            proposed = original
        if "remove" in request:
            proposed = remove_credentials(proposed, request["remove"])
        updated, existing, failures = update_credentials(proposed, request["clients"])
        commands = {"cwd": path.parent, "stdin": subprocess.DEVNULL, "stderr": subprocess.DEVNULL,
                    "timeout": request["commandTimeout"], "check": True}
        if updated != original:
            replace_file(path, updated, metadata)
            try:
                subprocess.run(request["reloadCommand"], stdout=subprocess.DEVNULL, **commands)
            except (OSError, subprocess.SubprocessError):
                replace_file(path, original, metadata)
                try:
                    subprocess.run(request["reloadCommand"], stdout=subprocess.DEVNULL, **commands)
                except (OSError, subprocess.SubprocessError):
                    pass
                raise

        selected = request.get("selected")
        link = None
        if selected is not None and selected in existing:
            argv = [request["binaryPath"], request["settingsPath"], request["hostsPath"],
                    f"--client_config={selected}", f"--address={request['publicAddress']}"]
            output = subprocess.run(argv, stdout=subprocess.PIPE, **commands).stdout
            if len(output) > MAX_BYTES:
                raise ValueError("Unexpected export size")
            links = {line.strip() for line in output.decode("utf-8").splitlines()
                     if line.strip().startswith("tt://")}
            if len(links) != 1:
                raise ValueError("Unexpected TrustTunnel export")
            link = links.pop()
        return {"link": link, "failures": failures}


if __name__ == "__main__":
    try:
        payload = sys.stdin.buffer.read(MAX_BYTES + 1)
        if len(payload) > MAX_BYTES:
            raise ValueError("Request exceeds the size limit")
        print(json.dumps(update_node(json.loads(payload))))
    except Exception:
        # Exception messages and subprocess output may contain credentials.
        sys.exit(1)
