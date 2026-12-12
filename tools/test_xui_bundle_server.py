import base64
import gzip
import hashlib
import json
import threading
import unittest
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from tempfile import TemporaryDirectory
from urllib.error import HTTPError
from urllib.parse import parse_qs, unquote, urlsplit
from urllib.request import Request, urlopen

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from build_bundle import APP_KEY, ITERATIONS
from xui_bundle_server import Config, XuiPanel, client_list, handler_for, personal_links


EMAIL = "alice@example.test"
UUID = "00000000-0000-4000-8000-000000000001"


def inbound(protocol, port, remark, clients, stream):
    return {"enable": True, "port": port, "protocol": protocol, "remark": remark,
            "settings": json.dumps({"clients": clients, "version": 2}),
            "streamSettings": json.dumps(stream)}


VLESS = inbound("vless", 443, "🇫🇮 Хельсинки (основной)", [
    {"enable": True, "email": EMAIL, "id": UUID, "flow": "xtls-rprx-vision"},
    {"enable": False, "email": "disabled@example.test", "id": "disabled-id"},
], {
    "network": "tcp", "security": "reality",
    "realitySettings": {"privateKey": "synthetic-private-key", "serverNames": ["cover.example.com"],
                        "shortIds": ["00ab"], "settings": {"publicKey": "synthetic-public-key",
                                                           "fingerprint": "chrome", "spiderX": "/sample?value=1"}},
})
HYSTERIA = inbound("hysteria", 8443, "Hysteria sample", [
    {"enable": True, "email": EMAIL, "auth": "sample+/?:@ secret"},
], {
    "network": "hysteria", "security": "tls",
    "tlsSettings": {"serverName": "quic.example.com", "alpn": ["h3"]},
    "finalmask": {"udp": [{"type": "salamander", "settings": {"password": "sample obfs+"}}]},
})


@contextmanager
def running(handler):
    with ThreadingHTTPServer(("127.0.0.1", 0), handler) as server:
        thread = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.02})
        thread.start()
        try:
            yield f"http://127.0.0.1:{server.server_port}"
        finally:
            server.shutdown()
            thread.join()


def cleartext(bundle, password=""):
    header = bundle[:35]
    key = hashlib.pbkdf2_hmac("sha256", (password or APP_KEY).encode(), header[7:23], ITERATIONS)
    return gzip.decompress(AESGCM(key).decrypt(header[23:35], bundle[35:], header)).decode()


class BundleServerTest(unittest.TestCase):
    def test_vless_reality_exports_only_client_fields(self):
        uri, = personal_links([VLESS, VLESS, {**VLESS, "enable": False}], EMAIL, "vpn.example.com")
        parsed = urlsplit(uri)
        params = parse_qs(parsed.query)
        self.assertEqual((parsed.scheme, parsed.hostname, parsed.port, parsed.username),
                         ("vless", "vpn.example.com", 443, UUID))
        self.assertEqual(params, {
            "type": ["tcp"], "security": ["reality"], "pbk": ["synthetic-public-key"],
            "sni": ["cover.example.com"], "sid": ["00ab"], "fp": ["chrome"], "spx": ["/sample?value=1"],
            "flow": ["xtls-rprx-vision"], "encryption": ["none"],
        })
        self.assertEqual(unquote(parsed.fragment), VLESS["remark"])
        self.assertNotIn("synthetic-private-key", uri)
        self.assertFalse(personal_links([VLESS], "disabled@example.test", "vpn.example.com"))

    def test_hysteria_uses_client_auth_and_salamander_mask(self):
        uri, = personal_links([HYSTERIA], EMAIL, "[2001:db8::1]")
        parsed = urlsplit(uri)
        self.assertEqual((parsed.scheme, parsed.hostname, parsed.port), ("hysteria2", "2001:db8::1", 8443))
        self.assertEqual(unquote(parsed.username), "sample+/?:@ secret")
        self.assertEqual(parse_qs(parsed.query), {"security": ["tls"], "sni": ["quic.example.com"],
                                                  "alpn": ["h3"], "obfs": ["salamander"],
                                                  "obfs-password": ["sample obfs+"]})

    def test_other_share_formats_and_transports(self):
        client = {"email": EMAIL, "enable": True, "id": UUID, "password": "synthetic+/:@"}
        cases = [
            ("ws", {"path": "/test", "headers": {"Host": "cover.example.com"}}, "path", "/test"),
            ("grpc", {"serviceName": "sample service", "multiMode": True}, "serviceName", "sample service"),
            ("xhttp", {"path": "/sample", "mode": "stream-up"}, "mode", "stream-up"),
        ]
        for network, config, key, expected in cases:
            stream = {"network": network, "security": "tls", f"{network}Settings": config}
            uri, = personal_links([inbound("vless", 443, "", [client], stream)], EMAIL, "vpn.example.com")
            self.assertEqual(parse_qs(urlsplit(uri).query)[key], [expected])
        trojan = inbound("trojan", 443, "Sample", [client], {"security": "tls"})
        uri, = personal_links([trojan], EMAIL, "vpn.example.com")
        self.assertEqual(unquote(urlsplit(uri).username), client["password"])
        vmess = inbound("vmess", 443, "Sample", [client], {"security": "tls"})
        uri, = personal_links([vmess], EMAIL, "vpn.example.com")
        self.assertEqual(json.loads(base64.b64decode(uri.removeprefix("vmess://")))["id"], UUID)

    def test_api_auth_client_metadata_and_encrypted_download(self):
        class Panel:
            def inbounds(self):
                return [VLESS, HYSTERIA, VLESS, {**VLESS, "enable": False}]

        with TemporaryDirectory() as tmp:
            path = Path(tmp) / "extra.txt"
            path.write_text("# local config\ntt://synthetic#Extra\nhttps://example.com/sub\n", encoding="utf-8")
            config = Config("http://127.0.0.1", "sample", "sample", "vpn.example.com", path, b"test-admin-token")
            auth = {"Authorization": "Bearer test-admin-token"}
            with running(handler_for(config, Panel())) as api:
                with self.assertRaises(HTTPError) as denied:
                    urlopen(f"{api}/api/clients")
                self.assertEqual(denied.exception.code, 401)
                denied.exception.close()
                with urlopen(Request(f"{api}/api/clients", headers=auth)) as response:
                    listing = json.load(response)["clients"]
                    self.assertEqual(listing, client_list([VLESS, HYSTERIA]))
                    self.assertEqual(len(listing[0]["inbounds"]), 2)
                    self.assertNotIn(UUID, json.dumps(listing))
                    self.assertEqual(response.headers["Cache-Control"], "no-store")
                for password in ("", "Тест🔒"):
                    request = Request(f"{api}/api/build",
                                      data=json.dumps({"clientEmail": EMAIL, "password": password}).encode(),
                                      headers={**auth, "Content-Type": "application/json"})
                    with urlopen(request) as response:
                        bundle = response.read()
                        self.assertEqual(response.headers["Content-Type"], "application/octet-stream")
                        self.assertIn("alice@example.test.otvpn", response.headers["Content-Disposition"])
                    self.assertEqual(bundle[:7], b"OTVPN1" + bytes([bool(password)]))
                    self.assertEqual(cleartext(bundle, password).splitlines(),
                                     personal_links([VLESS, HYSTERIA], EMAIL, config.host)
                                     + ["tt://synthetic#Extra", "https://example.com/sub"])

    def test_panel_preserves_prefix_csrf_and_session_cookie(self):
        seen = []

        class PanelHandler(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def reply(self, body, cookie=None):
                self.send_response(200)
                if cookie:
                    self.send_header("Set-Cookie", cookie)
                self.end_headers()
                self.wfile.write(json.dumps(body).encode())

            def do_GET(handler):
                seen.append(handler.path)
                if handler.path == "/secret/csrf-token":
                    handler.reply({"success": True, "obj": "synthetic-csrf"}, "session=csrf; Path=/secret/")
                elif handler.path == "/secret/panel/api/inbounds/list":
                    handler.reply({"success": handler.headers.get("Cookie") == "session=auth", "obj": [VLESS]})
                else:
                    handler.send_error(404)

            def do_POST(handler):
                seen.append(handler.path)
                data = parse_qs(handler.rfile.read(int(handler.headers["Content-Length"])).decode())
                success = (data == {"username": ["test-admin"], "password": ["test-password"]}
                           and handler.headers.get("Cookie") == "session=csrf"
                           and handler.headers.get("X-CSRF-Token") == "synthetic-csrf")
                handler.reply({"success": success}, "session=auth; Path=/secret/")

        with running(PanelHandler) as base:
            config = Config(f"{base}/secret", "test-admin", "test-password", "vpn.example.com", None, b"token")
            panel = XuiPanel(config)
            self.assertEqual(panel.inbounds(), [VLESS])
            self.assertEqual(panel.inbounds(), [VLESS])
        self.assertEqual(seen, ["/secret/csrf-token", "/secret/login", "/secret/panel/api/inbounds/list",
                                "/secret/panel/api/inbounds/list"])


if __name__ == "__main__":
    unittest.main()
