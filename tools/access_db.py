"""Local access policy shared by the bot, administrator and bundle server."""

import re
import sqlite3
from contextlib import closing, contextmanager
from pathlib import Path


DEFAULT_ACCESS_DB = "/opt/otvpn-builder/access.db"


def username(value):
    name = value.strip().removeprefix("@").lower() if isinstance(value, str) else ""
    if not re.fullmatch(r"[a-z0-9_]{1,32}", name):
        raise ValueError("Укажите Telegram @username.")
    return name


def valid_id(value):
    return type(value) is int and 0 < value < 2**52


class AccessDB:
    def __init__(self, path):
        self.path = Path(path)
        self.path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
        self.path.touch(mode=0o600, exist_ok=True)
        with self.connection() as db:
            db.executescript("""
                CREATE TABLE IF NOT EXISTS admins (
                    tg_username TEXT PRIMARY KEY, tg_user_id INTEGER UNIQUE,
                    added_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
                );
                CREATE TABLE IF NOT EXISTS users (
                    tg_username TEXT PRIMARY KEY, tg_user_id INTEGER UNIQUE,
                    xui_client_email TEXT UNIQUE, has_access INTEGER NOT NULL CHECK(has_access IN (0,1)),
                    updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
                );
                CREATE TABLE IF NOT EXISTS requests (
                    tg_user_id INTEGER PRIMARY KEY, tg_username TEXT NOT NULL,
                    request_id TEXT NOT NULL UNIQUE, expires INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS renames (
                    old TEXT PRIMARY KEY, new TEXT NOT NULL UNIQUE, inbound_ids TEXT NOT NULL
                );
                CREATE TABLE IF NOT EXISTS retired_clients (email TEXT PRIMARY KEY);
                CREATE TABLE IF NOT EXISTS revocations (
                    email TEXT PRIMARY KEY, generation INTEGER NOT NULL,
                    pending_username TEXT UNIQUE, blocked INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS provisioning (email TEXT PRIMARY KEY, tg_username TEXT UNIQUE NOT NULL);
                CREATE TABLE IF NOT EXISTS policy (id INTEGER PRIMARY KEY, revision INTEGER NOT NULL);
                INSERT OR IGNORE INTO policy VALUES (1, 0);
                CREATE TRIGGER IF NOT EXISTS user_created AFTER INSERT ON users
                    BEGIN UPDATE policy SET revision=revision+1; END;
                CREATE TRIGGER IF NOT EXISTS user_access_changed AFTER UPDATE OF xui_client_email,has_access ON users
                    BEGIN UPDATE policy SET revision=revision+1; END;
                CREATE TRIGGER IF NOT EXISTS rename_started AFTER INSERT ON renames
                    BEGIN UPDATE policy SET revision=revision+1; END;
                CREATE TRIGGER IF NOT EXISTS rename_finished AFTER DELETE ON renames
                    BEGIN UPDATE policy SET revision=revision+1; END;
            """)

    @contextmanager
    def connection(self, write=False):
        with closing(sqlite3.connect(self.path, timeout=10)) as db, db:
            db.row_factory = sqlite3.Row
            if write:
                db.execute("BEGIN IMMEDIATE")
            yield db

    @contextmanager
    def exclusive(self):
        # A separate database serializes remote mutations without locking policy reads.
        path = self.path.with_name(self.path.name + ".operations")
        path.touch(mode=0o600, exist_ok=True)
        with closing(sqlite3.connect(path, timeout=120)) as db, db:
            db.execute("BEGIN IMMEDIATE")
            yield

    def add_admin(self, name):
        with self.connection(True) as db:
            db.execute("INSERT OR IGNORE INTO admins(tg_username) VALUES (?)", (username(name),))

    def remove_admin(self, name):
        with self.connection(True) as db:
            db.execute("DELETE FROM admins WHERE tg_username=?", (username(name),))

    def authenticate(self, telegram_id, name):
        if not valid_id(telegram_id):
            return False, None
        try:
            name = username(name)
        except ValueError:
            name = ""
        with self.connection() as db:
            admin = db.execute("SELECT * FROM admins WHERE tg_user_id=?", (telegram_id,)).fetchone()
            user = db.execute("SELECT * FROM users WHERE tg_user_id=?", (telegram_id,)).fetchone()
            claim_admin = not admin and db.execute(
                "SELECT 1 FROM admins WHERE tg_username=? AND tg_user_id IS NULL", (name,)
            ).fetchone()
            claim_user = not user and db.execute(
                "SELECT 1 FROM users WHERE tg_username=? AND tg_user_id IS NULL AND has_access=1", (name,)
            ).fetchone()
        if claim_admin or claim_user:
            with self.connection(True) as db:
                if claim_admin:
                    db.execute("UPDATE OR IGNORE admins SET tg_user_id=? WHERE tg_username=? AND tg_user_id IS NULL",
                               (telegram_id, name))
                if claim_user:
                    db.execute("UPDATE OR IGNORE users SET tg_user_id=? WHERE tg_username=? AND tg_user_id IS NULL AND has_access=1",
                               (telegram_id, name))
                admin = db.execute("SELECT * FROM admins WHERE tg_user_id=?", (telegram_id,)).fetchone()
                user = db.execute("SELECT * FROM users WHERE tg_user_id=?", (telegram_id,)).fetchone()
        return bool(admin), user["xui_client_email"] if user and user["has_access"] else None

    def admins(self):
        with self.connection() as db:
            return db.execute("SELECT * FROM admins ORDER BY tg_username").fetchall()

    def register_telegram(self, telegram_id, name):
        if not valid_id(telegram_id) or name is None:
            return
        with self.connection(True) as db:
            db.execute("INSERT OR IGNORE INTO users VALUES (?, ?, NULL, 0, CURRENT_TIMESTAMP)",
                       (username(name), telegram_id))

    def users(self):
        with self.connection() as db:
            return db.execute("SELECT * FROM users ORDER BY tg_username").fetchall()

    def user(self, name):
        with self.connection() as db:
            return db.execute("SELECT * FROM users WHERE tg_username=?", (username(name),)).fetchone()

    def grant(self, name, email, telegram_id=None):
        if telegram_id is not None and not valid_id(telegram_id):
            raise ValueError("Некорректный Telegram ID.")
        name = username(name)
        with self.connection(True) as db:
            current = db.execute("SELECT tg_user_id FROM users WHERE tg_username=?", (name,)).fetchone()
            if telegram_id and current and current[0] not in (None, telegram_id):
                raise ValueError("Имя уже привязано к другому Telegram ID.")
            db.execute("""INSERT INTO users VALUES (?, ?, ?, 1, CURRENT_TIMESTAMP)
                          ON CONFLICT(tg_username) DO UPDATE SET
                          tg_user_id=COALESCE(users.tg_user_id,excluded.tg_user_id),
                          xui_client_email=excluded.xui_client_email, has_access=1, updated_at=CURRENT_TIMESTAMP""",
                       (name, telegram_id, email))
            db.execute("UPDATE revocations SET blocked=0 WHERE email=? AND pending_username IS NULL", (email,))
            db.execute("DELETE FROM provisioning WHERE email=? AND tg_username=?", (email, name))

    def provisioning_owner(self, email):
        with self.connection() as db:
            row = db.execute("SELECT tg_username FROM provisioning WHERE email=?", (email,)).fetchone()
            return row[0] if row else None

    def begin_provisioning(self, name, email):
        with self.connection(True) as db:
            db.execute("INSERT OR IGNORE INTO provisioning VALUES (?, ?)", (email, name))
            db.execute("UPDATE policy SET revision=revision+1")

    def begin_revoke(self, name):
        name = username(name)
        with self.connection(True) as db:
            pending = db.execute("SELECT email FROM revocations WHERE pending_username=?", (name,)).fetchone()
            user = db.execute("SELECT xui_client_email FROM users WHERE tg_username=?", (name,)).fetchone()
            provisioning = db.execute("SELECT email FROM provisioning WHERE tg_username=?", (name,)).fetchone()
            email = pending[0] if pending else (user[0] if user else None) or (provisioning[0] if provisioning else None)
            if email and not pending:
                db.execute("""INSERT INTO revocations VALUES (?,1,?,1)
                              ON CONFLICT(email) DO UPDATE SET generation=generation+1,
                              pending_username=excluded.pending_username, blocked=1""", (email, name))
            db.execute("""INSERT INTO users VALUES (?,NULL,NULL,0,CURRENT_TIMESTAMP)
                          ON CONFLICT(tg_username) DO UPDATE SET has_access=0, updated_at=CURRENT_TIMESTAMP""", (name,))
            return email

    def finish_revoke(self, name, email, complete):
        with self.connection(True) as db:
            db.execute("UPDATE users SET xui_client_email=NULL, updated_at=CURRENT_TIMESTAMP WHERE tg_username=?",
                       (username(name),))
            db.execute("DELETE FROM provisioning WHERE email=?", (email,))
            if complete:
                db.execute("UPDATE revocations SET pending_username=NULL WHERE email=?", (email,))

    def token_generation(self, email):
        with self.connection() as db:
            row = db.execute("SELECT generation FROM revocations WHERE email=?", (email,)).fetchone()
            return row[0] if row else 0

    def revocation_pending(self, name):
        with self.connection() as db:
            return db.execute("SELECT 1 FROM revocations WHERE pending_username=?", (username(name),)).fetchone() is not None

    def pending_revocations(self):
        with self.connection() as db:
            return {row[0] for row in db.execute("SELECT pending_username FROM revocations WHERE pending_username IS NOT NULL")}

    def blocked(self, email):
        with self.connection() as db:
            return bool(db.execute("""SELECT 1 FROM users WHERE xui_client_email=? AND has_access=0
                                      UNION ALL SELECT 1 FROM renames WHERE old=? OR new=?
                                      UNION ALL SELECT 1 FROM retired_clients WHERE email=?
                                      UNION ALL SELECT 1 FROM revocations WHERE email=? AND blocked=1
                                      UNION ALL SELECT 1 FROM provisioning WHERE email=? LIMIT 1""",
                                   (email, email, email, email, email, email)).fetchone())

    def reserved(self, email):
        with self.connection() as db:
            return bool(db.execute("""SELECT 1 FROM renames WHERE old=? OR new=?
                                      UNION ALL SELECT 1 FROM retired_clients WHERE email=?
                                      UNION ALL SELECT 1 FROM revocations WHERE email=? AND pending_username IS NOT NULL LIMIT 1""",
                                   (email, email, email, email)).fetchone())

    def rename_target(self, old):
        with self.connection() as db:
            return db.execute("SELECT new,inbound_ids FROM renames WHERE old=?", (old,)).fetchone()

    def policy_revision(self):
        with self.connection() as db:
            return db.execute("SELECT revision FROM policy WHERE id=1").fetchone()[0]

    def begin_rename(self, old, new, inbound_ids):
        with self.connection(True) as db:
            if db.execute("""SELECT 1 FROM users WHERE xui_client_email=?
                             UNION ALL SELECT 1 FROM renames WHERE new=? OR old=?
                             UNION ALL SELECT 1 FROM retired_clients WHERE email=?
                             UNION ALL SELECT 1 FROM provisioning WHERE email IN (?,?)
                             UNION ALL SELECT 1 FROM revocations WHERE email IN (?,?) AND pending_username IS NOT NULL""",
                          (new, old, new, new, old, new, old, new)).fetchone():
                raise ValueError("Имя уже занято или участвует в другом переименовании.")
            db.execute("INSERT INTO renames VALUES (?, ?, ?)", (old, new, inbound_ids))

    def finish_rename(self, old, new):
        with self.connection(True) as db:
            db.execute("UPDATE users SET xui_client_email=?, updated_at=CURRENT_TIMESTAMP WHERE xui_client_email=?",
                       (new, old))
            db.execute("INSERT OR IGNORE INTO retired_clients VALUES (?)", (old,))
            db.execute("UPDATE revocations SET blocked=0 WHERE email=? AND pending_username IS NULL", (new,))
            db.execute("DELETE FROM renames WHERE old=? AND new=?", (old, new))

    def add_request(self, user_id, name, request_id, now, expires):
        with self.connection(True) as db:
            db.execute("DELETE FROM requests WHERE expires<=?", (now,))
            return db.execute("INSERT OR IGNORE INTO requests VALUES (?, ?, ?, ?)",
                              (user_id, username(name), request_id, expires)).rowcount == 1

    def take_request(self, key, now):
        with self.connection(True) as db:
            row = db.execute("SELECT * FROM requests WHERE request_id=? AND expires>?", (key, now)).fetchone()
            if row:
                db.execute("DELETE FROM requests WHERE request_id=?", (key,))
            return row
