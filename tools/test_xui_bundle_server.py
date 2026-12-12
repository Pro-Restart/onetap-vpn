import base64
import gzip
import hashlib
import hmac
import json
import threading
import tomllib
import unittest
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest.mock import patch
from urllib.error import HTTPError
from urllib.parse import parse_qs, unquote, urlencode, urlsplit
from urllib.request import Request, urlopen

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from access_db import AccessDB
from build_bundle import APP_KEY, ITERATIONS
from remote_nodes import (
    NodeError, NodeSync, RemoteNode, describe_freeturn_link, freeturn_name, load_remote_nodes, parse_freeturn_reply,
)
from trusttunnel_credentials import remove_credentials, update_credentials, valid_client_name
from xui_bundle_server import (
    BundleSubscriptions, Config, PanelError, PanelRouteMissing, XuiPanel, active_accounts, client_list, handler_for,
    personal_links, subscription_token,
)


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


def signed_init_data(token, user_id, name, auth_date):
    fields = {"user": json.dumps({"id": user_id, "username": name}, separators=(",", ":")),
              "auth_date": str(auth_date), "query_id": "synthetic",
              "signature": "synthetic-ed25519-field"}
    secret = hmac.new(b"WebAppData", token.encode(), hashlib.sha256).digest()
    payload = "\n".join(f"{key}={fields[key]}" for key in sorted(fields))
    return urlencode({**fields, "hash": hmac.new(secret, payload.encode(), hashlib.sha256).hexdigest()})


class BundleServerTest(unittest.TestCase):
    def test_miniapp_routes_require_signed_identity_and_enforce_admin_actions_and_access(self):
        from time import time
        from telegram_webapp import MiniApp

        config = Config("http://127.0.0.1", "sample", "sample", "vpn.example.com", None, b"synthetic-token")
        bot_token = "123456:synthetic"
        panel = SimpleNamespace(inbounds=lambda: [VLESS])
        notices = []
        mutations = []
        with TemporaryDirectory() as temp:
            db = AccessDB(Path(temp) / "access.db")
            db.add_admin("owner")
            subscriptions = BundleSubscriptions(config, panel, access=db)
            self.addCleanup(subscriptions.executor.shutdown)
            operations = SimpleNamespace(
                grant=lambda name, email: (mutations.append(("grant", name, email)), db.grant(name, email)),
                revoke=lambda name: (mutations.append(("revoke", name)), db.finish_revoke(name, db.begin_revoke(name), True)),
                rename=lambda old, new: mutations.append(("rename", old, new)),
            )
            webapp = MiniApp(db, subscriptions, operations, bot_token=bot_token,
                             public_base="https://vpn.example.com/api_v3/keygen", developer="owner",
                             notify=lambda *args: notices.append(args) or True)
            with running(handler_for(config, panel, subscriptions=subscriptions, miniapp=webapp)) as api:
                root = api + "/webapp/api/"
                now = int(time())
                owner = signed_init_data(bot_token, 101, "Owner", now)
                user = signed_init_data(bot_token, 202, "Alice", now)

                def call(path, signed=None, body=None):
                    headers = {"X-Telegram-Init-Data": signed} if signed else {}
                    if body is not None:
                        headers["Content-Type"] = "application/json"
                    return urlopen(Request(root + path, headers=headers,
                                           data=json.dumps(body).encode() if body is not None else None))

                def refused(code, path, signed=None, body=None):
                    with self.assertRaises(HTTPError) as error:
                        call(path, signed, body)
                    with error.exception as response:
                        self.assertEqual(response.code, code)

                for suffix in ("", "/", "/?v=1734030000"):
                    with urlopen(api + "/webapp" + suffix) as page:
                        data = page.read()
                        self.assertEqual(page.headers.get_all("Cache-Control"),
                                         ["no-store, no-cache, must-revalidate, max-age=0"])
                        self.assertEqual(page.headers["Pragma"], "no-cache")
                        self.assertIn(b"telegram-web-app.js", data)
                        self.assertNotIn(bot_token.encode(), data)
                        self.assertNotIn(b"__SCRIPT_NONCE__", data)
                        self.assertIn("frame-ancestors https://web.telegram.org", page.headers["Content-Security-Policy"])
                refused(401, "me")
                refused(401, "me", user.replace("Alice", "Owner"))
                refused(401, "me", signed_init_data(bot_token, 202, "Alice", now - 86401))
                with call("me", owner) as response:
                    self.assertTrue(json.load(response)["isAdmin"])
                with call("me", user) as response:
                    me = json.load(response)
                    self.assertEqual(response.headers["Cache-Control"], "no-store")
                    self.assertFalse(me["hasAccess"])
                    self.assertIsNone(me["subscriptionUrl"])
                    self.assertEqual(me["contactUrl"], "https://t.me/owner")
                self.assertIsNone(db.user("alice"))
                refused(403, "bundle", user)
                refused(403, "admin/state", user)
                for route in ("grant", "revoke", "rename"):
                    refused(403, "admin/" + route, user, {})
                with call("request-access", user, {}) as response:
                    self.assertEqual(json.load(response)["status"], "sent")
                with call("request-access", user, {}) as response:
                    self.assertEqual(json.load(response)["status"], "pending")
                self.assertEqual(len(notices), 1)
                self.assertEqual(notices[0][:2], (101, "alice"))
                with call("admin/state", owner) as response:
                    before = json.load(response)
                    self.assertEqual(before["freeClients"], [EMAIL])
                    self.assertEqual(before["panel"], "available")
                with call("admin/grant", owner, {"username":"@Alice", "clientEmail":EMAIL}) as response:
                    self.assertEqual(json.load(response)["status"], "ok")
                with call("me", user) as response:
                    me = json.load(response)
                    self.assertTrue(me["hasAccess"])
                    self.assertEqual(me["clientEmail"], EMAIL)
                    self.assertTrue(me["subscriptionUrl"].startswith("https://vpn.example.com/api_v3/keygen/sub/"))
                    self.assertTrue(me["androidUrl"].endswith("/releases/latest"))
                with call("bundle", user) as response:
                    self.assertTrue(response.read().startswith(b"OTVPN1"))
                    self.assertIn("config.otvpn", response.headers["Content-Disposition"])
                    self.assertIsNone(response.headers.get("Access-Control-Allow-Origin"))
                public_path = urlsplit(me["subscriptionUrl"]).path.rsplit("/sub/", 1)[1]
                with urlopen(api + "/sub/" + public_path) as response:
                    self.assertEqual(response.headers["Access-Control-Allow-Origin"], "https://web.telegram.org")
                    self.assertTrue(response.read().startswith(b"OTVPN1"))
                with call("admin/rename", owner, {"oldClientName":EMAIL, "newClientName":"new"}) as response:
                    self.assertEqual(json.load(response)["status"], "ok")
                with call("admin/revoke", owner, {"username":"alice"}) as response:
                    self.assertEqual(json.load(response)["status"], "ok")
                with call("me", user) as response:
                    self.assertFalse(json.load(response)["hasAccess"])
                self.assertIsNone(db.user("alice"))
                refused(403, "bundle", user)
                refused(404, "admin/reset", owner, {})
                self.assertEqual(mutations, [("grant", "alice", EMAIL), ("rename", EMAIL, "new"), ("revoke", "alice")])

    def test_miniapp_node_state_records_last_synchronization_without_exposing_credentials(self):
        config = Config("http://127.0.0.1", "sample", "sample", "vpn.example.com", None, b"synthetic-token")
        node = SimpleNamespace(name="Synthetic node", kind="trusttunnel", synchronize=lambda *_: NodeSync("tt://synthetic"))
        subscriptions = BundleSubscriptions(config, SimpleNamespace(inbounds=lambda: [VLESS]), [node])
        self.addCleanup(subscriptions.executor.shutdown)
        self.assertEqual(subscriptions.node_status()[0]["status"], "unknown")
        subscriptions.build(EMAIL, "")
        status = subscriptions.node_status()[0]
        self.assertEqual(set(status), {"name", "kind", "status", "checkedAt"})
        self.assertEqual(status["status"], "ok")
        self.assertGreater(status["checkedAt"], 0)

    def test_legacy_provision_uses_every_requested_inbound_and_protocol_flow(self):
        config = Config("http://127.0.0.1", "sample", "sample", "vpn.example.com", None, b"synthetic-token")
        panel = XuiPanel(config)
        rows = [{**VLESS, "id": 7}, {**HYSTERIA, "id": 8},
                {**VLESS, "id": 9, "disableFlow": True}]
        with patch.object(panel, "write_client", side_effect=PanelRouteMissing), patch.object(panel, "write_panel") as write:
            panel.provision_client(EMAIL, rows)
        self.assertEqual([call.args[0] for call in write.call_args_list], ["/panel/api/inbounds/addClient"] * 3)
        payloads = [call.args[1] for call in write.call_args_list]
        self.assertEqual([item["id"] for item in payloads], [7, 8, 9])
        clients = [json.loads(item["settings"])["clients"][0] for item in payloads]
        self.assertEqual([client["flow"] for client in clients], ["xtls-rprx-vision", "", ""])
        self.assertEqual(len({client["id"] for client in clients}), 3)
        self.assertEqual(len({client["subId"] for client in clients}), 1)

    def test_legacy_panel_delete_uses_protocol_identifiers_and_continues_after_failure(self):
        panel = XuiPanel(Config("http://127.0.0.1", "sample", "sample", "vpn.example.com", None, b"synthetic-token"))
        trojan = {**inbound("trojan", 443, "", [{"email": EMAIL, "password": "sample+/secret"}], {}), "id": 8,
                  "enable": False, "excludeFromSub": True}
        rows = [{**VLESS, "id": 7}, trojan]
        with patch.object(panel, "write_client", side_effect=PanelRouteMissing), \
                patch.object(panel, "inbounds", return_value=rows), \
                patch.object(panel, "write_panel", side_effect=[PanelError(), {}]) as write:
            with self.assertRaises(PanelError):
                panel.delete_client(EMAIL)
        self.assertEqual([call.args[0] for call in write.call_args_list], [
            f"/panel/api/inbounds/7/delClient/{UUID}",
            "/panel/api/inbounds/8/delClient/sample%2B%2Fsecret",
        ])

    def test_modern_panel_delete_uses_email_api_and_checks_for_remaining_inbounds(self):
        panel = XuiPanel(Config("http://127.0.0.1", "sample", "sample", "vpn.example.com", None, b"synthetic-token"))
        with patch.object(panel, "write_client", return_value={"success": True}) as write, \
                patch.object(panel, "inbounds", return_value=[]):
            panel.delete_client(EMAIL)
        write.assert_called_once_with("del/alice%40example.test", {})
        with patch.object(panel, "write_client", return_value={"obj": {"nodePending": True}}):
            with self.assertRaises(PanelError):
                panel.delete_client(EMAIL)

    def test_trusttunnel_removal_preserves_other_tables_and_is_idempotent(self):
        before = ('title = "test"\n[[client]]\nusername = "alice"\npassword = "synthetic"\n'
                  '[[client]]\nusername = "bob"\npassword = "second"\n[other]\nkey = true\n')
        after = remove_credentials(before, "alice")
        self.assertEqual(tomllib.loads(after), {"title": "test", "client": [
            {"username": "bob", "password": "second"}], "other": {"key": True}})
        self.assertEqual(remove_credentials(after, "alice"), after)
        self.assertNotIn("client", tomllib.loads(remove_credentials(after, "bob")))

    def test_freeturn_removes_alias_and_accepts_not_found(self):
        node = RemoteNode(name="turn", host="turn.example.com", port=22, user="root", identity=Path("synthetic"),
                          known_hosts=None, timeout=20, kind="freeturn", options={"binaryPath": "freeturn"})
        replies = [SimpleNamespace(stdout=b'{"proto":3,"result":"ok"}', returncode=0),
                   SimpleNamespace(stdout=b'{"proto":3,"result":"err","code":"not_found"}', returncode=1)]
        with patch.object(node, "ssh", side_effect=replies) as ssh:
            node.remove(EMAIL)
            node.remove(EMAIL)
        self.assertEqual([call.args[0] for call in ssh.call_args_list],
                         [["freeturn", "client-remove", f"--name={freeturn_name(EMAIL)}"]] * 2)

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
            panel = Panel()
            with running(handler_for(config, panel)) as api:
                with self.assertRaises(HTTPError) as denied:
                    urlopen(f"{api}/api/clients")
                self.assertEqual(denied.exception.code, 401)
                denied.exception.close()
                with urlopen(Request(f"{api}/api/clients", headers=auth)) as response:
                    listing = json.load(response)["clients"]
                    token = listing[0].pop("subscriptionToken")
                    self.assertEqual(token, subscription_token(config.token, EMAIL))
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
                with patch.object(panel, "inbounds", side_effect=AssertionError("Cached request called the panel")):
                    with urlopen(f"{api}/sub/{token}.otvpn", timeout=0.5) as response:
                        public_bundle = response.read()
                self.assertEqual(public_bundle[:7], b"OTVPN1\0")
                self.assertEqual(cleartext(public_bundle), cleartext(bundle, password))

    def test_personal_subscription_token_and_live_encrypted_download(self):
        self.assertEqual(subscription_token(bytes([0x0B]) * 20, "Hi There"),
                         "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7")
        key = b"test-admin-token"
        token = subscription_token(key, EMAIL)
        self.assertNotEqual(token, subscription_token(b"rotated-admin-token", EMAIL))
        self.assertNotEqual(token, subscription_token(key, "bob@example.test"))
        inbounds = [VLESS]
        panel = SimpleNamespace(inbounds=lambda: inbounds[:])
        config = Config("http://127.0.0.1", "sample", "sample", "vpn.example.com", None, key)
        subscriptions = BundleSubscriptions(config, panel)
        self.addCleanup(subscriptions.executor.shutdown)
        with running(handler_for(config, panel, subscriptions=subscriptions)) as api:
            url = f"{api}/sub/{token}.otvpn"
            for entries in ([VLESS], [HYSTERIA, VLESS]):
                inbounds[:] = entries
                subscriptions.warm(threading.Event())
                with urlopen(url) as response:
                    self.assertEqual(response.headers["Cache-Control"], "no-store")
                    self.assertEqual(response.headers["Content-Type"], "application/octet-stream")
                    self.assertNotIn(EMAIL, response.headers["Content-Disposition"])
                    bundle = response.read()
                self.assertEqual(bundle[:7], b"OTVPN1\0")
                self.assertEqual(cleartext(bundle).splitlines(), personal_links(entries, EMAIL, config.host))
            for invalid in ("0" * 64, "invalid", subscription_token(key, "disabled@example.test")):
                with self.assertRaises(HTTPError) as denied:
                    urlopen(f"{api}/sub/{invalid}.otvpn")
                with denied.exception as response:
                    self.assertEqual(response.code, 404)
            inbounds.clear()
            subscriptions.refresh_clients()
            with self.assertRaises(HTTPError) as revoked:
                urlopen(url)
            with revoked.exception as response:
                self.assertEqual(response.code, 404)

    def test_subscription_cache_coalesces_cold_requests_and_serves_stale_while_refreshing(self):
        key = b"test-admin-token"
        token = subscription_token(key, EMAIL)
        config = Config("http://127.0.0.1", "sample", "sample", "vpn.example.com", None, key,
                        subscription_cache_ttl_sec=10)
        now = [1]
        panel = SimpleNamespace(inbounds=lambda: [VLESS])
        started = threading.Event()
        release_node = threading.Event()
        node_calls = []

        def synchronize(_, selected):
            self.assertEqual(selected, EMAIL)
            node_calls.append(selected)
            started.set()
            if not release_node.wait(3):
                raise NodeError("Test node must be released")
            return NodeSync(f"tt://synthetic-{len(node_calls)}")

        node = SimpleNamespace(kind="trusttunnel", synchronize=synchronize)
        subscriptions = BundleSubscriptions(config, panel, [node], clock=lambda: now[0])
        self.addCleanup(subscriptions.executor.shutdown)
        with running(handler_for(config, panel, subscriptions=subscriptions)) as api:
            url = f"{api}/sub/{token}.otvpn"

            def fetch(timeout=3):
                with urlopen(url, timeout=timeout) as response:
                    return response.read()

            with ThreadPoolExecutor(max_workers=2) as requests:
                first = requests.submit(fetch)
                self.assertTrue(started.wait(1))
                second = requests.submit(fetch)
                release_node.set()
                bundle = first.result()
                self.assertEqual(second.result(), bundle)
                self.assertEqual(node_calls, [EMAIL])
            with patch.object(panel, "inbounds", side_effect=AssertionError("Hot GET called the panel")):
                self.assertEqual(fetch(timeout=0.5), bundle)
                self.assertEqual(node_calls, [EMAIL])

            now[0] += 11
            release_node.clear()
            started.clear()
            try:
                self.assertEqual(fetch(timeout=0.5), bundle)
                self.assertTrue(started.wait(1))
                self.assertEqual(fetch(timeout=0.5), bundle)
                pending = subscriptions.active[token].pending
                self.assertEqual(node_calls, [EMAIL, EMAIL])
            finally:
                release_node.set()
            refreshed = pending.result(timeout=3)
            self.assertEqual(fetch(timeout=0.5), refreshed)
            self.assertIn("tt://synthetic-2", cleartext(refreshed).splitlines())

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

    def test_parse_freeturn_rpc_and_provision_only_after_not_found(self):
        found = b'{"proto":3,"result":"ok","data":{"nested":[{"uri":"freeturn://synthetic"}]}}'
        created = b'{"proto":3,"result":"ok","data":{"link":"freeturn://created"}}'
        missing = b'{"result":"err","code":"not_found"}'
        self.assertEqual(parse_freeturn_reply(found), ("ok", "freeturn://synthetic"))
        self.assertEqual(parse_freeturn_reply(missing), ("not_found", None))
        with self.assertRaises(NodeError):
            parse_freeturn_reply(b'{"proto":2,"result":"ok","data":{"link":"freeturn://old"}}')
        with self.assertRaises(NodeError):
            parse_freeturn_reply(b'{"proto":3,"result":"ok","logs":["freeturn://ignored"]}')
        node = RemoteNode(name="example", host="example.test", port=22, user="root", identity=Path("synthetic-key"),
                          known_hosts=None, timeout=20, kind="freeturn", options={"binaryPath": "freeturn"})
        with patch.object(node, "ssh", side_effect=[
            SimpleNamespace(returncode=1, stdout=missing),
            SimpleNamespace(returncode=0, stdout=created),
            SimpleNamespace(returncode=0, stdout=found),
        ]) as ssh:
            result = node.synchronize({EMAIL: "synthetic-password", "bob": None}, EMAIL)
        alias = freeturn_name(EMAIL)
        self.assertEqual(result.link, "freeturn://created")
        self.assertEqual(result.failures, 0)
        self.assertEqual([call.args[0] for call in ssh.call_args_list], [
            ["freeturn", "client-conf", f"--name={alias}"],
            ["freeturn", "client-add", f"--name={alias}"],
            ["freeturn", "client-conf", "--name=bob"],
        ])

    def test_client_names_and_freeturn_aliases(self):
        self.assertTrue(valid_client_name("Alice-test_1@example.test"))
        self.assertEqual(freeturn_name("Alice-test_1"), "Alice-test_1")
        self.assertRegex(freeturn_name(EMAIL), r"^xui-[0-9a-f]{28}$")
        self.assertNotEqual(freeturn_name(EMAIL), freeturn_name("alice@example.com"))
        for invalid in ("", "user;other", "x\ny", "a b", "../alice", "ф", "alice${TOKEN}"):
            self.assertFalse(valid_client_name(invalid))
            with self.assertRaises(ValueError):
                freeturn_name(invalid)

    def test_freeturn_location_and_direct_flag_in_exported_payload(self):
        source = {"v": 1, "provider": "vk", "name": "old name", "peer": "node.example.test:443"}
        original = "freeturn://" + base64.urlsafe_b64encode(json.dumps(source).encode()).decode().rstrip("=")

        def decode(uri):
            payload = uri.removeprefix("freeturn://")
            self.assertNotIn("=", payload)
            return json.loads(base64.urlsafe_b64decode(payload + "=" * (-len(payload) % 4)))

        france = describe_freeturn_link(original, "🇫🇷 Франция", True)
        self.assertEqual(decode(france), {**source, "name": "🇫🇷 Франция"})
        finland = describe_freeturn_link(original + "#outdated", "🇫🇮 Финляндия", False)
        self.assertEqual(decode(finland), {**source, "name": "🇫🇮 Финляндия", "direct": False})
        self.assertEqual(describe_freeturn_link(original, None, True), original)

    def test_3x_ui_inbounds_export_by_sub_sort_index_then_id_and_skip_excluded(self):
        rows = [
            {**VLESS, "id": 2, "sortOrder": 0, "sort": "1", "remark": "Fourth"},
            {**HYSTERIA, "id": 13, "sortOrder": 2, "remark": "Third"},
            {**VLESS, "id": 20, "subSortIndex": "5", "sortOrder": 1, "sort": 1, "remark": "First"},
            {**HYSTERIA, "id": "12", "sort": 2, "remark": "Second"},
            {**VLESS, "id": 1, "remark": "Fifth"},
            {**VLESS, "id": 4, "subSortIndex": -10, "excludeFromSub": True, "remark": "Excluded"},
        ]
        expected = ["Fifth", "Fourth", "Second", "Third", "First"]
        links = personal_links(rows, EMAIL, "vpn.example.com")
        self.assertEqual([urlsplit(uri).fragment for uri in links], expected)
        listed, = client_list(rows)
        self.assertEqual([entry["remark"] for entry in listed["inbounds"]], expected)

    def test_bot_client_metadata_requires_auth_and_only_exposes_telegram_ids_to_bot_route(self):
        tagged = inbound("vless", 443, "Example", [
            {"enable": True, "email": EMAIL, "id": UUID, "tgId": "1234567890"},
            {"enable": False, "email": EMAIL, "id": UUID, "tgId": "9999"},
            {"enable": True, "email": "bob", "id": UUID, "tgId": "0"},
        ], {})
        excluded = {**inbound("vless", 443, "Excluded", [
            {"enable": True, "email": "excluded", "id": UUID, "tgId": 4321},
        ], {}), "excludeFromSub": True}
        config = Config("http://127.0.0.1", "sample", "sample", "vpn.example.com", None, b"test-admin-token")
        auth = {"Authorization": "Bearer test-admin-token"}
        with running(handler_for(config, SimpleNamespace(inbounds=lambda: [tagged, excluded]))) as api:
            with self.assertRaises(HTTPError) as denied:
                urlopen(f"{api}/api/bot/clients")
            with denied.exception as response:
                self.assertEqual(response.code, 401)
            with urlopen(Request(f"{api}/api/clients", headers=auth)) as response:
                self.assertNotIn("telegramIds", json.load(response)["clients"][0])
            with urlopen(Request(f"{api}/api/bot/clients", headers=auth)) as response:
                self.assertEqual(json.load(response)["clients"], [
                    {"email": EMAIL, "telegramIds": [1234567890], "subscriptionToken": subscription_token(config.token, EMAIL)},
                    {"email": "bob", "telegramIds": [], "subscriptionToken": subscription_token(config.token, "bob")},
                ])

    def test_trusttunnel_toml_append_preserves_existing_credentials(self):
        original = '# preserved\n[[client]]\nusername = "bob"\npassword = "original"\n'
        password = 'synthetic "quote" \\ slash\nПароль🔒\x7f'
        updated, users, skipped = update_credentials(original, {
            "bob": "replacement", EMAIL: password, "no-password": None,
        })
        self.assertTrue(updated.startswith(original))
        self.assertEqual(users, {"bob", EMAIL})
        self.assertEqual(skipped, 1)
        self.assertEqual(tomllib.loads(updated)["client"], [
            {"username": "bob", "password": "original"}, {"username": EMAIL, "password": password},
        ])
        self.assertEqual(update_credentials(updated, {EMAIL: "ignored"})[0], updated)
        with self.assertRaises(ValueError):
            update_credentials(original, {"bad\nname": password})
        with self.assertRaises(ValueError):
            update_credentials("[[bad", {EMAIL: password})

    def test_parallel_build_synchronizes_all_active_clients_on_each_node(self):
        barrier = threading.Barrier(4, timeout=3)
        another = inbound("hysteria2", 8443, "other", [
            {"enable": True, "email": "bob", "auth": "bob-only"},
        ], {"security": "tls"})
        inbounds = [VLESS, HYSTERIA, another]
        accounts = active_accounts(inbounds)
        self.assertEqual(accounts, {EMAIL: "sample+/?:@ secret", "bob": "bob-only"})

        class Panel:
            def inbounds(self):
                return inbounds

        class Node:
            def __init__(self, kind, link):
                self.kind = kind
                self.link = link

            def synchronize(self, users, selected):
                self_test.assertEqual(users, accounts)
                self_test.assertEqual(selected, EMAIL)
                barrier.wait()
                return NodeSync(self.link)

        def local(*_):
            barrier.wait()
            return ["vless://synthetic"]

        def extra(_):
            barrier.wait()
            return ["tt://shared", "vless://synthetic"]

        self_test = self
        config = Config("http://127.0.0.1", "sample", "sample", "vpn.example.com", None, b"test-admin-token")
        with patch("xui_bundle_server.personal_links", local), patch("xui_bundle_server.read_extra_links", extra):
            nodes = [Node("trusttunnel", "tt://personal"), Node("freeturn", "freeturn://personal")]
            with running(handler_for(config, Panel(), nodes)) as api:
                request = Request(f"{api}/api/build", data=json.dumps({"clientEmail": EMAIL}).encode(),
                                  headers={"Authorization": "Bearer test-admin-token", "Content-Type": "application/json"})
                with urlopen(request) as response:
                    self.assertEqual(cleartext(response.read()).splitlines(),
                                     ["freeturn://personal", "tt://personal", "vless://synthetic", "tt://shared"])

    def test_node_configuration_and_safe_ssh_arguments(self):
        nodes = [
            {"name": "turn", "type": "freeturn", "host": "turn.example.com", "identityFile": "keys/id_ed25519",
             "knownHostsFile": "keys/known_hosts"},
            {"name": "trust", "type": "trusttunnel", "host": "trust.example.com", "identityFile": "keys/id_ed25519",
             "publicAddress": "[2001:db8::1]:443", "reloadCommand": ["systemctl", "restart", "trusttunnel"]},
            {"enabled": False},
        ]
        with TemporaryDirectory() as tmp:
            path = Path(tmp) / "nodes.json"
            path.write_text(json.dumps(nodes), encoding="utf-8")
            turn, trust = load_remote_nodes(path)
            self.assertEqual(trust.options["settingsPath"], "/opt/trusttunnel/vpn.toml")
            self.assertEqual(trust.options["publicAddress"], "[2001:db8::1]:443")
            with patch("remote_nodes.subprocess.run", return_value=SimpleNamespace(returncode=0, stdout=b"")) as run:
                turn.ssh(["freeturn", "client-conf", "--name=bob"])
            command = run.call_args.args[0]
            self.assertIn("StrictHostKeyChecking=yes", command)
            self.assertEqual(command[-2:], ["turn.example.com", "freeturn client-conf --name=bob"])
            self.assertEqual(run.call_args.kwargs["input"], b"")
            nodes[0]["host"] = "-oProxyCommand=unsafe"
            path.write_text(json.dumps(nodes), encoding="utf-8")
            with self.assertRaises(ValueError):
                load_remote_nodes(path)


if __name__ == "__main__":
    unittest.main()
