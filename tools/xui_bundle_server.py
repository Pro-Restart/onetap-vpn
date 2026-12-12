#!/usr/bin/env python3
"""Serve the OneTap VPN bundle builder and a token-protected 3x-ui integration."""

import base64
import hmac
import ipaddress
import json
import os
import re
import ssl
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from http import HTTPStatus
from http.cookiejar import CookieJar
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from threading import Event, Lock, Thread
from time import monotonic
from urllib.error import HTTPError, URLError
from urllib.parse import quote, urlencode, urlsplit
from urllib.request import (
    HTTPCookieProcessor,
    HTTPRedirectHandler,
    HTTPSHandler,
    ProxyHandler,
    Request,
    build_opener,
)

from build_bundle import MAX_BYTES, MAX_PASSWORD_LENGTH, build_bundle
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


class PanelError(Exception):
    pass


@dataclass(frozen=True, repr=False)
class Config:
    base_url: str
    username: str
    password: str
    host: str
    extra_links: Path | None
    token: bytes
    remote_nodes_file: Path | None = None

    @classmethod
    def from_env(cls, path=HERE / ".env"):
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
        return cls(base, required("XUI_USERNAME"), required("XUI_PASSWORD"),
                   public_host(required("XUI_PUBLIC_HOST")), path.parent / extra if extra else None, token.encode("ascii"),
                   path.parent / remote if remote else None)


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

    def request(self, path, data=None, csrf=None):
        headers = {
            "Accept": "application/json",
            "X-Requested-With": "XMLHttpRequest",
        }
        if csrf:
            headers["X-CSRF-Token"] = csrf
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
            except (URLError, OSError, ValueError):
                raise PanelError() from None


def mapping(value):
    return value if isinstance(value, dict) else {}


def object_field(value):
    return mapping(json.loads(value) if isinstance(value, str) and value else value)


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

    return -number(inbound.get("sortOrder") or inbound.get("sort")), number(inbound.get("id"))


def enabled_clients(inbounds):
    rows = (inbound for inbound in inbounds if isinstance(inbound, dict))
    for inbound in sorted(rows, key=inbound_order):
        if inbound.get("enable") is not True:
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


def background_sync(stop, panel, nodes):
    while not stop.is_set():
        started = monotonic()
        try:
            accounts = active_accounts(panel.inbounds())
            with ThreadPoolExecutor(max_workers=min(8, len(nodes))) as executor:
                results = list(executor.map(lambda node: synchronize_node(node, accounts), nodes))
            failures = sum(result.failures for result in results)
            if failures:
                print(f"Remote synchronization could not complete {failures} account operations.", flush=True)
        except PanelError:
            print("Remote synchronization could not reach the 3x-ui panel.", flush=True)
        stop.wait(max(0, SYNC_INTERVAL - (monotonic() - started)))


def collect_bundle_links(config, inbounds, email, nodes):
    if not any(client["email"] == email for _, _, client in enabled_clients(inbounds)):
        return [], []
    accounts = active_accounts(inbounds) if nodes else {}
    with ThreadPoolExecutor(max_workers=min(8, len(nodes) + 2)) as executor:
        local = executor.submit(personal_links, inbounds, email, config.host)
        extra = executor.submit(read_extra_links, config.extra_links)
        ordered_nodes = sorted(nodes, key=lambda node: node.kind != "freeturn")
        remote = [executor.submit(synchronize_node, node, accounts, email) for node in ordered_nodes]
        links = []
        for request in remote:
            result = request.result()
            if result.link is None:
                raise NodeError("Incomplete personal bundle")
            links.append(result.link)
        return links + local.result(), extra.result()


def attachment(email):
    stem = re.sub(r'[<>:"/\\|?*]', "_", email).strip(". ") or "client"
    fallback = re.sub(r"[^a-zA-Z0-9@._-]", "_", stem)
    return f"attachment; filename=\"{fallback}.otvpn\"; filename*=UTF-8''{quote(stem + '.otvpn', safe='')}"


def subscription_token(admin_token, email):
    return hmac.digest(admin_token, email.encode("utf-8"), "sha256").hex()


def handler_for(config, panel, nodes=()):
    page = (HERE / "bundle-builder.html").read_bytes()

    class Handler(BaseHTTPRequestHandler):
        def setup(self):
            self.request.settimeout(PANEL_TIMEOUT)
            super().setup()

        def log_message(self, *_):
            pass

        def respond(self, status, body, content_type, **headers):
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.send_header("Referrer-Policy", "no-referrer")
            self.send_header("Content-Security-Policy", "frame-ancestors 'none'")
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
            elif self.path == "/api/clients":
                if self.authorized():
                    try:
                        clients = client_list(panel.inbounds())
                    except PanelError:
                        self.panel_failure()
                    else:
                        for client in clients:
                            client["subscriptionToken"] = subscription_token(config.token, client["email"])
                        self.json_response(HTTPStatus.OK, {"clients": clients})
            elif subscription:
                try:
                    inbounds = panel.inbounds()
                except PanelError:
                    self.panel_failure()
                    return
                email = None
                for client in client_list(inbounds):
                    if hmac.compare_digest(subscription[1], subscription_token(config.token, client["email"])):
                        email = client["email"]
                if email is None:
                    self.json_response(HTTPStatus.NOT_FOUND, {"error": "Подписка не найдена."})
                    return
                self.send_bundle(inbounds, email, "", "config")
            else:
                self.json_response(HTTPStatus.NOT_FOUND, {"error": "Страница не найдена."})

        def do_POST(self):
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
            try:
                inbounds = panel.inbounds()
            except PanelError:
                self.panel_failure()
                return
            self.send_bundle(inbounds, email, password, email)

        def send_bundle(self, inbounds, email, password, filename):
            try:
                links, extra = collect_bundle_links(config, inbounds, email, nodes)
            except NodeError:
                self.json_response(HTTPStatus.BAD_GATEWAY, {
                    "error": "Не удалось получить персональные профили со всех узлов. Повторите попытку."
                })
                return
            except (ValueError, OSError):
                self.json_response(HTTPStatus.UNPROCESSABLE_ENTITY, {"error": "Проверьте конфигурацию генератора."})
                return
            if not links:
                self.json_response(HTTPStatus.NOT_FOUND, {"error": "У пользователя нет доступных профилей для экспорта."})
                return
            try:
                bundle = make_bundle(links, extra, password)
            except (ValueError, OSError):
                self.json_response(HTTPStatus.UNPROCESSABLE_ENTITY, {"error": "Не удалось создать бандл. Проверьте конфигурацию генератора."})
                return
            self.respond(HTTPStatus.OK, bundle, "application/octet-stream", Content_Disposition=attachment(filename))

        def panel_failure(self):
            self.json_response(HTTPStatus.BAD_GATEWAY, {"error": "Не удалось получить данные из панели 3x-ui."})

    return Handler


def main():
    try:
        config = Config.from_env()
        nodes = load_remote_nodes(config.remote_nodes_file)
    except (ValueError, OSError):
        raise SystemExit("Check tools/.env and the configured remote nodes file.") from None
    panel = XuiPanel(config)
    stop = Event()
    with ThreadingHTTPServer(("127.0.0.1", 8643), handler_for(config, panel, nodes)) as server:
        if nodes:
            Thread(target=background_sync, args=(stop, panel, nodes), daemon=True).start()
        print("Bundle builder listening on http://127.0.0.1:8643", flush=True)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass
        finally:
            stop.set()


if __name__ == "__main__":
    main()
