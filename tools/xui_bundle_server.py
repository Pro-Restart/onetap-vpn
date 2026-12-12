#!/usr/bin/env python3
"""Serve the Kyssnet bundle builder and a token-protected 3x-ui integration."""

import base64
import hmac
import ipaddress
import json
import os
import re
import secrets
import ssl
import sqlite3
import sys
from concurrent.futures import Future, ThreadPoolExecutor
from dataclasses import dataclass
from http import HTTPStatus
from http.cookiejar import CookieJar
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from threading import Event, Lock, Thread
from time import monotonic, time
from urllib.error import HTTPError
from urllib.parse import quote, urlencode, urlsplit
from urllib.request import (
    HTTPCookieProcessor,
    HTTPRedirectHandler,
    HTTPSHandler,
    ProxyHandler,
    Request,
    build_opener,
)
from uuid import uuid4

from build_bundle import MAX_BYTES, MAX_PASSWORD_LENGTH, build_bundle
from access_db import AccessDB, DEFAULT_ACCESS_DB
from remote_nodes import NodeError, NodeSync, load_remote_nodes, valid_client_name


HERE = Path(__file__).resolve().parent
PROTOCOLS = {"vless", "hysteria", "hysteria2", "hy2", "trojan", "vmess"}
TRANSPORTS = {"tcp", "ws", "grpc", "xhttp"}
XHTTP_EXTRA_FIELDS = {
    "xPaddingBytes", "xPaddingObfsMode", "xPaddingKey", "xPaddingHeader",
    "xPaddingPlacement", "xPaddingMethod", "uplinkHTTPMethod", "sessionIDPlacement",
    "sessionIDKey", "sessionIDTable", "sessionIDLength", "seqPlacement", "seqKey",
    "uplinkDataPlacement", "uplinkDataKey", "scMaxEachPostBytes", "scMinPostsIntervalMs",
    "scMaxBufferedPosts", "scStreamUpServerSecs", "noGRPCHeader", "noSSEHeader",
}
EXTRA_SCHEMES = {"freeturn", "tt", "http", "https", "vless", "hysteria2", "hy2", "trojan", "vmess", "mieru"}
REQUEST_LIMIT = 8192
PANEL_LIMIT = 32 * 1024 * 1024
PANEL_TIMEOUT = 10
SYNC_INTERVAL = 60
SUBSCRIPTION_CACHE_TTL = 300


class PanelError(Exception):
    pass


class PanelRouteMissing(PanelError):
    pass


def environment_path():
    deployed = Path("/opt/otvpn-builder/.env")
    return deployed if deployed.is_file() else HERE / ".env"


def environment(path=None):
    path = path if path is not None else environment_path()
    values = {}
    if path.is_file():
        for line in path.read_text(encoding="utf-8-sig").splitlines():
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            key, sep, value = line.partition("=")
            if not sep or not re.fullmatch(r"[A-Z_][A-Z_0-9]*", key.strip()):
                raise ValueError("Invalid .env entry")
            value = value.strip()
            if len(value) >= 2 and value[0] == value[-1] and value[0] in "\"'":
                value = value[1:-1]
            values[key.strip()] = value
    values.update(os.environ)
    return values


@dataclass(frozen=True, repr=False)
class Config:
    base_url: str
    username: str
    password: str
    host: str
    extra_links: Path | None
    token: bytes
    remote_nodes_file: Path | None = None
    subscription_cache_ttl_sec: int = SUBSCRIPTION_CACHE_TTL

    @classmethod
    def from_env(cls, path=None):
        path = path if path is not None else environment_path()
        values = environment(path)

        def required(name):
            value = values.get(name)
            if not value:
                raise ValueError(f"{name} must be set")
            return value

        base = required("XUI_BASE_URL").rstrip("/")
        if any(char.isspace() or ord(char) < 32 for char in base):
            raise ValueError("XUI_BASE_URL contains whitespace or controls")
        parsed = urlsplit(base)
        if (parsed.scheme not in {"http", "https"} or not parsed.hostname or parsed.username is not None
                or parsed.query or parsed.fragment):
            raise ValueError("XUI_BASE_URL must be an HTTP(S) URL with an optional panel path")
        # urllib requires an ASCII URL, while the panel prefix may contain Unicode.
        base = f"{parsed.scheme}://{parsed.netloc}" + quote(parsed.path, safe="/%:@!$&'()*+,;=-._~")
        token = required("ADMIN_TOKEN")
        if not re.fullmatch(r"[!-~]{1,512}", token):
            raise ValueError("ADMIN_TOKEN must be printable ASCII without spaces")
        extra = values.get("EXTRA_LINKS_FILE")
        remote = values.get("REMOTE_NODES_FILE")
        try:
            ttl = int(values.get("SUBSCRIPTION_CACHE_TTL_SEC", str(SUBSCRIPTION_CACHE_TTL)))
        except ValueError:
            ttl = 0
        if ttl <= 0:
            raise ValueError("SUBSCRIPTION_CACHE_TTL_SEC must be a positive integer")
        return cls(base, required("XUI_USERNAME"), required("XUI_PASSWORD"),
                   public_host(required("XUI_PUBLIC_HOST")), path.parent / extra if extra else None, token.encode("ascii"),
                   path.parent / remote if remote else None, ttl)


def public_host(host):
    try:
        address = ipaddress.ip_address(host.removeprefix("[").removesuffix("]"))
        if "%" in host:
            raise ValueError("Scoped addresses are unsupported")
        return f"[{address}]" if address.version == 6 else str(address)
    except ValueError:
        try:
            domain = host.encode("idna").decode("ascii")
        except UnicodeError:
            domain = ""
        if len(domain) <= 253 and all(
            re.fullmatch(r"[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?", label)
            for label in domain.rstrip(".").split(".")
        ):
            return domain
        raise ValueError("XUI_PUBLIC_HOST must be a hostname or IP without a port")


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


class XuiPanel:
    def __init__(self, config):
        self.config = config
        self.cookies = CookieJar()
        self.opener = build_opener(ProxyHandler({}), NoRedirect(), HTTPCookieProcessor(self.cookies),
                                   HTTPSHandler(context=ssl.create_default_context()))
        self.lock = Lock()

    def request(self, path, data=None, csrf=None, *, content_type=None):
        headers = {
            "Accept": "application/json",
            "X-Requested-With": "XMLHttpRequest",
        }
        if csrf:
            headers["X-CSRF-Token"] = csrf
        if content_type:
            headers["Content-Type"] = content_type
        req = Request(self.config.base_url + path, data=data, headers=headers)
        with self.opener.open(req, timeout=PANEL_TIMEOUT) as response:
            body = response.read(PANEL_LIMIT + 1)
        if len(body) > PANEL_LIMIT:
            raise PanelError()
        obj = json.loads(body)
        if not isinstance(obj, dict):
            raise PanelError()
        return obj

    def login(self):
        self.cookies.clear()
        csrf = None
        try:
            csrf_response = self.request("/csrf-token")
            csrf = csrf_response.get("obj")
            if csrf_response.get("success") is not True or not isinstance(csrf, str) or not csrf:
                raise PanelError()
        except HTTPError as error:
            error.close()
            if error.code not in {404, 405}:
                raise
        data = urlencode({"username": self.config.username, "password": self.config.password}).encode()
        if self.request("/login", data, csrf).get("success") is not True:
            raise PanelError()

    def inbounds(self):
        with self.lock:
            try:
                if not len(self.cookies):
                    self.login()
                try:
                    response = self.request("/panel/api/inbounds/list")
                except HTTPError as error:
                    error.close()
                    if error.code not in {301, 302, 303, 307, 308, 401, 403}:
                        raise
                    self.login()
                    response = self.request("/panel/api/inbounds/list")
                if response.get("success") is not True or not isinstance(response.get("obj"), list):
                    raise PanelError()
                return response["obj"]
            except HTTPError as error:
                error.close()
                raise PanelError() from None
            except (OSError, ValueError):
                raise PanelError() from None

    def write_client(self, endpoint, payload):
        return self.write_panel("/panel/api/clients/" + endpoint, payload)

    def write_panel(self, path, payload):
        with self.lock:
            try:
                if not len(self.cookies):
                    self.login()
                try:
                    csrf = self.request("/csrf-token").get("obj")
                    if not isinstance(csrf, str) or not csrf:
                        raise PanelError()
                except HTTPError as error:
                    error.close()
                    if error.code not in {404, 405}:
                        raise PanelError() from None
                    csrf = None
                response = self.request(path, json.dumps(payload).encode(),
                                        csrf, content_type="application/json")
                if response.get("success") is not True:
                    raise PanelError()
                return response
            except HTTPError as error:
                error.close()
                if error.code in {404, 405}:
                    raise PanelRouteMissing() from None
                raise PanelError() from None
            except (OSError, ValueError):
                raise PanelError() from None

    def provision_client(self, email, inbounds, *, existing=False):
        ids = [row["id"] for row in inbounds]
        try:
            if existing:
                self.write_client(quote(email, safe="") + "/attach", {"inboundIds": ids})
            else:
                flow = next((value for row in inbounds if (value := client_flow(row))), "")
                self.write_client("add", {"client": new_client(email, flow), "inboundIds": ids})
        except PanelRouteMissing:
            sub_id = secrets.token_hex(12)
            for inbound in inbounds:
                client = new_client(email, client_flow(inbound), sub_id=sub_id)
                self.write_panel("/panel/api/inbounds/addClient", {
                    "id": inbound["id"], "settings": json.dumps({"clients": [client]}),
                })

    def delete_client(self, email):
        try:
            response = self.write_client("del/" + quote(email, safe=""), {})
        except PanelRouteMissing:
            failed = False
            for inbound, client in panel_records(self.inbounds(), email):
                protocol = inbound.get("protocol")
                key = {"trojan": "password", "shadowsocks": "email"}.get(protocol, "id")
                client_id = client.get(key)
                if key == "id" and not client_id and protocol in {"hysteria", "hysteria2", "hy2"}:
                    client_id = client.get("auth")
                if type(inbound.get("id")) is not int or inbound["id"] <= 0 or not isinstance(client_id, str) or not client_id:
                    failed = True
                    continue
                try:
                    self.write_panel(f"/panel/api/inbounds/{inbound['id']}/delClient/{quote(client_id, safe='')}", {})
                except PanelError:
                    failed = True
            if failed and any(panel_records(self.inbounds(), email)):
                raise PanelError()
        except PanelError:
            if self.client_exists(email):
                raise
        else:
            if any(row.get("nodePending") is True or row.get("deleteOutcome") == "pending"
                   for row in (response, mapping(response.get("obj")))):
                raise PanelError()
        if any(panel_records(self.inbounds(), email)):
            raise PanelError()

    def client_exists(self, email):
        with self.lock:
            try:
                response = self.request("/panel/api/clients/list")
                if response.get("success") is not True or not isinstance(response.get("obj"), list):
                    raise PanelError()
                return any(mapping(row).get("email") == email for row in response["obj"])
            except HTTPError as error:
                error.close()
                raise PanelError() from None
            except (OSError, ValueError):
                raise PanelError() from None


def mapping(value):
    return value if isinstance(value, dict) else {}


def object_field(value):
    return mapping(json.loads(value) if isinstance(value, str) and value else value)


def panel_records(inbounds, email):
    for inbound in inbounds:
        if not isinstance(inbound, dict):
            continue
        clients = object_field(inbound.get("settings")).get("clients")
        if isinstance(clients, list):
            for client in clients:
                if isinstance(client, dict) and client.get("email") == email:
                    yield inbound, client


def client_flow(inbound):
    stream = object_field(inbound.get("streamSettings"))
    if (inbound.get("protocol") == "vless" and inbound.get("disableFlow") is not True
            and stream.get("network", "tcp") in {"tcp", "raw"}
            and stream.get("security") in {"tls", "reality"}):
        return "xtls-rprx-vision"
    return ""


def new_client(email, flow, *, sub_id=None):
    return {"email": email, "id": str(uuid4()), "auth": secrets.token_urlsafe(24),
            "password": secrets.token_urlsafe(24), "subId": sub_id or secrets.token_hex(12),
            "security": "auto", "enable": True, "flow": flow}


def strings(value):
    return [item for item in value if isinstance(item, str)] if isinstance(value, list) else []


def text(value):
    return value if isinstance(value, str) else ""


def first(value):
    return next(iter(strings(value)), "") if isinstance(value, list) else text(value)


def inbound_order(inbound):
    def number(value):
        try:
            return int(value or 0)
        except (ValueError, TypeError, OverflowError):
            return 0

    return number(inbound.get("subSortIndex") or inbound.get("sortOrder") or inbound.get("sort")), number(inbound.get("id"))


def enabled_clients(inbounds, *, include_excluded=False):
    rows = (inbound for inbound in inbounds if isinstance(inbound, dict))
    for inbound in sorted(rows, key=inbound_order):
        if inbound.get("enable") is not True or (not include_excluded and inbound.get("excludeFromSub") is True):
            continue
        protocol = inbound.get("protocol")
        if not isinstance(protocol, str) or not protocol:
            continue
        try:
            settings = object_field(inbound.get("settings"))
        except ValueError:
            continue
        clients = settings.get("clients")
        if not isinstance(clients, list):
            continue
        for client in clients:
            if (isinstance(client, dict) and client.get("enable") is True
                    and valid_email(client.get("email"))):
                yield inbound, settings, client


def valid_email(value):
    # 3x-ui uses this field as a user identifier; it need not be an email address.
    return isinstance(value, str) and 0 < len(value) <= 256 and value == value.strip() \
        and value.isprintable()


def protocol_name(inbound):
    return "hysteria2" if inbound["protocol"] in {"hysteria", "hy2"} else inbound["protocol"]


def client_list(inbounds):
    users = {}
    for inbound, settings, client in enabled_clients(inbounds):
        profiles = users.setdefault(client["email"], [])
        protocol = inbound["protocol"]
        if protocol != "hysteria" or settings.get("version") not in (1, "1"):
            protocol = protocol_name(inbound)
        item = {"protocol": protocol, "remark": text(inbound.get("remark"))}
        if item not in profiles:
            profiles.append(item)
    return [{"email": email, "inbounds": users[email]} for email in sorted(users, key=str.casefold)]


def telegram_clients(inbounds, exported):
    ids = {client["email"]: set() for client in exported}
    for _, _, client in enabled_clients(inbounds, include_excluded=True):
        tg_id = client.get("tgId")
        if client["email"] in ids and re.fullmatch(r"[0-9]{1,16}", str(tg_id)):
            number = int(tg_id)
            if 0 < number < 2**52:
                ids[client["email"]].add(number)
    return [
        {"email": client["email"], "subscriptionToken": client["subscriptionToken"],
         "telegramIds": sorted(ids[client["email"]])}
        for client in exported
    ]


def transport_fields(stream, network):
    settings_name = {"tcp": "tcpSettings", "ws": "wsSettings", "grpc": "grpcSettings", "xhttp": "xhttpSettings"}[network]
    settings = mapping(stream.get(settings_name) or (stream.get("rawSettings") if network == "tcp" else None))
    if network == "tcp":
        header = mapping(settings.get("header"))
        if header.get("type") == "http":
            request = mapping(header.get("request"))
            return {"headerType": "http", "host": header_host(request), "path": first(request.get("path"))}
        return {}
    if network == "grpc":
        return {"serviceName": text(settings.get("serviceName")), "authority": text(settings.get("authority")),
                "mode": "multi" if settings.get("multiMode") is True else ""}
    fields = {"path": text(settings.get("path")), "host": text(settings.get("host")) or header_host(settings)}
    if network == "xhttp":
        fields["mode"] = text(settings.get("mode"))
        raw_extra = {**settings, **mapping(settings.get("extra"))}
        extra = {key: value for key, value in raw_extra.items()
                 if key in XHTTP_EXTRA_FIELDS and isinstance(value, (str, int, bool))}
        if extra:
            fields["extra"] = json.dumps(extra, ensure_ascii=False, separators=(",", ":"))
        padding = settings.get("xPaddingBytes")
        if isinstance(padding, (str, int)) and padding != "":
            fields["x_padding_bytes"] = str(padding)
    return fields


def header_host(settings):
    headers = mapping(settings.get("headers"))
    return first(headers.get("Host", headers.get("host")))


def tls_fields(stream):
    tls = mapping(stream.get("tlsSettings"))
    client = mapping(tls.get("settings"))
    return {"sni": text(tls.get("serverName")) or text(client.get("serverName")),
            "alpn": ",".join(strings(tls.get("alpn")) or strings(client.get("alpn"))),
            "fp": text(client.get("fingerprint")) or text(tls.get("fingerprint"))}


def reality_fields(stream):
    reality = mapping(stream.get("realitySettings"))
    client = mapping(reality.get("settings"))
    key = text(client.get("publicKey")) or text(reality.get("publicKey"))
    if not key:
        raise ValueError("Missing Reality public key")
    return {"pbk": key, "sni": first(reality.get("serverNames")) or text(client.get("serverName")),
            "sid": first(reality.get("shortIds")) or text(client.get("shortId")),
            "fp": text(client.get("fingerprint")) or text(reality.get("fingerprint")) or "chrome",
            "spx": text(client.get("spiderX")), "pqv": text(client.get("mldsa65Verify"))}


def pin_hex(pin):
    pin = pin.strip()
    cleaned = pin.replace(":", "")
    if re.fullmatch(r"[a-fA-F0-9]{64}", cleaned):
        return cleaned.lower()
    decoded = base64.b64decode(pin + "=" * (-len(pin) % 4), altchars=b"-_", validate=True)
    if len(decoded) != 32:
        raise ValueError("Invalid certificate pin")
    return decoded.hex()


def hysteria_fields(stream):
    params = {"security": "tls", **tls_fields(stream)}
    tls = mapping(stream.get("tlsSettings"))
    client_tls = mapping(tls.get("settings"))
    if client_tls.get("allowInsecure") is True or tls.get("allowInsecure") is True:
        params["insecure"] = "1"
    pins = client_tls.get("pinnedPeerCertSha256") or tls.get("pinnedPeerCertSha256")
    if pins:
        values = [pins] if isinstance(pins, str) else strings(pins)
        params["pinSHA256"] = ",".join(pin_hex(pin) for pin in values if pin)
    udp = mapping(stream.get("finalmask")).get("udp")
    for mask in udp if isinstance(udp, list) else []:
        mask = mapping(mask)
        opts = mapping(mask.get("settings"))
        if mask.get("type") == "salamander" and text(opts.get("password")):
            params.update({"obfs": "salamander", "obfs-password": opts["password"]})
        if mask.get("type") == "udphop" and text(opts.get("remotePorts")):
            params["mport"] = opts["remotePorts"]
    legacy = mapping(stream.get("hysteriaSettings") or stream.get("hysteria2Settings"))
    obfs = legacy.get("obfs")
    obfs_password = text(legacy.get("obfsPassword")) or text(mapping(obfs).get("password"))
    if "obfs" not in params and obfs_password and (obfs == "salamander" or mapping(obfs).get("type") == "salamander"):
        params.update({"obfs": "salamander", "obfs-password": obfs_password})
    return params


def client_uri(inbound, settings, client, host):
    protocol = protocol_name(inbound)
    if inbound["protocol"] == "hysteria" and settings.get("version") in (1, "1"):
        raise ValueError("Hysteria v1 is unsupported")
    port = inbound.get("port")
    if type(port) is not int or not 1 <= port <= 65535:
        raise ValueError("Invalid inbound port")
    stream = object_field(inbound.get("streamSettings"))
    name = text(inbound.get("remark")).strip() or f"{protocol} {port}"
    if protocol == "hysteria2":
        credential = text(client.get("auth")) or text(client.get("password"))
        params = hysteria_fields(stream)
    else:
        credential = text(client.get("password" if protocol == "trojan" else "id"))
        network = text(stream.get("network")) or "tcp"
        network = {"raw": "tcp", "splithttp": "xhttp"}.get(network, network)
        security = text(stream.get("security")) or "none"
        if network not in TRANSPORTS or security not in {"none", "tls", "reality"}:
            raise ValueError("Unsupported inbound transport or security")
        params = {"type": network, "security": security, **transport_fields(stream, network)}
        if security == "tls":
            params.update(tls_fields(stream))
        if security == "reality":
            params.update(reality_fields(stream))
        if protocol == "vless":
            params["encryption"] = text(settings.get("encryption")) or "none"
            flow_supported = params["encryption"] != "none" or (network == "tcp" and security in {"tls", "reality"})
            if inbound.get("disableFlow") is not True and flow_supported:
                params["flow"] = text(client.get("flow"))
    if not credential:
        raise ValueError("Missing inbound client credential")
    if protocol == "vmess":
        payload = {"v": "2", "ps": name, "add": host.removeprefix("[").removesuffix("]"), "port": str(port),
                   "id": credential, "aid": str(client.get("alterId", 0)), "scy": text(client.get("security")) or "auto",
                   "net": network, "type": params.get("headerType", params.get("mode", "none")),
                   "tls": security if security != "none" else ""}
        payload.update({key: value for key, value in params.items() if value and key not in {"type", "security", "headerType"}})
        if network == "grpc":
            payload["path"] = params["serviceName"]
        return "vmess://" + base64.b64encode(json.dumps(payload, ensure_ascii=False).encode()).decode("ascii")
    query = urlencode({key: value for key, value in params.items() if value}, quote_via=quote)
    return f"{protocol}://{quote(credential, safe='')}@{host}:{port}?{query}#{quote(name, safe='')}"


def personal_links(inbounds, email, host):
    links = []
    for inbound, settings, client in enabled_clients(inbounds):
        if client["email"] == email and inbound["protocol"] in PROTOCOLS:
            try:
                links.append(client_uri(inbound, settings, client, host))
            except ValueError:
                continue
    return list(dict.fromkeys(links))


def read_extra_links(path):
    if path is None:
        return []
    with path.open("rb") as stream:
        data = stream.read(MAX_BYTES + 1)
    if len(data) > MAX_BYTES:
        raise ValueError("Extra links exceed the size limit")
    return [line for raw in data.decode("utf-8-sig").splitlines()
            if (line := raw.strip()).partition("://")[0].lower() in EXTRA_SCHEMES and "://" in line]


def make_bundle(links, extra, password):
    content = "\n".join(dict.fromkeys([*links, *extra])) + "\n"
    return build_bundle(content.encode("utf-8"), password)


def active_accounts(inbounds):
    credentials = {}
    for _, _, client in enabled_clients(inbounds):
        name = client["email"]
        if not valid_client_name(name):
            continue
        password = text(client.get("password")) or text(client.get("auth"))
        id_value = text(client.get("id"))
        previous = credentials.get(name)
        if previous is None or (not previous[0] and password):
            credentials[name] = (password, id_value)
        elif not previous[0] and not previous[1] and id_value:
            credentials[name] = (password, id_value)
    return {name: password or id_value or None for name, (password, id_value) in credentials.items()}


def synchronize_node(node, accounts, selected=None):
    try:
        return node.synchronize(accounts, selected)
    except (NodeError, OSError):
        return NodeSync(failures=len(accounts))


def background_sync(stop, subscriptions):
    while not stop.is_set():
        started = monotonic()
        try:
            failures = subscriptions.warm(stop)
            if failures:
                print(f"Remote synchronization could not complete {failures} account operations.", flush=True)
        except PanelError:
            print("Remote synchronization could not reach the 3x-ui panel.", flush=True)
        stop.wait(max(0, SYNC_INTERVAL - (monotonic() - started)))


def collect_bundle_links(config, inbounds, email, nodes, *, sync_all=True, allowed=None, report=None):
    if not any(client["email"] == email for _, _, client in enabled_clients(inbounds)):
        return [], []
    accounts = active_accounts(inbounds) if nodes else {}
    if allowed is not None:
        accounts = {name: secret for name, secret in accounts.items() if allowed(name)}
    if not sync_all and nodes:
        if email not in accounts:
            raise NodeError("Invalid client name")
        accounts = {email: accounts[email]}
    with ThreadPoolExecutor(max_workers=min(8, len(nodes) + 2)) as executor:
        local = executor.submit(personal_links, inbounds, email, config.host)
        extra = executor.submit(read_extra_links, config.extra_links)
        ordered_nodes = sorted(nodes, key=lambda node: node.kind != "freeturn")
        remote = [executor.submit(synchronize_node, node, accounts, email) for node in ordered_nodes]
        links = []
        for node, request in zip(ordered_nodes, remote):
            result = request.result()
            if report:
                report(node, result)
            if result.link is None:
                continue
            links.append(result.link)
        if len(links) != len(ordered_nodes):
            raise NodeError("Incomplete personal bundle")
        return links + local.result(), extra.result()


def attachment(email):
    stem = re.sub(r'[<>:"/\\|?*]', "_", email).strip(". ") or "client"
    fallback = re.sub(r"[^a-zA-Z0-9@._-]", "_", stem)
    return f"attachment; filename=\"{fallback}.otvpn\"; filename*=UTF-8''{quote(stem + '.otvpn', safe='')}"


def subscription_token(admin_token, email, generation=0):
    identity = f"{email}\0{generation}" if generation else email
    return hmac.digest(admin_token, identity.encode("utf-8"), "sha256").hex()


class BundleError(Exception):
    def __init__(self, status, message):
        super().__init__(message)
        self.status = status


@dataclass(repr=False)
class SubscriptionEntry:
    email: str
    bundle: bytes | None = None
    expires: float = 0
    retry_after: float = 0
    pending: Future | None = None


class BundleSubscriptions:
    def __init__(self, config, panel, nodes=(), *, clock=monotonic, access=None):
        self.config = config
        self.panel = panel
        self.nodes = nodes
        self.clock = clock
        self.access = access
        self.lock = Lock()
        self.panel_lock = Lock()
        self.active = {}
        self.access_until = 0
        self.policy_revision = 0
        self.node_results = {}
        self.executor = ThreadPoolExecutor(max_workers=4)

    def report_node(self, node, result):
        status = "ok" if result.link and not result.failures else "failed"
        with self.lock:
            self.node_results[id(node)] = (status, int(time()))

    def node_status(self):
        with self.lock:
            return [
                {"name": getattr(node, "name", node.kind), "kind": node.kind,
                 "status": state[0], "checkedAt": state[1]}
                for node in self.nodes
                for state in [self.node_results.get(id(node), ("unknown", None))]
            ]

    def refresh_clients(self, *, if_expired=False):
        with self.panel_lock:
            with self.lock:
                if if_expired and self.clock() < self.access_until:
                    return
            inbounds = self.panel.inbounds()
            clients = client_list(inbounds)
            clients = [client for client in clients if self.allowed(client["email"])]
            with self.lock:
                active = {}
                for client in clients:
                    email = client["email"]
                    token = self.token(email)
                    active[token] = self.active.get(token) or SubscriptionEntry(email)
                    client["subscriptionToken"] = token
                self.active = active
                self.access_until = self.clock() + 2 * SYNC_INTERVAL
            return inbounds, clients

    def get(self, token):
        if self.access:
            revision = self.access.policy_revision()
            with self.lock:
                changed = revision != self.policy_revision
                if changed:
                    self.access_until = 0
                    self.policy_revision = revision
        # A current panel snapshot authorizes cached reads without any network calls.
        with self.lock:
            expired = self.clock() >= self.access_until
        inbounds = None
        if expired:
            snapshot = self.refresh_clients(if_expired=True)
            if snapshot is not None:
                inbounds = snapshot[0]
        with self.lock:
            entry = self.active.get(token)
            if entry is None or not self.allowed(entry.email) or token != self.token(entry.email):
                raise BundleError(HTTPStatus.NOT_FOUND, "Подписка не найдена.")
            if entry.bundle is not None:
                if self.clock() >= max(entry.expires, entry.retry_after):
                    self.schedule(token, entry, inbounds)
                return entry.bundle
            pending = self.schedule(token, entry, inbounds)
        bundle = pending.result()
        if not self.allowed(entry.email) or token != self.token(entry.email):
            raise BundleError(HTTPStatus.NOT_FOUND, "Подписка не найдена.")
        return bundle

    def schedule(self, token, entry, inbounds):
        # The caller holds self.lock, so concurrent requests share one build.
        if entry.pending is None:
            entry.pending = self.executor.submit(self.refresh_entry, token, entry, inbounds, entry.bundle)
        return entry.pending

    def refresh_entry(self, token, entry, inbounds, previous):
        try:
            if inbounds is None:
                inbounds, _ = self.refresh_clients()
            with self.lock:
                if self.active.get(token) is not entry:
                    raise BundleError(HTTPStatus.NOT_FOUND, "Подписка не найдена.")
            links, extra = self.links(inbounds, entry.email, sync_all=False)
            bundle = self.encode(links, extra, "")
            with self.lock:
                if self.active.get(token) is not entry:
                    raise BundleError(HTTPStatus.NOT_FOUND, "Подписка не найдена.")
                if entry.bundle is previous:
                    self.store(entry, bundle)
                return entry.bundle
        except (PanelError, BundleError):
            with self.lock:
                entry.retry_after = self.clock() + SYNC_INTERVAL
            raise
        finally:
            with self.lock:
                entry.pending = None

    def warm(self, stop):
        inbounds, clients = self.refresh_clients()
        failures = 0
        for client in clients:
            if stop.is_set():
                break
            token = client["subscriptionToken"]
            with self.lock:
                entry = self.active.get(token)
                if entry is None or self.clock() < entry.retry_after:
                    continue
                pending = self.schedule(token, entry, inbounds)
            try:
                pending.result()
            except (PanelError, BundleError):
                failures += 1
        return failures

    def build(self, email, password):
        inbounds, _ = self.refresh_clients()
        token = self.token(email)
        with self.lock:
            entry = self.active.get(token)
        links, extra = self.links(inbounds, email)
        bundle = self.encode(links, extra, password)
        public_bundle = self.encode(links, extra, "") if password else bundle
        with self.lock:
            if entry is not None and self.active.get(token) is entry:
                self.store(entry, public_bundle)
        return bundle

    def store(self, entry, bundle):
        entry.bundle = bundle
        entry.expires = self.clock() + self.config.subscription_cache_ttl_sec
        entry.retry_after = 0

    def links(self, inbounds, email, *, sync_all=True):
        if self.access:
            with self.access.exclusive():
                return self.collect(inbounds, email, sync_all)
        return self.collect(inbounds, email, sync_all)

    def allowed(self, email):
        return not self.access or not self.access.blocked(email)

    def token(self, email):
        return subscription_token(self.config.token, email, self.access.token_generation(email) if self.access else 0)

    def collect(self, inbounds, email, sync_all):
        if not self.allowed(email):
            raise BundleError(HTTPStatus.NOT_FOUND, "Подписка недоступна.")
        try:
            links, extra = collect_bundle_links(self.config, inbounds, email, self.nodes, sync_all=sync_all,
                                                allowed=self.allowed if self.access else None, report=self.report_node)
        except NodeError:
            raise BundleError(HTTPStatus.BAD_GATEWAY,
                              "Не удалось получить персональные профили со всех узлов. Повторите попытку.") from None
        except (ValueError, OSError):
            raise BundleError(HTTPStatus.UNPROCESSABLE_ENTITY, "Проверьте конфигурацию генератора.") from None
        if not links:
            raise BundleError(HTTPStatus.NOT_FOUND, "У пользователя нет доступных профилей для экспорта.")
        return links, extra

    @staticmethod
    def encode(links, extra, password):
        try:
            return make_bundle(links, extra, password)
        except (ValueError, OSError):
            raise BundleError(HTTPStatus.UNPROCESSABLE_ENTITY,
                              "Не удалось создать бандл. Проверьте конфигурацию генератора.") from None


def handler_for(config, panel, nodes=(), *, subscriptions=None, miniapp=None):
    page = (HERE / "bundle-builder.html").read_bytes()
    webapp_page = (HERE / "miniapp.html").read_text(encoding="utf-8")
    open_page = (HERE / "open.html").read_text(encoding="utf-8")
    subscriptions = subscriptions or BundleSubscriptions(config, panel, nodes)
    if miniapp is not None:
        from telegram_webapp import WebAppError

    get_routes = {"me", "admin/state", "bundle"}
    post_routes = {"request-access", "admin/grant", "admin/revoke", "admin/rename"}

    class Handler(BaseHTTPRequestHandler):
        def setup(self):
            self.request.settimeout(PANEL_TIMEOUT)
            super().setup()

        def log_message(self, *_):
            pass

        def respond(self, status, body, content_type, *, policy="frame-ancestors 'none'", cache_control="no-store", **headers):
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", cache_control)
            self.send_header("X-Content-Type-Options", "nosniff")
            self.send_header("Referrer-Policy", "no-referrer")
            self.send_header("Content-Security-Policy", policy)
            for name, value in headers.items():
                self.send_header(name.replace("_", "-"), value)
            self.end_headers()
            self.wfile.write(body)

        def json_response(self, status, data, **headers):
            self.respond(status, json.dumps(data, ensure_ascii=False).encode(), "application/json; charset=utf-8", **headers)

        def authorized(self):
            scheme, _, supplied = self.headers.get("Authorization", "").partition(" ")
            if scheme.lower() == "bearer" and hmac.compare_digest(supplied.encode("latin-1"), config.token):
                return True
            self.json_response(HTTPStatus.UNAUTHORIZED, {"error": "Введите токен администратора."},
                               WWW_Authenticate="Bearer")
            return False

        def do_GET(self):
            subscription = re.fullmatch(r"/sub/([0-9a-f]{64})\.otvpn", self.path)
            if self.path in {"/", "/bundle-builder.html"}:
                self.respond(HTTPStatus.OK, page, "text/html; charset=utf-8")
            elif self.path.partition("?")[0] == "/open.html":
                nonce = secrets.token_urlsafe(24)
                policy = (f"default-src 'none'; script-src 'nonce-{nonce}'; style-src 'unsafe-inline'; "
                          "base-uri 'none'; frame-ancestors 'none'")
                self.respond(HTTPStatus.OK, open_page.replace("__SCRIPT_NONCE__", nonce).encode(),
                             "text/html; charset=utf-8", policy=policy)
            elif self.path.partition("?")[0] in {"/webapp", "/webapp/"}:
                nonce = secrets.token_urlsafe(24)
                policy = (f"default-src 'none'; script-src 'nonce-{nonce}' https://telegram.org/js/telegram-web-app.js; "
                          "style-src 'unsafe-inline'; connect-src 'self'; base-uri 'none'; form-action 'none'; "
                          "frame-ancestors https://web.telegram.org https://*.telegram.org")
                self.respond(HTTPStatus.OK, webapp_page.replace("__SCRIPT_NONCE__", nonce).encode(),
                             "text/html; charset=utf-8", policy=policy,
                             cache_control="no-store, no-cache, must-revalidate, max-age=0", Pragma="no-cache")
            elif self.path.startswith("/webapp/api/"):
                self.webapp_api(self.path.removeprefix("/webapp/api/"), get_routes)
            elif self.path in {"/api/clients", "/api/bot/clients"}:
                if self.authorized():
                    try:
                        inbounds, clients = subscriptions.refresh_clients()
                    except PanelError:
                        self.panel_failure()
                    else:
                        if self.path == "/api/bot/clients":
                            clients = telegram_clients(inbounds, clients)
                        self.json_response(HTTPStatus.OK, {"clients": clients})
            elif subscription:
                self.send_bundle(lambda: subscriptions.get(subscription[1]), "config",
                                 Access_Control_Allow_Origin="https://web.telegram.org")
            else:
                self.json_response(HTTPStatus.NOT_FOUND, {"error": "Страница не найдена."})

        def do_POST(self):
            if self.path.startswith("/webapp/api/"):
                self.webapp_api(self.path.removeprefix("/webapp/api/"), post_routes)
                return
            if self.path != "/api/build":
                self.json_response(HTTPStatus.NOT_FOUND, {"error": "Страница не найдена."})
                return
            if not self.authorized():
                return
            try:
                if self.headers.get_content_type() != "application/json" or self.headers.get("Transfer-Encoding"):
                    raise ValueError()
                length = int(self.headers.get("Content-Length", "0"))
                if not 0 < length <= REQUEST_LIMIT:
                    raise ValueError()
                body = mapping(json.loads(self.rfile.read(length)))
                email, password = body.get("clientEmail"), body.get("password", "")
                if (not valid_email(email) or not isinstance(password, str)
                        or len(password.encode("utf-16-le")) // 2 > MAX_PASSWORD_LENGTH):
                    raise ValueError()
                if nodes and not valid_client_name(email):
                    self.json_response(HTTPStatus.BAD_REQUEST, {
                        "error": "Для синхронизации используйте имя из латиницы, цифр и символов . _ @ -."
                    })
                    return
            except (ValueError, OSError):
                self.json_response(HTTPStatus.BAD_REQUEST, {"error": "Некорректный запрос."})
                return
            self.send_bundle(lambda: subscriptions.build(email, password), email)

        def webapp_body(self):
            lengths = self.headers.get_all("Content-Length", [])
            if (len(lengths) != 1 or not re.fullmatch(r"[0-9]{1,5}", lengths[0])
                    or not 0 < int(lengths[0]) <= REQUEST_LIMIT
                    or self.headers.get_content_type() != "application/json" or self.headers.get("Transfer-Encoding")):
                raise ValueError()
            payload = json.loads(self.rfile.read(int(lengths[0])))
            if not isinstance(payload, dict):
                raise ValueError()
            return payload

        def webapp_api(self, route, routes):
            if route not in routes:
                self.json_response(HTTPStatus.NOT_FOUND, {"error": "Страница не найдена."})
                return
            if miniapp is None:
                self.json_response(HTTPStatus.SERVICE_UNAVAILABLE, {"error": "Mini App пока не настроено."})
                return
            try:
                headers = self.headers.get_all("X-Telegram-Init-Data", [])
                if len(headers) != 1:
                    raise WebAppError(HTTPStatus.UNAUTHORIZED, "Откройте Kyssnet через Telegram.")
                user, admin, email = miniapp.identity(headers[0])
                if route.startswith("admin/") and not admin:
                    raise WebAppError(HTTPStatus.FORBIDDEN, "Требуются права администратора.")
                if route == "bundle":
                    if not email:
                        raise WebAppError(HTTPStatus.FORBIDDEN, "Подписка недоступна.")
                    self.send_bundle(lambda: subscriptions.get(subscriptions.token(email)), "config")
                    return
                if route == "me":
                    result = miniapp.me(user, admin, email)
                elif route == "admin/state":
                    result = miniapp.admin_state()
                else:
                    payload = self.webapp_body()
                    result = (miniapp.request_access(user, email) if route == "request-access"
                              else miniapp.mutate(route.removeprefix("admin/"), payload))
                self.json_response(HTTPStatus.OK, result)
            except WebAppError as error:
                self.json_response(error.status, {"error": str(error)})
            except (ValueError, RecursionError):
                self.json_response(HTTPStatus.BAD_REQUEST, {"error": "Некорректный запрос."})
            except (OSError, sqlite3.Error):
                self.json_response(HTTPStatus.SERVICE_UNAVAILABLE, {"error": "Сервис временно недоступен."})

        def send_bundle(self, build, filename, **headers):
            try:
                bundle = build()
            except PanelError:
                self.panel_failure()
                return
            except BundleError as error:
                self.json_response(error.status, {"error": str(error)})
                return
            self.respond(HTTPStatus.OK, bundle, "application/octet-stream", Content_Disposition=attachment(filename),
                         **headers)

        def panel_failure(self):
            self.json_response(HTTPStatus.BAD_GATEWAY, {"error": "Не удалось получить данные из панели 3x-ui."})

    return Handler


def main():
    from telegram_webapp import MiniApp

    try:
        config = Config.from_env()
        nodes = load_remote_nodes(config.remote_nodes_file)
        settings = environment()
        panel = XuiPanel(config)
        access = AccessDB(settings.get("ACCESS_DB_PATH", DEFAULT_ACCESS_DB))
        subscriptions = BundleSubscriptions(config, panel, nodes, access=access)
        miniapp = MiniApp.from_settings(settings, subscriptions, panel, nodes)
    except (ValueError, OSError, sqlite3.Error):
        raise SystemExit("Check tools/.env and the configured remote nodes file.") from None
    stop = Event()
    handler = handler_for(config, panel, nodes, subscriptions=subscriptions, miniapp=miniapp)
    with ThreadingHTTPServer(("127.0.0.1", 8643), handler) as server:
        worker = Thread(target=background_sync, args=(stop, subscriptions), daemon=True)
        worker.start()
        print("Bundle builder listening on http://127.0.0.1:8643", flush=True)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass
        finally:
            stop.set()
            worker.join()
            subscriptions.executor.shutdown()


if __name__ == "__main__":
    sys.modules["xui_bundle_server"] = sys.modules[__name__]
    main()
