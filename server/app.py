import base64
import hashlib
import hmac
import ipaddress
import json
import os
import random
import sqlite3
import time
import urllib.error
import urllib.request
from dataclasses import dataclass
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from uuid import UUID

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import x25519

MAX_REQUEST_BYTES = 4096
WARP_REGISTRATION_URL = "https://api.cloudflareclient.com/v0a2158/reg"
WARP_ENDPOINT_PREFIXES = ["162.159.192", "188.114.96"]
WARP_ENDPOINT_PORTS = [500, 1701, 4500, 854, 908]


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
    database_path: Path
    rate_limit_per_ip: int
    rate_limit_salt: bytes

    @classmethod
    def from_environment(cls):
        salt = os.environ.get("IP_HASH_SALT", "")
        if len(salt) < 32:
            raise ValueError("IP_HASH_SALT must be at least 32 characters.")
        rate_limit = int(os.environ.get("MAX_NEW_PROFILES_PER_IP_PER_DAY", "200"))
        if rate_limit < 1:
            raise ValueError("MAX_NEW_PROFILES_PER_IP_PER_DAY must be positive.")
        return cls(
            database_path=Path(os.environ.get("DATABASE_PATH", "/data/profiles.sqlite3")),
            rate_limit_per_ip=rate_limit,
            rate_limit_salt=salt.encode("utf-8"),
        )


def generate_warp_awg_config():
    private_key = x25519.X25519PrivateKey.generate()
    public_key = private_key.public_key()
    private_key_b64 = base64.b64encode(private_key.private_bytes(
        encoding=serialization.Encoding.Raw,
        format=serialization.PrivateFormat.Raw,
        encryption_algorithm=serialization.NoEncryption(),
    )).decode("ascii")
    public_key_b64 = base64.b64encode(public_key.public_bytes(
        encoding=serialization.Encoding.Raw,
        format=serialization.PublicFormat.Raw,
    )).decode("ascii")

    request_body = json.dumps({
        "key": public_key_b64,
        "install_id": "",
        "fcm_token": "",
        "tos": "2026-01-01T00:00:00.000Z",
        "model": "Android",
        "type": "Android",
        "locale": "en_US",
    }).encode("utf-8")
    request = urllib.request.Request(
        WARP_REGISTRATION_URL,
        data=request_body,
        method="POST",
        headers={
            "User-Agent": "okhttp/3.12.1",
            "CF-Client-Version": "a-6.10-2158",
            "Content-Type": "application/json",
            "Accept": "application/json",
        },
    )
    try:
        with urllib.request.urlopen(request, timeout=20) as response:
            payload = json.loads(response.read().decode("utf-8"))
    except (
        urllib.error.URLError,
        urllib.error.HTTPError,
        TimeoutError,
        json.JSONDecodeError,
    ) as error:
        raise ApiError(503, "Cloudflare WARP registration failed.") from error

    try:
        v4 = payload["config"]["interface"]["addresses"]["v4"]
        peer = payload["config"]["peers"][0]
        peer_public_key = peer["public_key"]
    except (KeyError, IndexError, TypeError):
        raise ApiError(503, "Cloudflare WARP returned an invalid configuration.") from None

    if not all(isinstance(value, str) and value.strip()
               for value in (v4, peer_public_key)):
        raise ApiError(503, "Cloudflare WARP returned an invalid configuration.")

    endpoint = "{}.{}:{}".format(
        random.choice(WARP_ENDPOINT_PREFIXES),
        random.randint(2, 250),
        random.choice(WARP_ENDPOINT_PORTS),
    )
    return (
        "[Interface]\n"
        f"PrivateKey = {private_key_b64}\n"
        f"Address = {v4}/32\n"
        "DNS = 1.1.1.1\n"
        "MTU = 1340\n"
        "Jc = 4\n"
        "Jmin = 30\n"
        "Jmax = 60\n"
        "S1 = 0\n"
        "S2 = 0\n"
        "H1 = 1\n"
        "H2 = 2\n"
        "H3 = 3\n"
        "H4 = 4\n"
        "\n"
        "[Peer]\n"
        f"PublicKey = {peer_public_key}\n"
        "AllowedIPs = 0.0.0.0/0\n"
        f"Endpoint = {endpoint}\n"
        "PersistentKeepalive = 15\n"
    )


class Provisioner:
    def __init__(self, settings, database_path=None):
        self.settings = settings
        self.database_path = database_path or settings.database_path
        self.database_path.parent.mkdir(parents=True, exist_ok=True)
        connection = self._connect()
        try:
            connection.execute(
                """
                CREATE TABLE IF NOT EXISTS assignments (
                    installation_id TEXT PRIMARY KEY,
                    source_hash TEXT NOT NULL,
                    config TEXT NOT NULL,
                    assigned_at INTEGER NOT NULL
                )
                """)
            connection.execute(
                """
                CREATE TABLE IF NOT EXISTS profile_issuances (
                    issuance_id INTEGER PRIMARY KEY AUTOINCREMENT,
                    source_hash TEXT NOT NULL,
                    issued_at INTEGER NOT NULL
                )
                """)
            connection.commit()
        finally:
            connection.close()

    def _connect(self):
        connection = sqlite3.connect(self.database_path, timeout=10)
        connection.row_factory = sqlite3.Row
        return connection

    def _source_hash(self, source_ip):
        return hmac.new(
            self.settings.rate_limit_salt,
            source_ip.encode("utf-8"),
            hashlib.sha256,
        ).hexdigest()

    def provision(self, installation_id, source_ip, force_refresh=False, now=None):
        installation_id = validate_installation_id(installation_id)
        source_hash = self._source_hash(source_ip)
        now = int(now if now is not None else time.time())
        connection = self._connect()
        try:
            connection.execute("BEGIN IMMEDIATE")
            connection.execute(
                "DELETE FROM profile_issuances WHERE issued_at < ?",
                (now - 86400,),
            )
            if force_refresh:
                existing = None
            else:
                existing = connection.execute(
                    "SELECT config FROM assignments WHERE installation_id = ?",
                    (installation_id,),
                ).fetchone()
            if existing:
                profile = existing["config"]
                if ("Jc = 4\n" not in profile
                        or "Endpoint = engage.cloudflareclient.com:2408\n" in profile):
                    profile = generate_warp_awg_config()
                    connection.execute(
                        "UPDATE assignments SET config = ?, assigned_at = ? "
                        "WHERE installation_id = ?",
                        (profile, now, installation_id),
                    )
                status = 200
            else:
                recent_count = connection.execute(
                    "SELECT COUNT(*) FROM profile_issuances "
                    "WHERE source_hash = ? AND issued_at >= ?",
                    (source_hash, now - 86400),
                ).fetchone()[0]
                if recent_count >= self.settings.rate_limit_per_ip:
                    raise ApiError(429, "Too many new WARP profiles from this network.")

                profile = generate_warp_awg_config()
                if force_refresh:
                    connection.execute(
                        "DELETE FROM assignments WHERE installation_id = ?",
                        (installation_id,),
                    )
                connection.execute(
                    "INSERT INTO assignments "
                    "(installation_id, source_hash, config, assigned_at) "
                    "VALUES (?, ?, ?, ?) "
                    "ON CONFLICT(installation_id) DO UPDATE SET "
                    "source_hash = excluded.source_hash, "
                    "config = excluded.config, "
                    "assigned_at = excluded.assigned_at",
                    (installation_id, source_hash, profile, now),
                )
                connection.execute(
                    "INSERT INTO profile_issuances (source_hash, issued_at) VALUES (?, ?)",
                    (source_hash, now),
                )
                status = 201
            connection.commit()
        except ApiError:
            connection.rollback()
            raise
        except sqlite3.IntegrityError:
            connection.rollback()
            raise ApiError(503, "The WARP profile could not be assigned.") from None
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
                force_refresh = payload.get("forceRefresh", False)
                if not isinstance(force_refresh, bool):
                    raise ApiError(400, "forceRefresh must be a boolean.")
                status, profile = provisioner.provision(
                    payload.get("installationId"),
                    client_ip_from_request(self),
                    force_refresh=force_refresh,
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
