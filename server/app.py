import hashlib
import hmac
import ipaddress
import json
import os
import sqlite3
import time
from dataclasses import dataclass
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from uuid import UUID

MAX_PROFILE_BYTES = 64 * 1024
MAX_PROFILE_FILES = 500
MAX_REQUEST_BYTES = 4096


class ApiError(Exception):
    def __init__(self, status, message):
        super().__init__(message)
        self.status = status
        self.message = message


def validate_installation_id(value):
    try:
        return str(UUID(value))
    except (ValueError, TypeError, AttributeError):
        raise ApiError(400, "Invalid installation ID.") from None


@dataclass(frozen=True)
class Settings:
    profile_directory: Path
    database_path: Path
    rate_limit_per_ip: int
    rate_limit_salt: bytes

    @classmethod
    def from_environment(cls):
        salt = os.environ.get("IP_HASH_SALT", "")
        if len(salt) < 32:
            raise ValueError("IP_HASH_SALT must be at least 32 characters.")
        rate_limit = int(os.environ.get("MAX_NEW_PROFILES_PER_IP_PER_DAY", "8"))
        if rate_limit < 1:
            raise ValueError("MAX_NEW_PROFILES_PER_IP_PER_DAY must be positive.")
        return cls(
            profile_directory=Path(os.environ.get("PROFILE_DIRECTORY", "/profiles")),
            database_path=Path(os.environ.get("DATABASE_PATH", "/data/profiles.sqlite3")),
            rate_limit_per_ip=rate_limit,
            rate_limit_salt=salt.encode("utf-8"),
        )


class Provisioner:
    def __init__(self, settings, database_path=None, profile_directory=None):
        self.settings = settings
        self.database_path = database_path or settings.database_path
        self.profile_directory = profile_directory or settings.profile_directory
        self.database_path.parent.mkdir(parents=True, exist_ok=True)
        self.profile_directory.mkdir(parents=True, exist_ok=True)
        connection = self._connect()
        try:
            connection.execute(
                """
                CREATE TABLE IF NOT EXISTS profiles (
                    profile_id TEXT PRIMARY KEY,
                    config TEXT NOT NULL,
                    added_at INTEGER NOT NULL
                )
                """)
            connection.execute(
                """
                CREATE TABLE IF NOT EXISTS assignments (
                    installation_id TEXT PRIMARY KEY,
                    profile_id TEXT NOT NULL UNIQUE,
                    source_hash TEXT NOT NULL,
                    assigned_at INTEGER NOT NULL,
                    FOREIGN KEY (profile_id) REFERENCES profiles(profile_id)
                )
                """)
            connection.commit()
        finally:
            connection.close()

    def _connect(self):
        connection = sqlite3.connect(self.database_path, timeout=10)
        connection.row_factory = sqlite3.Row
        connection.execute("PRAGMA foreign_keys = ON")
        return connection

    def _source_hash(self, source_ip):
        return hmac.new(
            self.settings.rate_limit_salt,
            source_ip.encode("utf-8"),
            hashlib.sha256,
        ).hexdigest()

    def _read_profiles(self):
        profiles = {}
        try:
            paths = sorted(self.profile_directory.iterdir())
            config_paths = [
                path for path in paths
                if path.suffix.lower() == ".conf" and not path.is_symlink()
            ]
            if len(config_paths) > MAX_PROFILE_FILES:
                raise ApiError(503, "The VPN profile pool exceeds its file limit.")
            for path in config_paths:
                if not path.is_file():
                    continue
                if path.stat().st_size > MAX_PROFILE_BYTES:
                    raise ApiError(503, "A VPN profile exceeds the size limit.")
                content = path.read_bytes().decode("utf-8")
                if not content.strip():
                    raise ApiError(503, "A VPN profile is empty.")
                profile_id = hashlib.sha256(content.encode("utf-8")).hexdigest()
                profiles[profile_id] = content
        except ApiError:
            raise
        except (OSError, UnicodeDecodeError):
            raise ApiError(503, "The VPN profile pool could not be read.") from None
        return profiles

    def _sync_profile_pool(self, connection, profiles, now):
        for profile_id, content in profiles.items():
            connection.execute(
                "INSERT OR IGNORE INTO profiles (profile_id, config, added_at) "
                "VALUES (?, ?, ?)",
                (profile_id, content, now),
            )

        if profiles:
            placeholders = ",".join("?" for _ in profiles)
            connection.execute(
                "DELETE FROM profiles WHERE profile_id NOT IN (" + placeholders + ") "
                "AND profile_id NOT IN (SELECT profile_id FROM assignments)",
                tuple(profiles),
            )
        else:
            connection.execute(
                "DELETE FROM profiles WHERE profile_id NOT IN "
                "(SELECT profile_id FROM assignments)")

    def provision(self, installation_id, source_ip, now=None):
        installation_id = validate_installation_id(installation_id)
        source_hash = self._source_hash(source_ip)
        now = int(now if now is not None else time.time())
        connection = self._connect()
        try:
            connection.execute("BEGIN IMMEDIATE")
            profiles = self._read_profiles()
            self._sync_profile_pool(connection, profiles, now)
            existing = connection.execute(
                "SELECT profiles.config FROM assignments "
                "JOIN profiles USING (profile_id) WHERE installation_id = ?",
                (installation_id,),
            ).fetchone()
            if existing:
                profile = existing["config"]
                status = 200
            else:
                recent_count = connection.execute(
                    "SELECT COUNT(*) FROM assignments "
                    "WHERE source_hash = ? AND assigned_at >= ?",
                    (source_hash, now - 86400),
                ).fetchone()[0]
                if recent_count >= self.settings.rate_limit_per_ip:
                    raise ApiError(429, "Too many new VPN profiles from this network.")

                available = connection.execute(
                    "SELECT profile_id, config FROM profiles "
                    "WHERE profile_id NOT IN (SELECT profile_id FROM assignments) "
                    "ORDER BY added_at, profile_id LIMIT 1",
                ).fetchone()
                if not available:
                    raise ApiError(503, "No VPN profiles are available.")
                connection.execute(
                    "INSERT INTO assignments "
                    "(installation_id, profile_id, source_hash, assigned_at) "
                    "VALUES (?, ?, ?, ?)",
                    (installation_id, available["profile_id"], source_hash, now),
                )
                profile = available["config"]
                status = 201
            connection.commit()
        except ApiError:
            connection.rollback()
            raise
        except sqlite3.IntegrityError:
            connection.rollback()
            raise ApiError(503, "The VPN profile could not be assigned.") from None
        except sqlite3.Error:
            connection.rollback()
            raise ApiError(503, "The VPN service could not access its database.") from None
        finally:
            connection.close()
        return status, {"profile": profile}


def client_ip_from_request(handler):
    forwarded = handler.headers.get("X-Forwarded-For", "")
    candidate = forwarded.split(",", 1)[0].strip() if forwarded else handler.client_address[0]
    try:
        return str(ipaddress.ip_address(candidate))
    except ValueError:
        raise ApiError(400, "Invalid client address.") from None


def create_handler(provisioner):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, format_string, *args):
            return

        def send_json(self, status, payload):
            encoded = json.dumps(payload).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(encoded)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(encoded)

        def read_json(self):
            try:
                length = int(self.headers.get("Content-Length", "0"))
            except ValueError:
                raise ApiError(400, "Invalid request body.") from None
            if length <= 0 or length > MAX_REQUEST_BYTES:
                raise ApiError(400, "Invalid request body size.")
            try:
                payload = json.loads(self.rfile.read(length))
            except (json.JSONDecodeError, UnicodeDecodeError):
                raise ApiError(400, "Invalid JSON request.") from None
            if not isinstance(payload, dict):
                raise ApiError(400, "Invalid JSON request.")
            return payload

        def do_GET(self):
            if self.path == "/healthz":
                self.send_json(200, {"status": "ok"})
            else:
                self.send_json(404, {"error": "Not found."})

        def do_POST(self):
            if self.path != "/api/v1/profile":
                self.send_json(404, {"error": "Not found."})
                return
            try:
                payload = self.read_json()
                status, profile = provisioner.provision(
                    payload.get("installationId"),
                    client_ip_from_request(self),
                )
                self.send_json(status, profile)
            except ApiError as error:
                self.send_json(error.status, {"error": error.message})

    return Handler


def main():
    os.umask(0o077)
    settings = Settings.from_environment()
    provisioner = Provisioner(settings)
    server = ThreadingHTTPServer(
        (os.environ.get("HTTP_HOST", "0.0.0.0"),
         int(os.environ.get("HTTP_PORT", "8080"))),
        create_handler(provisioner),
    )
    server.serve_forever()


if __name__ == "__main__":
    main()
