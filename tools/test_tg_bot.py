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

from access_db import AccessDB, username
from admin_cli import AdminOperations, main as admin_cli
from remote_nodes import NodeError, NodeSync
from test_xui_bundle_server import EMAIL, UUID, cleartext, inbound, running
from aiogram import Bot, Dispatcher
from aiogram.client.session.base import BaseSession
from aiogram.types import Update

from tg_bot import BotConfig, BuilderApi, bot_router, contact_url, menu
from trusttunnel_credentials import rename_credentials
from xui_bundle_server import BundleSubscriptions, Config, handler_for, personal_links, subscription_token


class Panel:
    def __init__(self):
        self.rows = [{**inbound("vless", 443, "Example", [
            {"enable": True, "email": EMAIL, "id": UUID},
        ], {}), "id": 1}, {**inbound("hysteria2", 8443, "UDP", [
            {"enable": True, "email": EMAIL, "auth": "sample-auth"},
        ], {}), "id": 2}]
        self.changes = []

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
        self.db.revoke("@Alice")
        self.assertEqual(reopened.authenticate(202, "alice"), (False, None))
        self.assertTrue(self.db.blocked(EMAIL))
        self.db.remove_admin("@Admin")
        self.assertEqual(reopened.authenticate(101, "ADMIN"), (False, None))

    def test_cli_commands_and_interactive_menu(self):
        panel = Panel()
        operations = AdminOperations(self.db, panel, inbound_ids=(1, 2))
        with patch("admin_cli.environment", return_value={"ACCESS_DB_PATH": str(self.path)}), \
                patch("admin_cli.AdminOperations.from_env", return_value=operations), contextlib.redirect_stdout(io.StringIO()) as output:
            self.assertEqual(admin_cli(["admin-add", "@OWNER"]), 0)
            self.assertEqual(admin_cli(["grant", "@NewUser"]), 0)
            self.assertEqual(panel.changes, ["add"])
            self.assertEqual(len([uri for uri in personal_links(panel.rows, "newuser", "vpn.example.com")]), 2)
            with patch("builtins.input", side_effect=["5", "0"]):
                self.assertEqual(admin_cli([]), 0)
            self.assertIn("@newuser", output.getvalue())
            self.assertEqual(admin_cli(["rename", "newuser", "new-client"]), 0)
            self.assertEqual(self.db.user("newuser")["xui_client_email"], "new-client")
            self.assertEqual(admin_cli(["revoke", "@newuser"]), 0)
            self.assertEqual(admin_cli(["admin-remove", "@owner"]), 0)
        self.assertFalse(self.db.user("newuser")["has_access"])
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
            dispatcher.include_router(bot_router(config, SimpleNamespace(), db, SimpleNamespace()))
            bot = Bot("123456:synthetic", session=capture)
            message = {"message_id": 1, "date": 1, "chat": {"id": 202, "type": "private"},
                       "from": {"id": 202, "is_bot": False, "first_name": "Synthetic", "username": "Unknown"},
                       "text": "/start"}
            await dispatcher.feed_update(bot, Update.model_validate({"update_id": 1, "message": message}))
            self.assertEqual(len(capture.calls), 1)
            self.assertEqual(capture.calls[0].reply_markup.inline_keyboard[0][0].url, "https://t.me/developer")

        asyncio.run(dispatch())
