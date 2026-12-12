import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from urllib.request import urlopen

from test_xui_bundle_server import EMAIL, HYSTERIA, UUID, cleartext, inbound, running
from tg_bot import Access, Bindings, BotConfig, BuilderApi, Client, approval_menu, bot_router, menu
from xui_bundle_server import Config, handler_for, personal_links


class TelegramBotTest(unittest.TestCase):
    def setUp(self):
        state = tempfile.TemporaryDirectory()
        self.addCleanup(state.cleanup)
        self.config = BotConfig("synthetic", frozenset({101}), "synthetic-token", "http://127.0.0.1:8643",
                                "https://vpn.example.com/api_v3/keygen", Path(state.name) / "bindings.sqlite3")
        self.bindings = Bindings(self.config.database)

    def test_only_admin_can_claim_free_client_and_binding_survives_restart(self):
        free = Client(EMAIL, "1" * 64)
        assigned = Client("used@example.test", "2" * 64, frozenset({202}))
        rows = [assigned, free]
        api = SimpleNamespace(clients=lambda: rows)
        access = Access(self.config, api, self.bindings, clock=lambda: 100)
        self.assertIsNone(access.client(303))
        self.assertEqual(access.client(202), assigned)
        self.assertEqual(access.choices(303), [free])
        self.assertEqual(access.choices(202), [])
        markup = approval_menu(access, 303, 150, [free], 0)
        _, user, expires, signature = markup.inline_keyboard[0][0].callback_data.split(":")
        self.assertLessEqual(len(markup.inline_keyboard[0][0].callback_data.encode()), 64)
        self.assertEqual((user, expires), ("303", "150"))
        self.assertFalse(access.approve(999, 303, 150, signature))
        self.assertFalse(access.approve(101, 304, 150, signature))
        self.assertFalse(access.approve(101, 303, 99, access.approval(303, EMAIL, 99)))
        self.assertTrue(access.approve(101, 303, 150, signature))
        reopened = Access(self.config, api, Bindings(self.config.database))
        self.assertEqual(reopened.client(303), free)
        self.assertEqual(reopened.choices(304), [])
        self.assertFalse(self.bindings.bind(304, EMAIL))
        self.assertFalse(self.bindings.bind(303, assigned.email))
        rows[1] = Client(EMAIL, free.token, frozenset({404}))
        self.assertIsNone(reopened.client(303))
        self.assertEqual(reopened.client(404), rows[1])
        rows.append(Client("conflicting@example.test", "3" * 64, frozenset({404})))
        self.assertIsNone(reopened.client(404))

    def test_link_and_document_are_personal_and_use_the_live_builder_contract(self):
        tagged = inbound("vless", 443, "Example", [
            {"enable": True, "email": EMAIL, "id": UUID, "tgId": "202"},
            {"enable": True, "email": "other@example.test", "id": "00000000-0000-4000-8000-000000000002"},
        ], {})
        inbounds = [tagged, HYSTERIA]
        server = Config("http://127.0.0.1", "sample", "sample", "vpn.example.com", None, b"synthetic-token")
        with running(handler_for(server, SimpleNamespace(inbounds=lambda: inbounds))) as url:
            config = BotConfig("synthetic", self.config.admin_ids, self.config.admin_token, url, url, self.config.database)
            api = BuilderApi(config)
            access = Access(config, api, self.bindings)
            self.assertIsNone(access.client(303))
            client = access.client(202)
            self.assertEqual(client.email, EMAIL)
            document = api.bundle(client)
            with urlopen(access.link(client)) as response:
                subscribed = response.read()
            self.assertEqual(subscribed, document)
            self.assertEqual(cleartext(document).splitlines(), personal_links(inbounds, EMAIL, server.host))
            self.assertNotIn("other@example.test", access.link(client))
            self.assertNotIn(config.admin_token, access.link(client))
            inbounds.clear()
            self.assertIsNone(access.client(202))

    def test_menu_contains_two_personal_actions_and_android_release_link(self):
        markup = menu()
        self.assertEqual([row[0].callback_data for row in markup.inline_keyboard], ["subscription", "bundle", None])
        self.assertTrue(markup.inline_keyboard[-1][0].url.endswith("/releases/latest"))
        router = bot_router(Access(self.config, SimpleNamespace(), self.bindings))
        self.assertEqual(len(router.message.handlers), 1)
        self.assertEqual(len(router.callback_query.handlers), 2)
