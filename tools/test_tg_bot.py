import asyncio
import contextlib
import io
import json
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch
from urllib.error import HTTPError
from urllib.request import urlopen
from uuid import uuid4

from access_db import AccessDB, username
from admin_cli import AdminOperations, IncompleteRevoke, main as admin_cli
from remote_nodes import NodeError, NodeSync
from test_xui_bundle_server import EMAIL, UUID, cleartext, inbound, running
from aiogram import Bot, Dispatcher
from aiogram.client.session.base import BaseSession
from aiogram.types import Update

from tg_bot import BotConfig, BuilderApi, bot_router, contact_url, menu, miniapp_info
from telegram_webapp import MAX_AGE, verify_init_data
from test_xui_bundle_server import signed_init_data
from trusttunnel_credentials import rename_credentials
from xui_bundle_server import BundleError, BundleSubscriptions, Config, client_list, handler_for, personal_links, subscription_token


class Panel:
    def __init__(self):
        self.rows = [{**inbound("vless", 443, "Example", [
            {"enable": True, "email": EMAIL, "id": UUID},
        ], {}), "id": 1}, {**inbound("hysteria2", 8443, "UDP", [
            {"enable": True, "email": EMAIL, "auth": "sample-auth"},
        ], {}), "id": 2}]
        self.changes = []

    def provision_client(self, email, inbounds, *, existing=False):
        if existing:
            self.changes.append("attach")
        else:
            self.changes.append("add")
        for row in inbounds:
            settings = json.loads(row["settings"])
            settings["clients"].append({"enable": True, "email": email, "id": str(uuid4()), "auth": str(uuid4())})
            row["settings"] = json.dumps(settings)

    def delete_client(self, email):
        self.changes.append("delete")
        for row in self.rows:
            settings = json.loads(row["settings"])
            settings["clients"] = [item for item in settings["clients"] if item["email"] != email]
            row["settings"] = json.dumps(settings)

    def inbounds(self):
        return self.rows

    def write_client(self, endpoint, payload):
        self.changes.append(endpoint)
        from urllib.parse import unquote
        for row in self.rows:
            settings = json.loads(row["settings"])
            if endpoint == "add":
                if row["id"] in payload["inboundIds"]:
                    settings["clients"].append(payload["client"])
            else:
                for client in settings["clients"]:
                    if client["email"] == unquote(endpoint.split("/", 1)[1]):
                        client.update(payload)
            row["settings"] = json.dumps(settings)


class TelegramBotTest(unittest.TestCase):
    def test_miniapp_url_is_versioned_by_html_modification_time(self):
        with patch("tg_bot.os.path.getmtime", side_effect=[1734030000.9, 1734030001.1]) as mtime:
            self.assertIsNone(miniapp_info(""))
            self.assertEqual(miniapp_info("https://example.com/keygen/").url,
                             "https://example.com/keygen/webapp/?v=1734030000")
            self.assertTrue(miniapp_info("https://example.com/keygen").url.endswith("?v=1734030001"))
        self.assertEqual(mtime.call_count, 2)
        self.assertEqual(mtime.call_args.args[0].name, "miniapp.html")

    def setUp(self):
        state = tempfile.TemporaryDirectory()
        self.addCleanup(state.cleanup)
        self.path = Path(state.name) / "access.db"
        self.db = AccessDB(self.path)
        self.config = BotConfig("synthetic", frozenset({101}), "synthetic-token", "http://127.0.0.1:8643",
                                "https://vpn.example.com/api_v3/keygen", self.path)

    def test_username_grant_and_admin_claim_are_anchored_to_the_first_telegram_id(self):
        self.assertEqual(username("@ALIce"), "alice")
        for invalid in ("@wrong name", "@x\nx", "", "@@alice"):
            with self.assertRaises(ValueError):
                username(invalid)
        self.db.add_admin("@Admin")
        self.db.grant("@Alice", EMAIL)
        self.assertEqual(self.db.authenticate(101, "ADMIN"), (True, None))
        self.assertEqual(self.db.authenticate(202, "ALICE"), (False, EMAIL))
        reopened = AccessDB(self.path)
        self.assertEqual(reopened.authenticate(999, "alice"), (False, None))
        self.assertEqual(reopened.authenticate(999, "admin"), (False, None))
        self.assertEqual(reopened.authenticate(202, "new_username"), (False, EMAIL))
        AdminOperations(self.db, Panel()).revoke("@Alice")
        self.assertEqual(reopened.authenticate(202, "alice"), (False, None))
        self.assertTrue(self.db.blocked(EMAIL))
        self.db.remove_admin("@Admin")
        self.assertEqual(reopened.authenticate(101, "ADMIN"), (False, None))

    def test_cli_commands_and_interactive_menu(self):
        panel = Panel()
        panel.rows.extend([
            {**panel.rows[0], "id": 3, "enable": False},
            {**panel.rows[0], "id": 4, "excludeFromSub": True},
            {**panel.rows[0], "id": 5, "remark": "Second VLESS"},
        ])
        operations = AdminOperations(self.db, panel)
        with patch("admin_cli.environment", return_value={"ACCESS_DB_PATH": str(self.path)}), \
                patch("admin_cli.AdminOperations.from_env", return_value=operations), contextlib.redirect_stdout(io.StringIO()) as output:
            self.assertEqual(admin_cli(["admin-add", "@OWNER"]), 0)
            self.assertEqual(admin_cli(["grant", "@NewUser"]), 0)
            self.assertEqual(panel.changes, ["add"])
            self.assertEqual([row["id"] for row in panel.rows
                              if any(c["email"] == "newuser" for c in json.loads(row["settings"])["clients"])], [1, 2, 5])
            with patch("builtins.input", side_effect=["5", "0"]):
                self.assertEqual(admin_cli([]), 0)
            self.assertIn("@newuser", output.getvalue())
            self.assertEqual(admin_cli(["rename", "newuser", "new-client"]), 0)
            self.assertEqual(self.db.user("newuser")["xui_client_email"], "new-client")
            self.assertEqual(admin_cli(["revoke", "@newuser"]), 0)
            self.assertEqual(admin_cli(["admin-remove", "@owner"]), 0)
        self.assertIsNone(self.db.user("newuser"))
        self.assertEqual(panel.changes, ["add", "update/newuser", "delete"])
        self.assertFalse(self.db.admins())

    def test_global_rename_resumes_after_partial_failure_and_invalidates_cached_old_token(self):
        panel = Panel()
        self.db.grant("alice", EMAIL)
        calls = []
        fail = [True]

        def rename(kind, old, new, password, *, check_only=False):
            calls.append((kind, old, new, check_only))
            if kind == "freeturn" and not check_only and fail[0]:
                raise NodeError("Synthetic outage")

        nodes = [SimpleNamespace(kind=kind, rename=lambda *args, kind=kind, **kwargs: rename(kind, *args, **kwargs),
                                 synchronize=lambda *_: NodeSync("tt://synthetic"))
                 for kind in ("freeturn", "trusttunnel")]
        cfg = Config("http://127.0.0.1", "sample", "sample", "vpn.example.com", None, b"synthetic-token")
        subscriptions = BundleSubscriptions(cfg, panel, access=self.db)
        self.addCleanup(subscriptions.executor.shutdown)
        operations = AdminOperations(self.db, panel, nodes)
        new = "alice-new"
        with running(handler_for(cfg, panel, subscriptions=subscriptions)) as api:
            old_url = f"{api}/sub/{subscription_token(cfg.token, EMAIL)}.otvpn"
            with urlopen(old_url) as response:
                self.assertTrue(response.read().startswith(b"OTVPN1"))
            with self.assertRaises(NodeError):
                operations.rename(EMAIL, new)
            self.assertEqual(self.db.rename_target(EMAIL)["new"], new)
            self.assertTrue(self.db.blocked(new))
            with self.assertRaises(HTTPError) as denied:
                urlopen(old_url)
            self.assertEqual(denied.exception.code, 404)
            denied.exception.close()
            fail[0] = False
            operations.rename(EMAIL, new)
            self.assertEqual(panel.changes, ["update/alice%40example.test"])
            self.assertTrue(self.db.blocked(EMAIL))
            self.assertEqual(self.db.authenticate(202, "alice"), (False, new))
            self.assertEqual(len(personal_links(panel.rows, new, cfg.host)), 2)
            config = BotConfig("synthetic", frozenset(), "synthetic-token", api, api, self.path)
            client = BuilderApi(config).clients()[0]
            self.assertEqual(client.email, new)
            with urlopen(f"{api}/sub/{client.token}.otvpn") as response:
                self.assertEqual(cleartext(response.read()).splitlines(), personal_links(panel.rows, new, cfg.host))
        for kind in ("freeturn", "trusttunnel"):
            self.assertIn((kind, EMAIL, new, True), calls)
            self.assertIn((kind, EMAIL, new, False), calls)

    def test_trusttunnel_rename_keeps_passwords_and_rejects_an_existing_target(self):
        old = '[[client]]\nusername = "alice"\npassword = "synthetic"\n'
        new = rename_credentials(old, "alice", "bob")
        self.assertEqual(new, old.replace("alice", "bob"))
        self.assertEqual(rename_credentials(new, "alice", "bob"), new)
        with self.assertRaises(ValueError):
            rename_credentials(old + new, "alice", "bob")

    def test_revoke_continues_after_node_failure_retries_and_rotates_bearer_token(self):
        panel = Panel()
        calls = []
        fail = [True]

        def remove(kind, email):
            calls.append((kind, email))
            if kind == "freeturn" and fail[0]:
                raise NodeError("Synthetic")

        nodes = [SimpleNamespace(kind=kind, remove=lambda email, kind=kind: remove(kind, email),
                                 synchronize=lambda *_: NodeSync("tt://synthetic"))
                 for kind in ("freeturn", "trusttunnel")]
        operations = AdminOperations(self.db, panel, nodes)
        config = Config("http://127.0.0.1", "sample", "sample", "vpn.example.com", None, b"synthetic-token")
        subscriptions = BundleSubscriptions(config, panel, access=self.db)
        self.addCleanup(subscriptions.executor.shutdown)
        operations.grant("alice")
        self.assertEqual(self.db.authenticate(202, "alice"), (False, "alice"))
        old_profiles = personal_links(panel.rows, "alice", config.host)
        old_token = subscriptions.token("alice")
        self.assertTrue(subscriptions.get(old_token).startswith(b"OTVPN1"))
        with self.assertRaisesRegex(IncompleteRevoke, "FreeTurn"):
            operations.revoke("alice")
        self.assertEqual(calls, [("freeturn", "alice"), ("trusttunnel", "alice")])
        self.assertIsNone(self.db.user("alice"))
        self.assertTrue(self.db.blocked("alice"))
        self.assertNotIn("alice", {item["email"] for item in client_list(panel.rows)})
        with self.assertRaises(ValueError):
            operations.grant("alice")
        fail[0] = False
        operations.revoke("alice")
        self.assertIsNone(self.db.user("alice"))
        operations.grant("alice")
        self.assertIsNone(self.db.user("alice")["tg_user_id"])
        self.assertTrue(self.db.user("alice")["has_access"])
        self.assertNotEqual(old_profiles, personal_links(panel.rows, "alice", config.host))
        new_token = subscriptions.token("alice")
        self.assertNotEqual(old_token, new_token)
        with self.assertRaises(BundleError):
            subscriptions.get(old_token)
        self.assertTrue(subscriptions.get(new_token).startswith(b"OTVPN1"))

    def test_cli_loads_dotenv_from_config_dir_without_overriding_environment(self):
        env = self.path.parent / ".env"
        file_db = self.path.parent / "file.db"
        env.write_text(f"ACCESS_DB_PATH={file_db.as_posix()}\n", encoding="utf-8")
        with patch("xui_bundle_server.environment_path", return_value=env), \
                patch.dict("os.environ", {}, clear=True), contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(admin_cli(["admin-add", "@FromFile"]), 0)
            with patch.dict("os.environ", {"ACCESS_DB_PATH": str(self.path)}):
                self.assertEqual(admin_cli(["admin-add", "@FromEnv"]), 0)
        self.assertEqual([row["tg_username"] for row in AccessDB(file_db).admins()], ["fromfile"])
        self.assertEqual([row["tg_username"] for row in self.db.admins()], ["fromenv"])

    def test_denied_menu_has_contact_and_request_actions_and_request_is_single_use(self):
        self.db.add_admin("@Developer")
        denied = menu(False, False, contact_url(self.config, self.db)).inline_keyboard
        self.assertEqual(denied[0][0].url, "https://t.me/developer")
        self.assertEqual(denied[1][0].callback_data, "request")
        self.assertEqual(menu(True, True).inline_keyboard[-1][0].callback_data, "admin")
        self.assertTrue(self.db.add_request(202, "@Alice", "synthetic", 100, 200))
        self.assertFalse(self.db.add_request(202, "@Alice", "another", 100, 200))
        self.assertEqual(self.db.take_request("synthetic", 101)["tg_username"], "alice")
        self.assertIsNone(self.db.take_request("synthetic", 101))

    def test_init_data_hmac_authenticates_user_and_rejects_tampering_and_expiration(self):
        token = "123456:synthetic-token"
        now = 1760000000
        valid = signed_init_data(token, 202, "Alice", now - MAX_AGE)
        user = verify_init_data(valid, token, now=now)
        self.assertEqual((user.id, user.username), (202, "alice"))
        for data in (
            valid.replace("Alice", "Mallory"), valid + "&auth_date=1", valid + "&hash=" + "0" * 64,
            valid.rsplit("hash=", 1)[0] + "hash=" + "0" * 64,
            signed_init_data(token, 202, "Alice", now - MAX_AGE - 1),
            signed_init_data(token, 202, "Alice", now + 1),
            signed_init_data("123456:wrong-token", 202, "Alice", now),
        ):
            with self.assertRaises(ValueError):
                verify_init_data(data, token, now=now)

    def test_denied_start_sends_contact_markup_in_a_private_chat(self):
        self.db.add_admin("developer")
        db, config = self.db, self.config

        class Capture(BaseSession):
            calls = []

            async def close(self):
                pass

            async def make_request(self, bot, method, timeout=None):
                self.calls.append(method)
                return True

            async def stream_content(self, *args, **kwargs):
                if False:
                    yield b""

        async def dispatch():
            capture = Capture()
            dispatcher = Dispatcher()
            api = SimpleNamespace(clients=lambda: [SimpleNamespace(email=EMAIL, token="a" * 64)])
            dispatcher.include_router(bot_router(config, api, db, SimpleNamespace()))
            bot = Bot("123456:synthetic", session=capture)
            message = {"message_id": 1, "date": 1, "chat": {"id": 202, "type": "private"},
                       "from": {"id": 202, "is_bot": False, "first_name": "Synthetic", "username": "Unknown"},
                       "text": "/start"}
            await dispatcher.feed_update(bot, Update.model_validate({"update_id": 1, "message": message}))
            self.assertEqual(len(capture.calls), 1)
            buttons = capture.calls[0].reply_markup.inline_keyboard
            self.assertEqual(buttons[0][0].web_app, miniapp_info(config.public_base))
            self.assertEqual(buttons[1][0].url, "https://t.me/developer")
            db.grant("Unknown", EMAIL)
            await dispatcher.feed_update(bot, Update.model_validate({"update_id": 2, "message": message}))
            buttons = capture.calls[-1].reply_markup.inline_keyboard
            from urllib.parse import parse_qs, urlsplit
            direct = buttons[0][0]
            self.assertEqual(direct.text, "🚀 Открыть в Kyssnet")
            self.assertIsNone(direct.web_app)
            self.assertEqual(urlsplit(direct.url).path, urlsplit(config.public_base).path + "/open.html")
            self.assertEqual(parse_qs(urlsplit(direct.url).query),
                             {"url": [f"{config.public_base}/sub/{'a' * 64}.otvpn"]})
            self.assertEqual(buttons[1][0].web_app, miniapp_info(config.public_base))

        asyncio.run(dispatch())
