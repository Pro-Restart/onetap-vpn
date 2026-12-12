#!/usr/bin/env python3
"""Manage local OneTap access and synchronize client names across services."""

import argparse
import os
import sqlite3
import sys
from concurrent.futures import ThreadPoolExecutor
from urllib.parse import quote

from access_db import AccessDB, DEFAULT_ACCESS_DB, username
from remote_nodes import NodeError, load_remote_nodes, valid_client_name
from xui_bundle_server import (
    Config, PanelError, XuiPanel, active_accounts, client_list, environment, inbound_order, panel_records,
)


def panel_rows(inbounds, email):
    return [inbound for inbound, _ in panel_records(inbounds, email)]


class IncompleteRevoke(Exception):
    def __init__(self, failures):
        super().__init__("Доступ в приложении закрыт. Удаление не подтверждено: "
                         + ", ".join(failures) + ". Повторите revoke после восстановления сервисов.")


class AdminOperations:
    def __init__(self, database, panel, nodes=()):
        self.db = database
        self.panel = panel
        self.nodes = nodes

    @classmethod
    def from_env(cls, database):
        config = Config.from_env()
        return cls(database, XuiPanel(config), load_remote_nodes(config.remote_nodes_file))

    def each_node(self, operation):
        if self.nodes:
            with ThreadPoolExecutor(max_workers=min(8, len(self.nodes))) as pool:
                list(pool.map(operation, self.nodes))

    def grant(self, name, email=None, telegram_id=None):
        name = username(name)
        with self.db.exclusive():
            if self.db.revocation_pending(name):
                raise ValueError("Сначала завершите начатый отзыв доступа.")
            saved = self.db.user(name)
            previous = (saved["xui_client_email"] if saved else None)
            if previous and email and previous != email:
                raise ValueError("Для смены имени существующего клиента используйте rename.")
            if saved and telegram_id and saved["tg_user_id"] not in (None, telegram_id):
                raise ValueError("Имя уже привязано к другому Telegram ID.")
            rows = self.panel.inbounds()
            if email is None and not previous:
                matching = [item["email"] for item in client_list(rows) if item["email"].casefold() == name]
                if len(matching) > 1:
                    raise ValueError("Укажите точное имя клиента.")
                email = next(iter(matching), name)
            email = email or previous or name
            self.validate_client(email)
            if self.db.reserved(email) or any(
                row["xui_client_email"] == email and row["tg_username"] != name for row in self.db.users()
            ):
                raise ValueError("Клиент уже привязан или переименовывается.")
            attached = {row["id"] for row in panel_rows(rows, email)}
            owner = self.db.provisioning_owner(email)
            if owner and owner != name:
                raise ValueError("Клиент уже подготавливается для другого пользователя.")
            if not attached or owner:
                if email != name:
                    raise ValueError("Указанный клиент не найден в 3x-ui.")
                candidates = [row for row in rows if isinstance(row, dict) and row.get("enable") is True
                              and row.get("excludeFromSub") is not True]
                if not candidates or not all(type(row.get("id")) is int and row["id"] > 0 for row in candidates):
                    raise ValueError("Нет подходящих инбаундов для нового клиента.")
                if not owner:
                    self.db.begin_provisioning(name, email)
                missing = sorted((row for row in candidates if row["id"] not in attached), key=inbound_order)
                if missing:
                    self.panel.provision_client(email, missing, existing=bool(attached))
                    rows = self.panel.inbounds()
                if not {row["id"] for row in candidates}.issubset({row["id"] for row in panel_rows(rows, email)}):
                    raise PanelError()
            if email not in {entry["email"] for entry in client_list(rows)}:
                raise ValueError("В 3x-ui нет активного подписочного профиля этого клиента.")
            password = active_accounts(rows).get(email)

            def sync(node):
                result = node.synchronize({email: password}, email)
                if result.failures or not result.link:
                    raise NodeError("Удалённый узел не подготовил профиль.")

            self.each_node(sync)
            self.db.grant(name, email, telegram_id)
        return email

    def rename(self, old, new):
        self.validate_client(old)
        self.validate_client(new)
        if old == new:
            raise ValueError("Укажите новое имя клиента.")
        with self.db.exclusive():
            pending = self.db.rename_target(old)
            rows = self.panel.inbounds()
            old_rows, new_rows = panel_rows(rows, old), panel_rows(rows, new)
            if pending is None:
                if not old_rows or new_rows:
                    raise ValueError("Исходный клиент отсутствует или новое имя занято.")
                original_ids = {row.get("id") for row in old_rows}
                if not all(type(value) is int and value > 0 for value in original_ids):
                    raise ValueError("3x-ui не вернул ID инбаундов исходного клиента.")
                self.each_node(lambda node: node.rename(old, new, None, check_only=True))
                self.db.begin_rename(old, new, ",".join(map(str, sorted(original_ids))))
            else:
                if pending["new"] != new:
                    raise ValueError("Сначала завершите начатое переименование.")
                original_ids = {int(value) for value in pending["inbound_ids"].split(",")}
            if old_rows:
                self.panel.write_client("update/" + quote(old, safe=""), {"email": new})
                rows = self.panel.inbounds()
            if panel_rows(rows, old) or not original_ids.issubset({row.get("id") for row in panel_rows(rows, new)}):
                raise ValueError("3x-ui не подтвердил переименование. Повторите эту команду.")
            password = active_accounts(rows).get(new)
            self.each_node(lambda node: node.rename(old, new, password))
            self.db.finish_rename(old, new)

    def revoke(self, name):
        with self.db.exclusive():
            row = self.db.user(name)
            if row and row["xui_client_email"] and self.db.rename_target(row["xui_client_email"]):
                raise ValueError("Сначала завершите начатое переименование.")
            email = self.db.begin_revoke(name)
            if email is None:
                return
            failures = []
            if valid_client_name(email):
                operations = [("3x-ui", self.panel.delete_client)]
                operations.extend((f"{'FreeTurn' if node.kind == 'freeturn' else 'TrustTunnel'} №{index}", node.remove)
                                  for index, node in enumerate(self.nodes, start=1))
                for label, remove in operations:
                    try:
                        remove(email)
                    except (NodeError, PanelError, ValueError, OSError):
                        failures.append(label)
            else:
                failures.append("некорректная привязка")
            self.db.finish_revoke(name, email, complete=not failures)
            if failures:
                raise IncompleteRevoke(failures)

    @staticmethod
    def validate_client(name):
        if not valid_client_name(name) or name in {".", ".."}:
            raise ValueError("Имя клиента допускает латиницу, цифры и символы . _ @ -.")


COMMANDS = {
    "admin-add": ("username",), "admin-remove": ("username",), "grant": ("username", "client_email"),
    "revoke": ("username",), "list": (), "rename": ("old", "new"),
}


def execute(db, command, args, operations=None):
    if command == "admin-add":
        db.add_admin(*args)
    elif command == "admin-remove":
        db.remove_admin(*args)
    elif command == "list":
        return format_users(db)
    else:
        admin = operations if operations is not None else AdminOperations.from_env(db)
        getattr(admin, command)(*args)
    return "Готово."


def format_users(db):
    lines = ["Администраторы"]
    lines.extend(f"@{row['tg_username']}" for row in db.admins())
    lines.append("Пользователи")
    lines.extend(f"@{row['tg_username']} · {row['xui_client_email'] or '—'} · "
                 + ("доступ есть" if row["has_access"] else "доступ закрыт") for row in db.users())
    return "\n".join(lines)


def main(argv=None):
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command")
    for command, names in COMMANDS.items():
        mode = sub.add_parser(command)
        for field in names:
            mode.add_argument(field, nargs="?" if field == "client_email" else None)
    parsed = parser.parse_args(argv)
    try:
        db = AccessDB(environment().get("ACCESS_DB_PATH", DEFAULT_ACCESS_DB))
        if parsed.command:
            print(execute(db, parsed.command, [getattr(parsed, n) for n in COMMANDS[parsed.command]]))
            return 0
        choices = list(COMMANDS)
        while True:
            print("0. Выход")
            for position, command in enumerate(choices, start=1):
                print(f"{position}. {command}")
            try:
                choice = input("Команда ").strip()
                if choice in {"0", ""}:
                    return 0
                if not choice.isdigit() or not 1 <= int(choice) <= len(choices):
                    continue
                command = choices[int(choice) - 1]
                args = [input(f"{name} ").strip() for name in COMMANDS[command]]
                print(execute(db, command, args))
            except IncompleteRevoke as error:
                print(error, file=sys.stderr)
            except (PanelError, NodeError, ValueError, OSError, sqlite3.Error):
                print("Операция не завершена. Проверьте параметры и доступность сервисов.", file=sys.stderr)
    except IncompleteRevoke as error:
        print(error, file=sys.stderr)
        return 1
    except (PanelError, NodeError, ValueError, OSError, sqlite3.Error):
        print("Операция не завершена. Проверьте параметры и доступность сервисов.", file=sys.stderr)
        return 1
    except (EOFError, KeyboardInterrupt):
        return 0


if __name__ == "__main__":
    raise SystemExit(main())
