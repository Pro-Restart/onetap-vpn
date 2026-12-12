#!/usr/bin/env python3
"""Deliver personal Kyssnet subscriptions in a Telegram private chat."""

import asyncio
import json
import logging
import os
import re
import sqlite3
from dataclasses import dataclass
from pathlib import Path
from time import time
from urllib.parse import quote, urlsplit
from urllib.request import ProxyHandler, Request, build_opener
from uuid import uuid4

from aiogram import Bot, Dispatcher, F, Router
from aiogram.enums import ChatType
from aiogram.exceptions import TelegramAPIError
from aiogram.filters import CommandStart
from aiogram.types import (
    BufferedInputFile, CallbackQuery, InlineKeyboardButton, InlineKeyboardMarkup, LinkPreviewOptions, MenuButtonWebApp,
    Message, WebAppInfo,
)

from build_bundle import MAX_BYTES
from access_db import AccessDB, DEFAULT_ACCESS_DB, username
from admin_cli import AdminOperations, IncompleteRevoke, format_users
from remote_nodes import NodeError
from xui_bundle_server import PanelError
from xui_bundle_server import HERE, NoRedirect, environment


ANDROID_RELEASE = "https://github.com/Pro-Restart/onetap-vpn/releases/latest"
REQUEST_TTL = 900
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
    developer: str | None = None

    @classmethod
    def from_env(cls):
        settings = environment()
        admins = frozenset(int(value) for value in re.split(r"[,\s]+", settings.get("TG_ADMIN_IDS", "").strip()) if value)
        bot_token = settings.get("TG_BOT_TOKEN", "")
        admin_token = settings.get("ADMIN_TOKEN", "")
        if not all(0 < value < 2**52 for value in admins) or not bot_token or not admin_token:
            raise ValueError("Missing or invalid bot settings")
        return cls(bot_token, admins, admin_token,
                   base_url(settings.get("BUILDER_API_URL", "http://127.0.0.1:8643"), local_http=True),
                   base_url(settings["PUBLIC_SUB_BASE_URL"]) if settings.get("PUBLIC_SUB_BASE_URL") else "",
                   Path(settings.get("ACCESS_DB_PATH", DEFAULT_ACCESS_DB)),
                   username(settings["TG_DEVELOPER_USERNAME"]) if settings.get("TG_DEVELOPER_USERNAME") else None)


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


def keyboard(*rows):
    return InlineKeyboardMarkup(inline_keyboard=[[button] for button in rows])


def action(label, data):
    return InlineKeyboardButton(text=label, callback_data=data)


def miniapp_info(public_base):
    if not public_base:
        return None
    version = int(os.path.getmtime(HERE / "miniapp.html"))
    return WebAppInfo(url=f"{public_base.rstrip('/')}/webapp/?v={version}")


def menu(admin, has_access, contact=None, webapp=None, *, public_base="", sub_url=None):
    rows = []
    if has_access and public_base and sub_url:
        rows.append(InlineKeyboardButton(text="🚀 Открыть в Kyssnet",
                                         url=f"{public_base}/open.html?url={quote(sub_url, safe='')}"))
    if webapp:
        rows.append(InlineKeyboardButton(text="Открыть Mini App", web_app=webapp))
    if has_access:
        rows.extend((
            action("🔗 Моя подписка (.otvpn)", "subscription"),
            action("📦 Скачать файл .otvpn", "bundle"),
            InlineKeyboardButton(text="📲 Скачать приложение (Android)", url=ANDROID_RELEASE),
        ))
    else:
        if contact:
            rows.append(InlineKeyboardButton(text="✉️ Написать разработчику", url=contact))
        rows.append(action("📨 Запросить доступ", "request"))
    if admin:
        rows.append(action("👑 Админ-панель", "admin"))
    return keyboard(*rows)


def contact_url(config, db):
    if config.developer:
        return "https://t.me/" + config.developer
    admins = db.admins()
    if admins:
        return "https://t.me/" + admins[0]["tg_username"]
    if config.admin_ids:
        return f"tg://user?id={min(config.admin_ids)}"
    return None


def bot_router(config, api, db, operations):
    router = Router()
    prompts = {}
    errors = (BotError, PanelError, NodeError, OSError, ValueError, sqlite3.Error)
    webapp = miniapp_info(config.public_base)

    async def show(message, user):
        admin, email = await asyncio.to_thread(db.authenticate, user.id, user.username)
        allowed = email is not None and not await asyncio.to_thread(db.blocked, email)
        sub_url = None
        if allowed and config.public_base:
            try:
                clients = await asyncio.to_thread(api.clients)
                client = next((item for item in clients if item.email == email), None)
                if client:
                    sub_url = f"{config.public_base}/sub/{client.token}.otvpn"
            except BotError:
                pass
        contact = await asyncio.to_thread(contact_url, config, db)
        await message.answer("Выберите действие." if allowed else "У вашего аккаунта пока нет доступа.",
                             reply_markup=menu(admin, allowed, contact, webapp,
                                               public_base=config.public_base, sub_url=sub_url))

    @router.message(CommandStart(), F.chat.type == ChatType.PRIVATE, F.from_user)
    async def start(message: Message):
        prompts.pop(message.from_user.id, None)
        await show(message, message.from_user)

    @router.message(F.chat.type == ChatType.PRIVATE, F.from_user)
    async def reply(message: Message):
        user = message.from_user
        admin, _ = await asyncio.to_thread(db.authenticate, user.id, user.username)
        operation = prompts.pop(user.id, None)
        if not admin or not operation:
            await show(message, user)
            return
        args = (message.text or "").split()
        try:
            if operation == "grant" and len(args) in (1, 2):
                await asyncio.to_thread(operations.grant, *args)
            elif operation == "revoke" and len(args) == 1:
                await asyncio.to_thread(operations.revoke, *args)
            elif operation == "rename" and len(args) == 2:
                await asyncio.to_thread(operations.rename, *args)
            else:
                await message.answer("Проверьте число параметров и повторите действие.")
                return
            await message.answer("Готово.")
        except IncompleteRevoke as error:
            await message.answer(str(error))
        except errors:
            await message.answer("Операция не завершена. Проверьте параметры и доступность сервисов.")

    @router.callback_query()
    async def callback(query: CallbackQuery, bot: Bot):
        message, user, data = query.message, query.from_user, query.data or ""
        if not isinstance(message, Message) or message.chat.type != ChatType.PRIVATE or message.chat.id != user.id:
            await query.answer()
            return
        await query.answer()
        try:
            admin, email = await asyncio.to_thread(db.authenticate, user.id, user.username)
            if data in {"subscription", "bundle"}:
                if email is None or await asyncio.to_thread(db.blocked, email):
                    await show(message, user)
                    return
                clients = await asyncio.to_thread(api.clients)
                client = next((item for item in clients if item.email == email), None)
                if client is None:
                    await message.answer("Подписка пока недоступна.")
                elif data == "subscription":
                    if config.public_base:
                        await message.answer(f"{config.public_base}/sub/{client.token}.otvpn\n"
                                             "Скопируйте ссылку.\nВ Kyssnet нажмите «Вставить».",
                                             link_preview_options=LinkPreviewOptions(is_disabled=True))
                    else:
                        await message.answer("Ссылка пока недоступна. Скачайте файл .otvpn в этом чате.")
                else:
                    bundle = await asyncio.to_thread(api.bundle, client)
                    _, current = await asyncio.to_thread(db.authenticate, user.id, user.username)
                    if current == email and not await asyncio.to_thread(db.blocked, email):
                        await message.answer_document(BufferedInputFile(bundle, filename="config.otvpn"))
                    else:
                        await show(message, user)
            elif data == "request":
                if email and not await asyncio.to_thread(db.blocked, email):
                    await show(message, user)
                    return
                try:
                    name = username(user.username)
                except ValueError:
                    await message.answer("Задайте @username в Telegram и повторите запрос.")
                    return
                recipients = set(config.admin_ids)
                recipients.update(row["tg_user_id"] for row in await asyncio.to_thread(db.admins) if row["tg_user_id"])
                if not recipients:
                    await message.answer("Напишите разработчику, чтобы запросить доступ.")
                    return
                request_id = uuid4().hex
                now = int(time())
                if not await asyncio.to_thread(db.add_request, user.id, name, request_id, now, now + REQUEST_TTL):
                    await message.answer("Ваш запрос уже ожидает рассмотрения.")
                    return
                buttons = keyboard(action("Одобрить", "approve:" + request_id), action("Отклонить", "deny:" + request_id))
                sent = False
                for recipient in recipients:
                    try:
                        await bot.send_message(recipient, f"Запрос доступа от @{name}", reply_markup=buttons, protect_content=True)
                        sent = True
                    except TelegramAPIError:
                        continue
                if not sent:
                    await asyncio.to_thread(db.take_request, request_id, now)
                await message.answer("Запрос отправлен." if sent else "Уведомление не доставлено. Напишите разработчику.")
            elif not admin:
                await show(message, user)
            elif data == "admin":
                await message.answer("Управление доступом", reply_markup=keyboard(
                    action("Выдать доступ", "grant"), action("Отозвать доступ", "revoke"),
                    action("Переименовать клиента", "rename"), action("Список пользователей", "list")))
            elif data == "list":
                users = await asyncio.to_thread(format_users, db)
                for line_set in split_message(users):
                    await message.answer(line_set, protect_content=True)
            elif data in {"grant", "revoke", "rename"}:
                prompts[user.id] = data
                await message.answer({
                    "grant": "Введите @username и при необходимости имя клиента 3x-ui через пробел.",
                    "revoke": "Введите @username.",
                    "rename": "Введите прежнее и новое имя клиента через пробел.",
                }[data])
            elif match := re.fullmatch(r"(approve|deny):([0-9a-f]{32})", data):
                saved = await asyncio.to_thread(db.take_request, match[2], int(time()))
                if not saved:
                    await message.answer("Запрос уже обработан или устарел.")
                    return
                approved = match[1] == "approve"
                if approved:
                    await asyncio.to_thread(operations.grant, saved["tg_username"], None, saved["tg_user_id"])
                try:
                    await bot.send_message(saved["tg_user_id"], "Доступ выдан. Нажмите /start."
                                           if approved else "Запрос доступа отклонён.")
                except TelegramAPIError:
                    pass
                await message.edit_text("Доступ выдан." if approved else "Запрос отклонён.")
        except errors:
            await message.answer("Операция не завершена. Проверьте параметры и доступность сервисов.")

    @router.errors()
    async def handle_error(_event):
        return True

    return router


def split_message(text):
    while len(text) > 3500:
        end = text.rfind("\n", 0, 3500)
        end = end if end > 0 else 3500
        yield text[:end]
        text = text[end:].lstrip("\n")
    if text:
        yield text


async def run():
    os.umask(0o077)
    logging.getLogger("aiogram").setLevel(logging.CRITICAL)
    config = BotConfig.from_env()
    db = AccessDB(config.database)
    if contact_url(config, db) is None:
        raise ValueError("Configure a developer contact or add an administrator")
    dispatcher = Dispatcher()
    dispatcher.include_router(bot_router(config, BuilderApi(config), db, AdminOperations.from_env(db)))
    bot = Bot(config.bot_token)
    webapp = miniapp_info(config.public_base)
    if webapp:
        try:
            await bot.set_chat_menu_button(menu_button=MenuButtonWebApp(text="Kyssnet", web_app=webapp))
        except TelegramAPIError:
            # Start messages still carry the Web App and chat actions.
            pass
    await dispatcher.start_polling(bot, allowed_updates=["message", "callback_query"],
                                   tasks_concurrency_limit=16)


if __name__ == "__main__":
    try:
        asyncio.run(run())
    except (ValueError, OSError, sqlite3.Error, TelegramAPIError):
        raise SystemExit("Check the bot configuration, state directory and Telegram connection.") from None
