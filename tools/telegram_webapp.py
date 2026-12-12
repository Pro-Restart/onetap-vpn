"""Telegram Mini App authentication and access management."""

import hmac
import json
import re
import sqlite3
from dataclasses import dataclass
from http import HTTPStatus
from time import time
from urllib.error import HTTPError
from urllib.parse import parse_qsl, urlsplit
from urllib.request import ProxyHandler, Request, build_opener
from uuid import uuid4

from access_db import username, valid_id
from admin_cli import AdminOperations, IncompleteRevoke
from remote_nodes import NodeError, valid_client_name
from xui_bundle_server import NoRedirect, PanelError


ANDROID_RELEASE = "https://github.com/Pro-Restart/onetap-vpn/releases/latest"
MAX_AGE = 24 * 60 * 60
REQUEST_TTL = 900
BOT_TOKEN = re.compile(r"[0-9]+:[A-Za-z0-9_-]+")


class WebAppError(Exception):
    def __init__(self, status, message):
        super().__init__(message)
        self.status = status


@dataclass(frozen=True, repr=False)
class TelegramUser:
    id: int
    username: str | None


def verify_init_data(raw, bot_token, *, now=None):
    if not raw or len(raw) > 8192 or not raw.isascii() or re.search(r"%(?![0-9A-Fa-f]{2})", raw):
        raise ValueError("Invalid initData")
    items = parse_qsl(raw, keep_blank_values=True, strict_parsing=True,
                      encoding="utf-8", errors="strict", max_num_fields=32)
    fields = dict(items)
    if len(fields) != len(items) or any(
        not re.fullmatch(r"[a-z][a-z0-9_]*", key) or any(ch in value for ch in "\r\n\0")
        for key, value in items
    ):
        raise ValueError("Invalid initData fields")
    supplied = fields.pop("hash", "")
    if not re.fullmatch(r"[a-f0-9]{64}", supplied):
        raise ValueError("Invalid initData hash")
    check = "\n".join(f"{key}={value}" for key, value in sorted(fields.items()))
    secret = hmac.digest(b"WebAppData", bot_token.encode("utf-8"), "sha256")
    if not hmac.compare_digest(supplied, hmac.digest(secret, check.encode("utf-8"), "sha256").hex()):
        raise ValueError("Invalid initData signature")
    issued = fields.get("auth_date", "")
    if not re.fullmatch(r"[0-9]{1,12}", issued) or not 0 <= (time() if now is None else now) - int(issued) <= MAX_AGE:
        raise ValueError("Expired initData")
    user = json.loads(fields.get("user", "null"))
    if not isinstance(user, dict) or not valid_id(user.get("id")):
        raise ValueError("Invalid Telegram user")
    name = user.get("username")
    return TelegramUser(user["id"], username(name) if name is not None else None)


def public_base_url(value):
    url = urlsplit(value)
    if (url.scheme != "https" or not url.hostname or url.username is not None or url.query or url.fragment
            or any(ch.isspace() or ch == "\\" for ch in value)):
        raise ValueError("PUBLIC_SUB_BASE_URL must be an HTTPS URL")
    return value.rstrip("/")


class MiniApp:
    def __init__(self, db, subscriptions, operations, *, bot_token, public_base, admin_ids=(), developer=None, notify=None):
        self.db = db
        self.subscriptions = subscriptions
        self.operations = operations
        self.bot_token = bot_token
        self.public_base = public_base_url(public_base)
        self.admin_ids = set(admin_ids)
        self.developer = developer
        self.notify = notify or self.send_notification

    @classmethod
    def from_settings(cls, settings, subscriptions, panel, nodes):
        token = settings.get("TG_BOT_TOKEN")
        base = settings.get("PUBLIC_SUB_BASE_URL")
        if not (token and base):
            return None
        if not BOT_TOKEN.fullmatch(token):
            raise ValueError("Invalid TG_BOT_TOKEN")
        admins = [int(value) for value in re.split(r"[,\s]+", settings.get("TG_ADMIN_IDS", "")) if value]
        if not all(map(valid_id, admins)):
            raise ValueError("Invalid TG_ADMIN_IDS")
        developer = settings.get("TG_DEVELOPER_USERNAME")
        return cls(subscriptions.access, subscriptions, AdminOperations(subscriptions.access, panel, nodes),
                   bot_token=token, public_base=base, admin_ids=admins, developer=username(developer) if developer else None)

    def identity(self, raw):
        try:
            user = verify_init_data(raw, self.bot_token)
        except ValueError:
            raise WebAppError(HTTPStatus.UNAUTHORIZED, "Откройте Kyssnet заново через Telegram.") from None
        admin, email = self.db.authenticate(user.id, user.username)
        if email and not self.subscriptions.allowed(email):
            email = None
        return user, admin, email

    def me(self, user, admin, email):
        admins = self.db.admins()
        contact = self.developer or (admins[0]["tg_username"] if admins else None)
        return {
            "username": user.username,
            "isAdmin": admin,
            "hasAccess": email is not None,
            "clientEmail": email,
            "subscriptionUrl": f"{self.public_base}/sub/{self.subscriptions.token(email)}.otvpn" if email else None,
            "androidUrl": ANDROID_RELEASE,
            "contactUrl": (f"https://t.me/{contact}" if contact else
                           f"tg://user?id={min(self.admin_ids)}" if self.admin_ids else None),
        }

    def request_access(self, user, email):
        if email:
            return {"status": "active"}
        if not user.username:
            raise WebAppError(HTTPStatus.BAD_REQUEST, "Задайте @username в Telegram и откройте приложение снова.")
        recipients = self.admin_ids | {row["tg_user_id"] for row in self.db.admins() if row["tg_user_id"]}
        if not recipients:
            raise WebAppError(HTTPStatus.SERVICE_UNAVAILABLE, "Напишите разработчику, чтобы запросить доступ.")
        now = int(time())
        key = uuid4().hex
        if not self.db.add_request(user.id, user.username, key, now, now + REQUEST_TTL):
            return {"status": "pending"}
        sent = False
        for recipient in recipients:
            sent = self.notify(recipient, user.username, key) or sent
        if not sent:
            self.db.take_request(key, now)
            raise WebAppError(HTTPStatus.BAD_GATEWAY, "Уведомление не доставлено. Напишите разработчику.")
        return {"status": "sent"}

    def send_notification(self, recipient, name, key):
        payload = {
            "chat_id": recipient, "text": f"Запрос доступа от @{name}", "protect_content": True,
            "reply_markup": {"inline_keyboard": [[
                {"text": "Одобрить", "callback_data": "approve:" + key},
                {"text": "Отклонить", "callback_data": "deny:" + key},
            ]]},
        }
        request = Request(f"https://api.telegram.org/bot{self.bot_token}/sendMessage",
                          data=json.dumps(payload).encode(), headers={"Content-Type": "application/json"})
        try:
            with build_opener(ProxyHandler({}), NoRedirect()).open(request, timeout=5) as response:
                body = json.loads(response.read(65536))
                return isinstance(body, dict) and body.get("ok") is True
        except HTTPError as error:
            error.close()
            return False
        except (OSError, ValueError):
            return False

    def admin_state(self):
        rows = self.db.users()
        pending = self.db.pending_revocations()
        assigned = {row["xui_client_email"] for row in rows}
        try:
            _, clients = self.subscriptions.refresh_clients()
            free = [row["email"] for row in clients if row["email"] not in assigned
                    and valid_client_name(row["email"]) and row["email"] not in {".", ".."}]
            panel = "available"
        except PanelError:
            free = []
            panel = "unavailable"
        users = [{"username": row["tg_username"], "clientEmail": row["xui_client_email"],
                  "revokePending": row["tg_username"] in pending,
                  "hasAccess": bool(row["has_access"]), "updatedAt": row["updated_at"]} for row in rows]
        visible = {user["username"] for user in users}
        users.extend({"username": name, "clientEmail": None, "revokePending": True,
                      "hasAccess": False, "updatedAt": None} for name in sorted(pending - visible))
        return {"users": users, "freeClients": free, "nodes": self.subscriptions.node_status(), "panel": panel}

    def mutate(self, action, body):
        try:
            if action == "grant":
                email = body.get("clientEmail")
                if email is not None and not valid_client_name(email):
                    raise ValueError()
                self.operations.grant(username(body.get("username")), email)
            elif action == "revoke":
                self.operations.revoke(username(body.get("username")))
            else:
                old, new = body.get("oldClientName"), body.get("newClientName")
                if not valid_client_name(old) or not valid_client_name(new):
                    raise ValueError()
                self.operations.rename(old, new)
        except IncompleteRevoke as error:
            raise WebAppError(HTTPStatus.CONFLICT, str(error)) from None
        except ValueError:
            raise WebAppError(HTTPStatus.BAD_REQUEST, "Проверьте параметры и состояние клиента.") from None
        except (PanelError, NodeError, OSError, sqlite3.Error):
            raise WebAppError(HTTPStatus.BAD_GATEWAY, "Операция не завершена. Проверьте доступность сервисов.") from None
        return {"status": "ok"}
