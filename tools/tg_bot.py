#!/usr/bin/env python3
"""Deliver personal OneTap VPN subscriptions in a Telegram private chat."""

import asyncio
import hmac
import json
import logging
import os
import re
import sqlite3
from contextlib import closing
from dataclasses import dataclass
from pathlib import Path
from time import time
from urllib.parse import urlsplit
from urllib.request import ProxyHandler, Request, build_opener

from aiogram import Bot, Dispatcher, F, Router
from aiogram.enums import ChatType
from aiogram.exceptions import TelegramAPIError
from aiogram.filters import CommandStart
from aiogram.types import BufferedInputFile, CallbackQuery, InlineKeyboardButton, InlineKeyboardMarkup, LinkPreviewOptions, Message

from build_bundle import MAX_BYTES
from xui_bundle_server import HERE, NoRedirect, environment


ANDROID_RELEASE = "https://github.com/Pro-Restart/onetap-vpn/releases/latest"
REQUEST_TTL = 900
PAGE_SIZE = 8
CLIENTS_LIMIT = 4 * 1024 * 1024


class BotError(Exception):
    pass


def base_url(value, *, local_http=False):
    uri = urlsplit(value)
    if (uri.scheme != "https" and not (local_http and uri.scheme == "http" and uri.hostname in {"127.0.0.1", "::1"})):
        raise ValueError("An HTTPS base URL is required")
    if not uri.hostname or uri.username is not None or uri.query or uri.fragment or any(char.isspace() for char in value):
        raise ValueError("Invalid base URL")
    return value.rstrip("/")


@dataclass(frozen=True, repr=False)
class BotConfig:
    bot_token: str
    admin_ids: frozenset[int]
    admin_token: str
    api_base: str
    public_base: str
    database: Path

    @classmethod
    def from_env(cls):
        settings = environment()
        admins = frozenset(int(value) for value in re.split(r"[,\s]+", settings.get("TG_ADMIN_IDS", "").strip()) if value)
        bot_token = settings.get("TG_BOT_TOKEN", "")
        admin_token = settings.get("ADMIN_TOKEN", "")
        if not admins or not all(0 < value < 2**52 for value in admins) or not bot_token or not admin_token:
            raise ValueError("Missing or invalid bot settings")
        return cls(bot_token, admins, admin_token,
                   base_url(settings.get("BUILDER_API_URL", "http://127.0.0.1:8643"), local_http=True),
                   base_url(settings.get("PUBLIC_SUB_BASE_URL", "")),
                   HERE / settings.get("TG_BINDINGS_DB", "tg_bindings.sqlite3"))


@dataclass(frozen=True, repr=False)
class Client:
    email: str
    token: str
    telegram_ids: frozenset[int] = frozenset()


class BuilderApi:
    def __init__(self, config: BotConfig):
        self.config = config
        self.opener = build_opener(ProxyHandler({}), NoRedirect())

    def request(self, endpoint, limit, body=None):
        headers = {"Authorization": f"Bearer {self.config.admin_token}"}
        if body is not None:
            headers["Content-Type"] = "application/json"
        request = Request(self.config.api_base + endpoint, body, headers)
        try:
            with self.opener.open(request, timeout=70) as response:
                data = response.read(limit + 1)
            if len(data) > limit:
                raise BotError()
            return data
        except (OSError, ValueError):
            raise BotError() from None

    def clients(self):
        try:
            rows = json.loads(self.request("/api/bot/clients", CLIENTS_LIMIT))["clients"]
            return [
                Client(row["email"], row["subscriptionToken"], frozenset(row["telegramIds"]))
                for row in rows
                if isinstance(row["email"], str) and re.fullmatch(r"[a-f0-9]{64}", row["subscriptionToken"])
                and isinstance(row["telegramIds"], list)
                and all(type(value) is int and 0 < value < 2**52 for value in row["telegramIds"])
            ]
        except (ValueError, KeyError, TypeError):
            raise BotError() from None

    def bundle(self, client):
        data = self.request("/api/build", MAX_BYTES, json.dumps({"clientEmail": client.email}).encode("utf-8"))
        if not data.startswith(b"OTVPN1\0"):
            raise BotError()
        return data


class Bindings:
    def __init__(self, path):
        self.path = path
        with closing(sqlite3.connect(path)) as db, db:
            db.execute("CREATE TABLE IF NOT EXISTS bindings (telegram_id INTEGER PRIMARY KEY, email TEXT NOT NULL UNIQUE)")

    def all(self):
        with closing(sqlite3.connect(self.path)) as db:
            return dict(db.execute("SELECT telegram_id, email FROM bindings"))

    def bind(self, telegram_id, email):
        with closing(sqlite3.connect(self.path)) as db, db:
            return db.execute("INSERT OR IGNORE INTO bindings VALUES (?, ?)", (telegram_id, email)).rowcount == 1


class Access:
    def __init__(self, config, api, bindings, *, clock=time):
        self.config = config
        self.api = api
        self.bindings = bindings
        self.clock = clock

    @staticmethod
    def resolve(user, clients, local):
        panel = [client for client in clients if user in client.telegram_ids]
        if panel:
            return panel[0] if len(panel) == 1 and panel[0].telegram_ids == {user} else None
        return next((client for client in clients if not client.telegram_ids and client.email == local.get(user)), None)

    def client(self, user):
        return self.resolve(user, self.api.clients(), self.bindings.all())

    def free_clients(self, user, clients, local):
        if user in local or any(user in client.telegram_ids for client in clients):
            return []
        taken = set(local.values())
        return [client for client in clients if not client.telegram_ids and client.email not in taken]

    def choices(self, user):
        return self.free_clients(user, self.api.clients(), self.bindings.all())

    def approval(self, user, email, expires):
        payload = f"telegram-bind:{user}:{expires}:{email}".encode("utf-8")
        return hmac.digest(self.config.admin_token.encode(), payload, "sha256").hex()[:24]

    def approve(self, admin, user, expires, signature):
        if admin not in self.config.admin_ids or not 0 < expires - int(self.clock()) <= REQUEST_TTL:
            return False
        for client in self.choices(user):
            if hmac.compare_digest(self.approval(user, client.email, expires), signature):
                return self.bindings.bind(user, client.email)
        return False

    def link(self, client):
        return f"{self.config.public_base}/sub/{client.token}.otvpn"


def keyboard(*rows):
    return InlineKeyboardMarkup(inline_keyboard=[list(row) for row in rows])


def menu():
    return keyboard(
        [InlineKeyboardButton(text="🔗 Ссылка подписки", callback_data="subscription")],
        [InlineKeyboardButton(text="📦 Скачать файл .otvpn", callback_data="bundle")],
        [InlineKeyboardButton(text="📲 Скачать приложение (Android)", url=ANDROID_RELEASE)],
    )


def approval_menu(access, user, expires, clients, page):
    rows = []
    start = page * PAGE_SIZE
    for client in clients[start:start + PAGE_SIZE]:
        signature = access.approval(user, client.email, expires)
        rows.append([InlineKeyboardButton(text=client.email[:64], callback_data=f"bind:{user}:{expires}:{signature}")])
    nav = []
    if page > 0:
        nav.append(InlineKeyboardButton(text="‹ Назад", callback_data=f"page:{user}:{expires}:{page - 1}"))
    if start + PAGE_SIZE < len(clients):
        nav.append(InlineKeyboardButton(text="Далее ›", callback_data=f"page:{user}:{expires}:{page + 1}"))
    if nav:
        rows.append(nav)
    return keyboard(*rows) if rows else None


def bot_router(access):
    router = Router()
    notified = {}

    @router.message(CommandStart(), F.chat.type == ChatType.PRIVATE, F.from_user)
    async def start(message: Message, bot: Bot):
        user = message.from_user.id
        try:
            client = await asyncio.to_thread(access.client, user)
            if client is not None:
                await message.answer("Выберите, как получить подписку.", reply_markup=menu())
                return
            now = int(access.clock())
            for key, expiry in list(notified.items()):
                if expiry <= now:
                    notified.pop(key)
            if user not in notified:
                expires = now + REQUEST_TTL
                notified[user] = expires
                choices = await asyncio.to_thread(access.choices, user)
                markup = approval_menu(access, user, expires, choices, 0)
                for admin in access.config.admin_ids:
                    try:
                        await bot.send_message(admin, f"Запрос на привязку Telegram ID {user}. Выберите свободного клиента."
                                               if markup else f"Запрос на привязку Telegram ID {user}. Свободных клиентов нет.",
                                               reply_markup=markup, protect_content=True)
                    except TelegramAPIError:
                        continue
            await message.answer("Аккаунт ещё не привязан. После подтверждения администратора здесь появится меню подписки.")
        except (BotError, sqlite3.Error):
            notified.pop(user, None)
            await message.answer("Не удалось проверить доступ. Попробуйте позже.")

    @router.callback_query(F.data.in_({"subscription", "bundle"}))
    async def deliver(query: CallbackQuery):
        message = query.message
        if not isinstance(message, Message) or message.chat.type != ChatType.PRIVATE or message.chat.id != query.from_user.id:
            await query.answer()
            return
        await query.answer()
        try:
            client = await asyncio.to_thread(access.client, query.from_user.id)
            if client is None:
                await message.answer("Аккаунт не привязан. Нажмите /start.")
            elif query.data == "subscription":
                await message.answer(access.link(client) + "\nСкопируйте ссылку.\nВ OneTap VPN нажмите «Вставить».",
                                     link_preview_options=LinkPreviewOptions(is_disabled=True))
            else:
                bundle = await asyncio.to_thread(access.api.bundle, client)
                await message.answer_document(BufferedInputFile(bundle, filename="config.otvpn"))
        except (BotError, sqlite3.Error):
            await message.answer("Не удалось получить подписку. Попробуйте позже.")

    @router.callback_query(F.data.regexp(r"^(bind|page):[1-9][0-9]{0,15}:[0-9]{1,12}:[0-9a-f]{1,24}$"))
    async def approve(query: CallbackQuery, bot: Bot):
        message = query.message
        admin = query.from_user.id
        if (admin not in access.config.admin_ids or not isinstance(message, Message) or
                message.chat.type != ChatType.PRIVATE or message.chat.id != admin):
            await query.answer("Действие доступно администратору.", show_alert=True)
            return
        action, user, expires, value = query.data.split(":")
        user, expires = int(user), int(expires)
        if not 0 < user < 2**52 or not 0 < expires - int(access.clock()) <= REQUEST_TTL:
            await query.answer("Запрос устарел.", show_alert=True)
            return
        await query.answer()
        try:
            if action == "page":
                if value.isascii() and value.isdecimal():
                    choices = await asyncio.to_thread(access.choices, user)
                    page = min(int(value), max(0, (len(choices) - 1) // PAGE_SIZE))
                    await message.edit_reply_markup(reply_markup=approval_menu(access, user, expires, choices, page))
                return
            if not await asyncio.to_thread(access.approve, admin, user, expires, value):
                await message.answer("Привязка недоступна. Клиент мог быть уже занят.")
                return
            try:
                await bot.send_message(user, "Аккаунт привязан. Выберите, как получить подписку.", reply_markup=menu())
            except TelegramAPIError:
                pass
            await message.edit_text(f"Telegram ID {user} привязан.")
        except (BotError, sqlite3.Error):
            await message.answer("Не удалось обработать запрос. Попробуйте позже.")

    @router.errors()
    async def handle_error(_event):
        # Telegram and builder exceptions may include private URLs or request data.
        return True

    return router


async def run():
    os.umask(0o077)
    logging.getLogger("aiogram").setLevel(logging.CRITICAL)
    config = BotConfig.from_env()
    bot = Bot(config.bot_token)
    dispatcher = Dispatcher()
    dispatcher.include_router(bot_router(Access(config, BuilderApi(config), Bindings(config.database))))
    await dispatcher.start_polling(bot, allowed_updates=["message", "callback_query"], tasks_concurrency_limit=16)


if __name__ == "__main__":
    try:
        asyncio.run(run())
    except (ValueError, OSError, sqlite3.Error, TelegramAPIError):
        raise SystemExit("Check the bot configuration, state directory and Telegram connection.") from None
