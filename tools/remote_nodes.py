"""Provision client profiles on configured FreeTurn and TrustTunnel nodes."""

import base64
import hashlib
import ipaddress
import json
import re
import shlex
import subprocess
from dataclasses import dataclass
from pathlib import Path, PurePosixPath
from threading import Lock
from urllib.parse import urlsplit

from trusttunnel_credentials import valid_client_name


MAX_RPC_BYTES = 2 * 1024 * 1024
FREETURN_NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,31}")
FREETURN_ALIAS = re.compile(r"xui-[0-9a-f]{28}")
FREETURN_PAYLOAD = re.compile(r"[A-Za-z0-9_-]+={0,2}")
MAX_FREETURN_PAYLOAD = 256 * 1024
HOSTNAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,252}")


class NodeError(Exception):
    pass


class NodeUnavailable(NodeError):
    pass


def freeturn_name(client):
    if not valid_client_name(client):
        raise ValueError("Invalid client name")
    if FREETURN_NAME.fullmatch(client) and not FREETURN_ALIAS.fullmatch(client):
        return client
    return "xui-" + hashlib.sha256(client.encode("ascii")).hexdigest()[:28]


def checked_link(value, scheme):
    if (isinstance(value, str) and value.startswith(scheme + "://")
            and len(value) > len(scheme) + 3 and not any(char.isspace() or not char.isprintable() for char in value)):
        return value
    return None


def parse_freeturn_reply(output):
    try:
        body = json.loads(output)
    except (ValueError, RecursionError):
        raise NodeError("Invalid FreeTurn RPC response") from None
    if not isinstance(body, dict) or body.get("proto", 3 if body.get("result") == "err" else None) != 3:
        raise NodeError("Invalid FreeTurn RPC version")
    if body.get("result") == "err":
        code = body.get("code")
        if code in ("not_found", "exists"):
            return code, None
        raise NodeError("FreeTurn rejected the command")
    if body.get("result") != "ok":
        raise NodeError("Invalid FreeTurn RPC result")
    values = [body.get("data", {key: value for key, value in body.items() if key != "logs"})]
    links = set()
    while values:
        value = values.pop()
        if isinstance(value, dict):
            values.extend(item for key, item in value.items() if key != "logs")
        elif isinstance(value, list):
            values.extend(value)
        elif link := checked_link(value, "freeturn"):
            links.add(link)
    if len(links) != 1:
        raise NodeError("Missing or ambiguous FreeTurn link")
    return "ok", links.pop()


def describe_freeturn_link(link, display_name, allow_direct):
    if display_name is None and allow_direct:
        return link
    encoded, separator, fragment = link.removeprefix("freeturn://").partition("#")
    if len(encoded) > MAX_FREETURN_PAYLOAD or not FREETURN_PAYLOAD.fullmatch(encoded):
        raise NodeError("Invalid FreeTurn profile")
    try:
        decoded = base64.urlsafe_b64decode(encoded + "=" * (-len(encoded) % 4))
        profile = json.loads(decoded.decode("utf-8"))
        if not isinstance(profile, dict):
            raise ValueError()
        if display_name is not None:
            profile["name"] = display_name
        if not allow_direct:
            profile["direct"] = False
        payload = json.dumps(profile, ensure_ascii=False, separators=(",", ":"), allow_nan=False).encode("utf-8")
        encoded = base64.urlsafe_b64encode(payload).decode("ascii").rstrip("=")
        if len(encoded) > MAX_FREETURN_PAYLOAD:
            raise ValueError()
    except (ValueError, RecursionError):
        raise NodeError("Invalid FreeTurn profile") from None
    # The Android importer prioritizes an explicit fragment over the payload name.
    suffix = separator + fragment if display_name is None else ""
    return "freeturn://" + encoded + suffix


@dataclass(frozen=True, repr=False)
class NodeSync:
    link: str | None = None
    failures: int = 0


class RemoteNode:
    def __init__(self, *, name, host, port, user, identity, known_hosts, timeout, kind, options):
        self.name = name
        self.host = host
        self.port = port
        self.user = user
        self.identity = identity
        self.known_hosts = known_hosts
        self.timeout = timeout
        self.kind = kind
        self.options = options
        self.lock = Lock()

    def ssh(self, argv, payload=b""):
        command = ["ssh", "-F", "none", "-T", "-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=yes",
                   "-o", "IdentitiesOnly=yes", "-o", "ClearAllForwardings=yes",
                   "-o", f"ConnectTimeout={min(self.timeout, 10)}", "-p", str(self.port),
                   "-l", self.user, "-i", str(self.identity)]
        if self.known_hosts is not None:
            path = str(self.known_hosts).replace("\\", "/").replace('"', '\\"')
            command += ["-o", f'UserKnownHostsFile="{path}"']
        command += [self.host, shlex.join(argv)]
        try:
            result = subprocess.run(command, input=payload, stdout=subprocess.PIPE,
                                    stderr=subprocess.DEVNULL, timeout=self.timeout, check=False)
        except (OSError, subprocess.SubprocessError):
            raise NodeUnavailable("SSH command did not complete") from None
        if result.returncode == 255:
            raise NodeUnavailable("SSH session failed")
        if len(result.stdout) > MAX_RPC_BYTES:
            raise NodeError("Unexpected SSH response size")
        return result

    def freeturn_rpc(self, subcommand, name):
        result = self.ssh([self.options["binaryPath"], subcommand, f"--name={name}"])
        status, link = parse_freeturn_reply(result.stdout)
        if status == "ok" and result.returncode != 0:
            raise NodeError("FreeTurn returned an unsuccessful exit code")
        return status, link

    def sync_freeturn(self, clients, selected):
        link = None
        failures = 0
        # Provision the requested account first so its credentials are available early.
        ordered = dict.fromkeys(([selected] if selected is not None else []) + list(clients))
        for index, client in enumerate(ordered):
            try:
                name = freeturn_name(client)
                status, uri = self.freeturn_rpc("client-conf", name)
                if status == "not_found":
                    status, uri = self.freeturn_rpc("client-add", name)
                    if status == "exists":
                        status, uri = self.freeturn_rpc("client-conf", name)
                if status != "ok":
                    raise NodeError("FreeTurn client provisioning failed")
                if client == selected:
                    link = describe_freeturn_link(uri, self.options.get("displayName"),
                                                 self.options.get("allowDirect", True))
            except NodeUnavailable:
                # The remaining accounts cannot be reached over this connection.
                failures += len(ordered) - index
                break
            except (NodeError, ValueError):
                failures += 1
        return NodeSync(link, failures)

    def sync_trusttunnel(self, clients, selected, rename=None, *, remove=None):
        request = {**self.options, "clients": clients, "selected": selected,
                   "rename": rename, "commandTimeout": self.timeout / 3}
        if remove is not None:
            request["remove"] = remove
        payload = json.dumps(request).encode("utf-8")
        if len(payload) > MAX_RPC_BYTES:
            raise NodeError("Too many clients for a TrustTunnel sync")
        helper = Path(__file__).with_name("trusttunnel_credentials.py").read_text(encoding="utf-8")
        result = self.ssh(["python3", "-c", helper], payload)
        if result.returncode != 0:
            raise NodeError("TrustTunnel provisioning failed")
        try:
            reply = json.loads(result.stdout)
            failures = reply["failures"]
            link = reply["link"]
            if type(failures) is not int or failures < 0 or (link is not None and not checked_link(link, "tt")):
                raise ValueError()
        except (ValueError, KeyError, TypeError, RecursionError):
            raise NodeError("Invalid TrustTunnel response") from None
        return NodeSync(link, failures)

    def rename(self, old, new, password, *, check_only=False):
        if not valid_client_name(old) or not valid_client_name(new) or old == new:
            raise NodeError("Invalid rename")
        with self.lock:
            if self.kind == "trusttunnel":
                result = self.sync_trusttunnel({} if check_only else {new: password}, None if check_only else new,
                                              {"old": old, "new": new, "check": check_only})
                if result.failures or (not check_only and not result.link):
                    raise NodeError("TrustTunnel could not complete the rename")
                return
            old_name, new_name = freeturn_name(old), freeturn_name(new)
            if old_name == new_name:
                raise NodeError("FreeTurn names collide")
            status, _ = self.freeturn_rpc("client-conf", new_name)
            if check_only:
                if status != "not_found":
                    raise NodeError("FreeTurn target already exists")
                return
            if status == "not_found":
                result = self.sync_freeturn({new: password}, new)
                if not result.link:
                    raise NodeError("FreeTurn could not create the replacement")
            elif status != "ok":
                raise NodeError("FreeTurn replacement is unavailable")
            self.remove_freeturn(old_name)

    def remove_freeturn(self, name):
        result = self.ssh([self.options["binaryPath"], "client-remove", f"--name={name}"])
        try:
            reply = json.loads(result.stdout)
            if not isinstance(reply, dict):
                raise ValueError()
            if reply.get("result") == "err" and reply.get("code") == "not_found" and reply.get("proto", 3) == 3:
                return
            if reply.get("proto") != 3 or reply.get("result") != "ok" or result.returncode != 0:
                raise ValueError()
        except (ValueError, RecursionError):
            raise NodeError("FreeTurn could not remove the client") from None

    def remove(self, name):
        if not valid_client_name(name):
            raise NodeError("Invalid client name")
        with self.lock:
            if self.kind == "freeturn":
                self.remove_freeturn(freeturn_name(name))
            elif self.sync_trusttunnel({}, None, remove=name).failures:
                raise NodeError("TrustTunnel could not remove the client")

    def synchronize(self, clients, selected=None):
        if (selected is not None and selected not in clients) or not all(map(valid_client_name, clients)):
            raise NodeError("Invalid client name")
        if not clients:
            return NodeSync()
        with self.lock:
            if self.kind == "freeturn":
                return self.sync_freeturn(clients, selected)
            return self.sync_trusttunnel(clients, selected)


def setting(entry, key, default=None):
    value = entry.get(key, default)
    if (not isinstance(value, str) or not value.strip() or len(value) > 1024
            or any(not item.isprintable() for item in value)):
        raise ValueError(f"Invalid remote node setting: {key}")
    return value


def ssh_host(value):
    try:
        address = ipaddress.ip_address(value.removeprefix("[").removesuffix("]"))
        if "%" in value:
            raise ValueError()
        return str(address)
    except ValueError:
        if not HOSTNAME.fullmatch(value):
            raise ValueError("Invalid remote host") from None
        return value


def public_address(value):
    output = urlsplit("//" + value)
    if (not output.hostname or output.path or output.username is not None or output.query or output.fragment
            or output.port == 0 or value.endswith(":")):
        raise ValueError("Invalid TrustTunnel public address")
    ssh_host(output.hostname)
    return value


def reload_argv(entry):
    command = entry.get("reloadCommand")
    if isinstance(command, str):
        command = shlex.split(command)
    if (not isinstance(command, list) or not command or not all(
        isinstance(arg, str) and arg and arg.isprintable() for arg in command
    ) or command[0].startswith("-")):
        raise ValueError("Invalid TrustTunnel reload command")
    return command


def load_remote_nodes(filename):
    if filename is None:
        return []
    with filename.open("rb") as stream:
        raw = stream.read(MAX_RPC_BYTES + 1)
    if len(raw) > MAX_RPC_BYTES:
        raise ValueError("Remote node configuration exceeds the size limit")
    data = json.loads(raw)
    if not isinstance(data, list):
        raise ValueError("Remote node configuration must be a JSON array")
    nodes = []
    names = set()
    for entry in data:
        if not isinstance(entry, dict) or type(entry.get("enabled", True)) is not bool:
            raise ValueError("Invalid remote node entry")
        if not entry.get("enabled", True):
            continue
        kind = setting(entry, "type")
        if kind not in {"freeturn", "trusttunnel"}:
            raise ValueError("Unknown remote node type")
        name = setting(entry, "name")
        if name in names:
            raise ValueError("Duplicate remote node name")
        names.add(name)
        host = ssh_host(setting(entry, "host"))
        user = setting(entry, "user", "root")
        if not re.fullmatch(r"[A-Za-z0-9_][A-Za-z0-9._-]*", user):
            raise ValueError("Invalid SSH user")
        port = entry.get("port", 22)
        timeout = entry.get("timeoutSec", 20)
        if type(port) is not int or not 1 <= port <= 65535 or type(timeout) is not int or not 3 <= timeout <= 600:
            raise ValueError("Invalid remote port or timeout")
        identity = filename.parent / Path(setting(entry, "identityFile")).expanduser()
        known_hosts = None
        if "knownHostsFile" in entry:
            known_hosts = filename.parent / Path(setting(entry, "knownHostsFile")).expanduser()
        binary = setting(entry, "binaryPath", "freeturn" if kind == "freeturn" else "/opt/trusttunnel/trusttunnel_endpoint")
        if binary.startswith("-"):
            raise ValueError("Invalid remote binary")
        options = {"binaryPath": binary}
        if kind == "freeturn":
            allow_direct = entry.get("allowDirect", True)
            if type(allow_direct) is not bool:
                raise ValueError("Invalid FreeTurn allowDirect flag")
            options["allowDirect"] = allow_direct
            if "displayName" in entry:
                options["displayName"] = setting(entry, "displayName").strip()
        else:
            credentials = PurePosixPath(setting(entry, "credentialsPath", "/opt/trusttunnel/credentials.toml"))
            if not credentials.is_absolute():
                raise ValueError("TrustTunnel credentials path must be absolute")
            options.update(credentialsPath=str(credentials), publicAddress=public_address(setting(entry, "publicAddress")),
                           settingsPath=setting(entry, "settingsPath", str(credentials.with_name("vpn.toml"))),
                           hostsPath=setting(entry, "hostsPath", str(credentials.with_name("hosts.toml"))),
                           reloadCommand=reload_argv(entry))
        nodes.append(RemoteNode(name=name, host=host, port=port, user=user, identity=identity,
                                known_hosts=known_hosts, timeout=timeout, kind=kind, options=options))
    return nodes
