#!/usr/bin/env python3
"""
ScreenTime Parent Control Server & Web Dashboard.

Menyediakan backend ringan berbasis Python stdlib + SQLite untuk:
- Pairing perangkat anak via kode 6 digit
- Sinkronisasi status real-time & long-polling perintah (<1 detik)
- Remote Lock Screen, Remote App Lock, dan Remote Timer
- Web Dashboard mobile-friendly dengan proteksi PIN Orang Tua
"""

from __future__ import annotations

import hashlib
import hmac
import json
import os
import secrets
import socket
import sqlite3
import threading
import time
from datetime import datetime, timedelta
from http import HTTPStatus
from http.cookies import SimpleCookie
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any
from urllib import error as urllib_error
from urllib import request as urllib_request
from urllib.parse import parse_qs, urlparse

import narrator as narrator_lib

HOST = os.environ.get("SCREENTIME_HOST", "0.0.0.0")
PORT = int(os.environ.get("SCREENTIME_PORT", "8099"))
BASE_DIR = os.path.dirname(os.path.abspath(__file__))
DATA_DIR = os.environ.get("SCREENTIME_DATA_DIR", os.path.join(BASE_DIR, "data"))
DB_PATH = os.path.join(DATA_DIR, "screentime.db")
INDEX_PATH = os.path.join(BASE_DIR, "index.html")

SESSION_COOKIE = "st_parent_session"
SESSION_TTL_SECONDS = 7 * 24 * 3600
PAIRING_TTL_SECONDS = 10 * 60
ONLINE_THRESHOLD_SECONDS = 40
MAX_WAIT_SECONDS = 25
DEFAULT_DAILY_LIMIT_HOURS = 2.0
DAILY_USAGE_WARNING_RATIO = 0.80
MAX_HEARTBEAT_DELTA_SECONDS = 120
ALLOWED_TIMER_MINUTES = (10, 20, 30, 40, 50, 60)
DAY_NAMES_ID = ("Sen", "Sel", "Rab", "Kam", "Jum", "Sab", "Min")
GITHUB_REPO_OWNER = "gabink19"
GITHUB_REPO_NAME = "screentime-monitoring"
GITHUB_RELEASES_PAGE = f"https://github.com/{GITHUB_REPO_OWNER}/{GITHUB_REPO_NAME}/releases"
GITHUB_RELEASE_CACHE_TTL_SECONDS = 60

_release_cache_lock = threading.Lock()
_release_cache: dict[str, Any] = {"ts": 0.0, "data": None}


class _NoAuthCrossHostRedirectHandler(urllib_request.HTTPRedirectHandler):
    """Strips Authorization header when redirecting to external storage hosts (e.g. GitHub S3)."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        new_req = super().redirect_request(req, fp, code, msg, headers, newurl)
        if new_req is not None and urlparse(req.full_url).netloc != urlparse(newurl).netloc:
            new_req.remove_header("Authorization")
            new_req.unredirected_hdrs.pop("Authorization", None)
        return new_req


_github_opener = urllib_request.build_opener(_NoAuthCrossHostRedirectHandler())


def _extract_apk_asset(payload: dict[str, Any]) -> dict[str, Any]:
    assets = payload.get("assets")
    if not isinstance(assets, list):
        return {}
    apk_assets = [
        a for a in assets
        if isinstance(a, dict) and str(a.get("name") or "").lower().endswith(".apk")
    ]
    if not apk_assets:
        return {}
    preferred = next(
        (a for a in apk_assets if "release" in str(a.get("name") or "").lower()),
        apk_assets[0],
    )
    return {
        "apk_asset_id": preferred.get("id"),
        "apk_name": str(preferred.get("name") or "screentime-update.apk").strip(),
        "apk_size": int(preferred.get("size") or 0),
        "apk_download_url": str(preferred.get("browser_download_url") or "").strip(),
    }


def _get_github_token() -> str:
    env_token = (os.environ.get("GITHUB_TOKEN") or os.environ.get("GH_TOKEN") or "").strip()
    if env_token:
        return env_token
    env_file = narrator_lib.load_env_file(os.path.join(BASE_DIR, ".env"))
    return (env_file.get("GITHUB_TOKEN") or env_file.get("GH_TOKEN") or "").strip()


def _github_get_json(url: str, token: str) -> tuple[int, Any]:
    headers = {
        "Accept": "application/vnd.github+json",
        "User-Agent": "ScreenTimeMonitoring-Server",
    }
    if token:
        headers["Authorization"] = f"Bearer {token}"
    req = urllib_request.Request(url, headers=headers, method="GET")
    try:
        with urllib_request.urlopen(req, timeout=10) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            return resp.status, json.loads(raw)
    except urllib_error.HTTPError as exc:
        return exc.code, None


def fetch_latest_github_release() -> tuple[int, dict[str, Any]]:
    """Checks GitHub Releases for ScreenTime Monitoring with optional GITHUB_TOKEN."""
    now = time.monotonic()
    with _release_cache_lock:
        cached = _release_cache.get("data")
        if cached is not None and (now - _release_cache.get("ts", 0.0)) < GITHUB_RELEASE_CACHE_TTL_SECONDS:
            return HTTPStatus.OK, cached

    token = _get_github_token()
    base_api = f"https://api.github.com/repos/{GITHUB_REPO_OWNER}/{GITHUB_REPO_NAME}"
    try:
        code, payload = _github_get_json(f"{base_api}/releases/latest", token)
        if code == 404:
            code, list_payload = _github_get_json(f"{base_api}/releases?per_page=1", token)
            if code in range(200, 300) and isinstance(list_payload, list) and list_payload:
                payload = list_payload[0]
            else:
                msg = (
                    "Rilis GitHub tidak ditemukan atau repo bersifat private. "
                    "Atur GITHUB_TOKEN di server/.env atau jadikan repo public."
                    if code == 404
                    else f"Gagal mengecek rilis GitHub (HTTP {code})."
                )
                return HTTPStatus.BAD_GATEWAY, {
                    "ok": False,
                    "error": msg,
                    "html_url": GITHUB_RELEASES_PAGE,
                }
        elif code not in range(200, 300) or not isinstance(payload, dict):
            return HTTPStatus.BAD_GATEWAY, {
                "ok": False,
                "error": f"Gagal mengecek rilis GitHub (HTTP {code}).",
                "html_url": GITHUB_RELEASES_PAGE,
            }
    except Exception as exc:
        return HTTPStatus.BAD_GATEWAY, {
            "ok": False,
            "error": f"Gagal terhubung ke GitHub: {exc}",
            "html_url": GITHUB_RELEASES_PAGE,
        }

    tag_name = str(payload.get("tag_name") or "").strip()
    if not tag_name:
        return HTTPStatus.BAD_GATEWAY, {
            "ok": False,
            "error": "Tag rilis GitHub tidak ditemukan.",
            "html_url": GITHUB_RELEASES_PAGE,
        }

    apk_info = _extract_apk_asset(payload)
    data = {
        "ok": True,
        "tag_name": tag_name,
        "version_name": tag_name.lstrip("vV"),
        "release_notes": str(payload.get("body") or "").strip() or "Pembaruan aplikasi tersedia.",
        "html_url": str(payload.get("html_url") or "").strip() or GITHUB_RELEASES_PAGE,
        "published_at": str(payload.get("published_at") or "").strip(),
        "apk_ready": bool(apk_info.get("apk_asset_id") or apk_info.get("apk_download_url")),
        **apk_info,
    }
    with _release_cache_lock:
        _release_cache["ts"] = now
        _release_cache["data"] = data
    return HTTPStatus.OK, data


def download_latest_github_apk() -> tuple[int, dict[str, Any] | tuple[str, bytes]]:
    """Downloads the APK asset for the latest GitHub release using optional server GITHUB_TOKEN."""
    status, data = fetch_latest_github_release()
    if status != HTTPStatus.OK or not data.get("ok"):
        return status, data

    token = _get_github_token()
    asset_id = data.get("apk_asset_id")
    apk_name = str(data.get("apk_name") or "screentime-update.apk")
    download_url = str(data.get("apk_download_url") or "").strip()

    if token and asset_id:
        url = f"https://api.github.com/repos/{GITHUB_REPO_OWNER}/{GITHUB_REPO_NAME}/releases/assets/{asset_id}"
        headers = {
            "Accept": "application/octet-stream",
            "User-Agent": "ScreenTimeMonitoring-Server",
            "Authorization": f"Bearer {token}",
        }
    elif download_url:
        url = download_url
        headers = {
            "Accept": "application/octet-stream",
            "User-Agent": "ScreenTimeMonitoring-Server",
        }
    else:
        return HTTPStatus.NOT_FOUND, {
            "ok": False,
            "error": "File APK belum tersedia pada rilis terbaru GitHub.",
        }

    req = urllib_request.Request(url, headers=headers, method="GET")
    try:
        with _github_opener.open(req, timeout=120) as resp:
            apk_bytes = resp.read()
        if not apk_bytes:
            return HTTPStatus.BAD_GATEWAY, {"ok": False, "error": "File APK kosong."}
        return HTTPStatus.OK, (apk_name, apk_bytes)
    except urllib_error.HTTPError as exc:
        return HTTPStatus.BAD_GATEWAY, {
            "ok": False,
            "error": f"Gagal mengunduh APK dari GitHub (HTTP {exc.code}).",
        }
    except Exception as exc:
        return HTTPStatus.BAD_GATEWAY, {
            "ok": False,
            "error": f"Gagal mengunduh APK dari GitHub: {exc}",
        }


def local_date_str(epoch_sec: int | None = None) -> str:
    dt = datetime.fromtimestamp(epoch_sec) if epoch_sec is not None else datetime.now()
    return dt.strftime("%Y-%m-%d")


def utc_now() -> int:
    return int(time.time())


def hash_pin(pin: str, salt: str) -> str:
    return hashlib.sha256(f"{salt}:{pin}".encode("utf-8")).hexdigest()


def is_valid_pin(pin: str) -> bool:
    return 4 <= len(pin) <= 6 and pin.isdigit()


def detect_lan_ip() -> str:
    override = os.environ.get("SCREENTIME_PUBLIC_HOST", "").strip()
    if override:
        return override
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.connect(("8.8.8.8", 80))
        return sock.getsockname()[0]
    except OSError:
        return "192.168.1.26"
    finally:
        sock.close()


class DeviceNotifier:
    """In-memory condition variables to wake long-polling child devices immediately."""

    def __init__(self) -> None:
        self._guard = threading.Lock()
        self._conditions: dict[str, threading.Condition] = {}
        self._versions: dict[str, int] = {}

    def _get(self, device_id: str) -> threading.Condition:
        with self._guard:
            cond = self._conditions.get(device_id)
            if cond is None:
                cond = threading.Condition()
                self._conditions[device_id] = cond
                self._versions[device_id] = 0
            return cond

    def current_version(self, device_id: str) -> int:
        with self._guard:
            return self._versions.get(device_id, 0)

    def notify(self, device_id: str) -> None:
        cond = self._get(device_id)
        with cond:
            with self._guard:
                self._versions[device_id] = self._versions.get(device_id, 0) + 1
            cond.notify_all()

    def wait_for_change(self, device_id: str, since_version: int, timeout_seconds: float) -> bool:
        if timeout_seconds <= 0:
            return False
        cond = self._get(device_id)
        deadline = time.monotonic() + timeout_seconds
        with cond:
            while True:
                if self.current_version(device_id) != since_version:
                    return True
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    return False
                cond.wait(timeout=remaining)


class ScreenTimeStore:
    """Thread-safe SQLite storage for devices, policies, commands, and parent auth."""

    def __init__(self, db_path: str) -> None:
        os.makedirs(os.path.dirname(os.path.abspath(db_path)), exist_ok=True)
        self.db_path = db_path
        self._lock = threading.RLock()
        self._conn = sqlite3.connect(db_path, check_same_thread=False)
        self._conn.row_factory = sqlite3.Row
        self._init_schema()

    def _init_schema(self) -> None:
        with self._lock:
            self._conn.execute("PRAGMA journal_mode=WAL;")
            self._conn.execute("PRAGMA foreign_keys=ON;")
            self._conn.executescript(
                """
                CREATE TABLE IF NOT EXISTS settings (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL
                );

                CREATE TABLE IF NOT EXISTS devices (
                    device_id TEXT PRIMARY KEY,
                    device_name TEXT NOT NULL,
                    child_name TEXT NOT NULL DEFAULT '',
                    device_token TEXT NOT NULL UNIQUE,
                    app_version TEXT NOT NULL DEFAULT '',
                    android_version TEXT NOT NULL DEFAULT '',
                    device_admin_active INTEGER NOT NULL DEFAULT 0,
                    accessibility_active INTEGER NOT NULL DEFAULT 0,
                    battery_pct INTEGER NOT NULL DEFAULT -1,
                    foreground_package TEXT NOT NULL DEFAULT '',
                    foreground_app_label TEXT NOT NULL DEFAULT '',
                    timer_running INTEGER NOT NULL DEFAULT 0,
                    timer_remaining_ms INTEGER NOT NULL DEFAULT 0,
                    timer_total_ms INTEGER NOT NULL DEFAULT 0,
                    daily_limit_hours REAL NOT NULL DEFAULT 2.0,
                    narrator_mode TEXT NOT NULL DEFAULT 'name',
                    locked_packages_json TEXT NOT NULL DEFAULT '[]',
                    policy_version INTEGER NOT NULL DEFAULT 1,
                    last_seen_at INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL DEFAULT 0
                );

                CREATE TABLE IF NOT EXISTS daily_usage (
                    device_id TEXT NOT NULL,
                    usage_date TEXT NOT NULL,
                    used_seconds INTEGER NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (device_id, usage_date),
                    FOREIGN KEY (device_id) REFERENCES devices(device_id) ON DELETE CASCADE
                );

                CREATE TABLE IF NOT EXISTS device_apps (
                    device_id TEXT NOT NULL,
                    package_name TEXT NOT NULL,
                    app_label TEXT NOT NULL,
                    is_system INTEGER NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (device_id, package_name),
                    FOREIGN KEY (device_id) REFERENCES devices(device_id) ON DELETE CASCADE
                );

                CREATE TABLE IF NOT EXISTS commands (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    device_id TEXT NOT NULL,
                    command_type TEXT NOT NULL,
                    payload_json TEXT NOT NULL DEFAULT '{}',
                    status TEXT NOT NULL DEFAULT 'pending',
                    result_message TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL,
                    acked_at INTEGER NOT NULL DEFAULT 0,
                    FOREIGN KEY (device_id) REFERENCES devices(device_id) ON DELETE CASCADE
                );

                CREATE INDEX IF NOT EXISTS idx_commands_device_status
                    ON commands (device_id, status, id);

                CREATE TABLE IF NOT EXISTS pairing_codes (
                    code TEXT PRIMARY KEY,
                    created_at INTEGER NOT NULL,
                    expires_at INTEGER NOT NULL,
                    used_by_device_id TEXT NOT NULL DEFAULT ''
                );

                CREATE TABLE IF NOT EXISTS audit_logs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    device_id TEXT NOT NULL DEFAULT '',
                    action TEXT NOT NULL,
                    detail TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                );
                """
            )
            if not self._get_setting("session_secret"):
                self._set_setting("session_secret", secrets.token_hex(32))
            cols = {
                row["name"]
                for row in self._conn.execute("PRAGMA table_info(devices)").fetchall()
            }
            if "narrator_mode" not in cols:
                self._conn.execute(
                    "ALTER TABLE devices ADD COLUMN narrator_mode TEXT NOT NULL DEFAULT 'name'"
                )
            if "daily_limit_hours" not in cols:
                self._conn.execute(
                    "ALTER TABLE devices ADD COLUMN daily_limit_hours REAL NOT NULL DEFAULT 2.0"
                )
            self._conn.commit()

    def close(self) -> None:
        with self._lock:
            self._conn.close()

    def _get_setting(self, key: str) -> str | None:
        row = self._conn.execute("SELECT value FROM settings WHERE key = ?", (key,)).fetchone()
        return row["value"] if row else None

    def _set_setting(self, key: str, value: str) -> None:
        self._conn.execute(
            "INSERT INTO settings (key, value) VALUES (?, ?) "
            "ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            (key, value),
        )

    # --- Parent Auth ---

    def is_parent_pin_set(self) -> bool:
        with self._lock:
            return bool(self._get_setting("parent_pin_hash") and self._get_setting("parent_pin_salt"))

    def set_parent_pin(self, pin: str) -> None:
        if not is_valid_pin(pin):
            raise ValueError("PIN harus 4 sampai 6 digit angka.")
        salt = secrets.token_hex(16)
        digest = hash_pin(pin, salt)
        with self._lock:
            self._set_setting("parent_pin_salt", salt)
            self._set_setting("parent_pin_hash", digest)
            self._conn.commit()

    def verify_parent_pin(self, pin: str) -> bool:
        if not is_valid_pin(pin):
            return False
        with self._lock:
            salt = self._get_setting("parent_pin_salt")
            expected = self._get_setting("parent_pin_hash")
        if not salt or not expected:
            return False
        return hmac.compare_digest(hash_pin(pin, salt), expected)

    def create_session_token(self) -> str:
        with self._lock:
            secret = self._get_setting("session_secret") or ""
        issued_at = str(utc_now())
        nonce = secrets.token_hex(12)
        payload = f"{issued_at}.{nonce}"
        sig = hmac.new(secret.encode("utf-8"), payload.encode("utf-8"), hashlib.sha256).hexdigest()
        return f"{payload}.{sig}"

    def verify_session_token(self, token: str) -> bool:
        parts = token.split(".")
        if len(parts) != 3:
            return False
        issued_str, nonce, sig = parts
        try:
            issued_at = int(issued_str)
        except ValueError:
            return False
        if utc_now() - issued_at > SESSION_TTL_SECONDS:
            return False
        with self._lock:
            secret = self._get_setting("session_secret") or ""
        payload = f"{issued_str}.{nonce}"
        expected = hmac.new(secret.encode("utf-8"), payload.encode("utf-8"), hashlib.sha256).hexdigest()
        return hmac.compare_digest(sig, expected)

    # --- Pairing ---

    def create_pairing_code(self) -> dict[str, Any]:
        now = utc_now()
        expires = now + PAIRING_TTL_SECONDS
        with self._lock:
            self._conn.execute("DELETE FROM pairing_codes WHERE expires_at < ?", (now,))
            for _ in range(20):
                code = f"{secrets.randbelow(900000) + 100000}"
                existing = self._conn.execute(
                    "SELECT code FROM pairing_codes WHERE code = ?", (code,)
                ).fetchone()
                if not existing:
                    self._conn.execute(
                        "INSERT INTO pairing_codes (code, created_at, expires_at) VALUES (?, ?, ?)",
                        (code, now, expires),
                    )
                    self._conn.commit()
                    return {"code": code, "expires_at": expires, "ttl_seconds": PAIRING_TTL_SECONDS}
        raise RuntimeError("Gagal membuat kode pairing.")

    def pair_device(
        self,
        code: str,
        device_id: str,
        device_name: str,
        child_name: str,
        android_version: str,
        app_version: str,
    ) -> dict[str, Any] | None:
        now = utc_now()
        clean_code = code.strip()
        clean_id = device_id.strip()
        if not clean_code or not clean_id:
            return None

        with self._lock:
            row = self._conn.execute(
                "SELECT code, expires_at, used_by_device_id FROM pairing_codes WHERE code = ?",
                (clean_code,),
            ).fetchone()
            if not row or row["expires_at"] < now or row["used_by_device_id"]:
                return None

            token = secrets.token_hex(24)
            existing = self._conn.execute(
                "SELECT locked_packages_json, policy_version, child_name FROM devices WHERE device_id = ?",
                (clean_id,),
            ).fetchone()

            if existing:
                final_child = child_name.strip() or existing["child_name"]
                self._conn.execute(
                    """
                    UPDATE devices
                    SET device_name = ?, child_name = ?, device_token = ?,
                        android_version = ?, app_version = ?, last_seen_at = ?
                    WHERE device_id = ?
                    """,
                    (
                        device_name.strip() or "Perangkat Anak",
                        final_child,
                        token,
                        android_version.strip(),
                        app_version.strip(),
                        now,
                        clean_id,
                    ),
                )
                locked_packages = json.loads(existing["locked_packages_json"] or "[]")
                policy_version = int(existing["policy_version"])
            else:
                self._conn.execute(
                    """
                    INSERT INTO devices (
                        device_id, device_name, child_name, device_token,
                        android_version, app_version, last_seen_at, created_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    (
                        clean_id,
                        device_name.strip() or "Perangkat Anak",
                        child_name.strip(),
                        token,
                        android_version.strip(),
                        app_version.strip(),
                        now,
                        now,
                    ),
                )
                locked_packages = []
                policy_version = 1

            self._conn.execute(
                "UPDATE pairing_codes SET used_by_device_id = ? WHERE code = ?",
                (clean_id, clean_code),
            )
            self._log_unlocked(clean_id, "PAIR_DEVICE", f"Perangkat '{device_name}' terhubung")
            self._conn.commit()
            return {
                "device_id": clean_id,
                "device_token": token,
                "policy_version": policy_version,
                "locked_packages": locked_packages,
            }

    # --- Device Lookup & Status ---

    def get_device_by_token(self, token: str) -> dict[str, Any] | None:
        if not token:
            return None
        with self._lock:
            row = self._conn.execute(
                "SELECT * FROM devices WHERE device_token = ?", (token,)
            ).fetchone()
            return dict(row) if row else None

    def get_device(self, device_id: str) -> dict[str, Any] | None:
        with self._lock:
            row = self._conn.execute(
                "SELECT * FROM devices WHERE device_id = ?", (device_id,)
            ).fetchone()
            return dict(row) if row else None

    def update_device_heartbeat(self, device_id: str, payload: dict[str, Any]) -> None:
        now = utc_now()
        with self._lock:
            row = self._conn.execute(
                "SELECT child_name, last_seen_at, timer_running FROM devices WHERE device_id = ?",
                (device_id,),
            ).fetchone()
            if not row:
                return
            incoming_child = str(payload.get("user_name") or "").strip()
            final_child = incoming_child if incoming_child else row["child_name"]
            is_timer_running = 1 if payload.get("timer_running") else 0
            prev_last_seen = int(row["last_seen_at"] or 0)
            prev_timer_running = int(row["timer_running"] or 0)
            if prev_last_seen > 0 and (prev_timer_running or is_timer_running):
                delta = now - prev_last_seen
                if 0 < delta <= MAX_HEARTBEAT_DELTA_SECONDS:
                    today = local_date_str(now)
                    self._conn.execute(
                        """
                        INSERT INTO daily_usage (device_id, usage_date, used_seconds, updated_at)
                        VALUES (?, ?, ?, ?)
                        ON CONFLICT(device_id, usage_date) DO UPDATE SET
                            used_seconds = daily_usage.used_seconds + excluded.used_seconds,
                            updated_at = excluded.updated_at
                        """,
                        (device_id, today, delta, now),
                    )
            self._conn.execute(
                """
                UPDATE devices
                SET device_admin_active = ?,
                    accessibility_active = ?,
                    battery_pct = ?,
                    foreground_package = ?,
                    foreground_app_label = ?,
                    timer_running = ?,
                    timer_remaining_ms = ?,
                    timer_total_ms = ?,
                    child_name = ?,
                    app_version = COALESCE(NULLIF(?, ''), app_version),
                    last_seen_at = ?
                WHERE device_id = ?
                """,
                (
                    1 if payload.get("device_admin_active") else 0,
                    1 if payload.get("accessibility_active") else 0,
                    int(payload.get("battery_pct", -1)),
                    str(payload.get("foreground_package") or ""),
                    str(payload.get("foreground_app_label") or ""),
                    is_timer_running,
                    max(0, int(payload.get("timer_remaining_ms", 0))),
                    max(0, int(payload.get("timer_total_ms", 0))),
                    final_child,
                    str(payload.get("app_version") or ""),
                    now,
                    device_id,
                ),
            )
            self._conn.commit()

    def get_sync_payload(self, device_id: str) -> dict[str, Any]:
        today = local_date_str()
        with self._lock:
            dev = self._conn.execute(
                "SELECT policy_version, locked_packages_json, daily_limit_hours, narrator_mode FROM devices WHERE device_id = ?",
                (device_id,),
            ).fetchone()
            if not dev:
                return {
                    "policy_version": 0,
                    "locked_packages": [],
                    "commands": [],
                    "daily_limit_hours": DEFAULT_DAILY_LIMIT_HOURS,
                    "today_used_seconds": 0,
                    "daily_limit_reached": False,
                    "narrator_mode": narrator_lib.DEFAULT_NARRATOR_MODE,
                }

            cmd_rows = self._conn.execute(
                """
                SELECT id, command_type, payload_json, created_at
                FROM commands
                WHERE device_id = ? AND status = 'pending'
                ORDER BY id ASC
                """,
                (device_id,),
            ).fetchall()

            commands = []
            for row in cmd_rows:
                try:
                    parsed_payload = json.loads(row["payload_json"] or "{}")
                except json.JSONDecodeError:
                    parsed_payload = {}
                commands.append(
                    {
                        "id": row["id"],
                        "type": row["command_type"],
                        "payload": parsed_payload,
                        "created_at": row["created_at"],
                    }
                )

            limit_hours = float(dev["daily_limit_hours"] or DEFAULT_DAILY_LIMIT_HOURS)
            usage_map, _ = self._compute_timer_usage_by_date(device_id, today)
            today_used_seconds = int(usage_map.get(today, 0))
            daily_limit_reached = today_used_seconds >= int(limit_hours * 3600)

            return {
                "policy_version": int(dev["policy_version"]),
                "locked_packages": json.loads(dev["locked_packages_json"] or "[]"),
                "commands": commands,
                "daily_limit_hours": limit_hours,
                "today_used_seconds": today_used_seconds,
                "daily_limit_reached": daily_limit_reached,
                "narrator_mode": narrator_lib.normalize_mode(dev["narrator_mode"]),
                "server_time": utc_now(),
            }

    def replace_device_apps(self, device_id: str, apps: list[dict[str, Any]]) -> int:
        now = utc_now()
        cleaned: list[tuple[str, str, str, int, int]] = []
        seen: set[str] = set()
        for app in apps:
            pkg = str(app.get("package_name") or "").strip()
            label = str(app.get("app_label") or pkg).strip()
            if not pkg or pkg in seen:
                continue
            seen.add(pkg)
            is_sys = 1 if app.get("is_system") else 0
            cleaned.append((device_id, pkg, label, is_sys, now))

        with self._lock:
            self._conn.execute("DELETE FROM device_apps WHERE device_id = ?", (device_id,))
            self._conn.executemany(
                """
                INSERT INTO device_apps (device_id, package_name, app_label, is_system, updated_at)
                VALUES (?, ?, ?, ?, ?)
                """,
                cleaned,
            )
            self._conn.execute(
                "UPDATE devices SET last_seen_at = ? WHERE device_id = ?",
                (now, device_id),
            )
            self._conn.commit()
        return len(cleaned)

    def ack_command(self, device_id: str, command_id: int, status: str, message: str) -> bool:
        final_status = "acked" if status == "acked" else "failed"
        now = utc_now()
        with self._lock:
            cur = self._conn.execute(
                """
                UPDATE commands
                SET status = ?, result_message = ?, acked_at = ?
                WHERE id = ? AND device_id = ?
                """,
                (final_status, message[:300], now, command_id, device_id),
            )
            self._conn.execute(
                "UPDATE devices SET last_seen_at = ? WHERE device_id = ?",
                (now, device_id),
            )
            self._conn.commit()
            return cur.rowcount > 0

    # --- Parent Actions ---

    def _compute_timer_usage_by_date(
        self, device_id: str, start_date_str: str
    ) -> tuple[dict[str, int], dict[str, list[dict[str, int]]]]:
        """Hitung durasi & daftar sesi per tanggal (YYYY-MM-DD) dari riwayat START_TIMER & STOP_TIMER."""
        now = utc_now()
        start_dt = datetime.strptime(start_date_str, "%Y-%m-%d")
        # Ambil command mulai 1 hari sebelum start_date agar timer yang melintasi tengah malam ikut terhitung.
        query_since = int((start_dt - timedelta(days=1)).timestamp())
        rows = self._conn.execute(
            """
            SELECT command_type, payload_json, created_at, acked_at
            FROM commands
            WHERE device_id = ?
              AND command_type IN ('START_TIMER', 'STOP_TIMER')
              AND status = 'acked'
              AND COALESCE(NULLIF(acked_at, 0), created_at) >= ?
            ORDER BY COALESCE(NULLIF(acked_at, 0), created_at) ASC, id ASC
            """,
            (device_id, query_since),
        ).fetchall()

        sessions: list[tuple[int, int]] = []
        active_start: int | None = None
        active_planned_end: int | None = None

        for row in rows:
            ev_ts = int(row["acked_at"] or row["created_at"] or 0)
            if ev_ts <= 0:
                continue
            ctype = row["command_type"]
            if ctype == "START_TIMER":
                if active_start is not None and active_planned_end is not None:
                    sessions.append((active_start, min(active_planned_end, ev_ts, now)))
                try:
                    payload = json.loads(row["payload_json"] or "{}")
                    minutes = max(0, int(payload.get("minutes") or 0))
                except (ValueError, TypeError):
                    minutes = 0
                active_start = ev_ts
                active_planned_end = ev_ts + minutes * 60
            elif ctype == "STOP_TIMER":
                if active_start is not None and active_planned_end is not None:
                    sessions.append((active_start, min(active_planned_end, ev_ts, now)))
                    active_start = None
                    active_planned_end = None

        if active_start is not None and active_planned_end is not None:
            sessions.append((active_start, min(active_planned_end, now)))

        usage_by_date: dict[str, int] = {}
        sessions_by_date: dict[str, list[dict[str, int]]] = {}
        for s_start, s_end in sessions:
            if s_end <= s_start:
                continue
            cur = s_start
            while cur < s_end:
                cur_dt = datetime.fromtimestamp(cur)
                next_midnight = int(
                    (cur_dt.replace(hour=0, minute=0, second=0, microsecond=0) + timedelta(days=1)).timestamp()
                )
                seg_end = min(s_end, next_midnight)
                date_key = cur_dt.strftime("%Y-%m-%d")
                if date_key >= start_date_str:
                    dur = seg_end - cur
                    usage_by_date[date_key] = usage_by_date.get(date_key, 0) + dur
                    sessions_by_date.setdefault(date_key, []).append(
                        {"start_at": cur, "end_at": seg_end, "seconds": dur}
                    )
                cur = seg_end
        return usage_by_date, sessions_by_date

    def list_devices(self) -> list[dict[str, Any]]:
        now = utc_now()
        today = local_date_str(now)
        with self._lock:
            rows = self._conn.execute(
                "SELECT * FROM devices ORDER BY created_at ASC"
            ).fetchall()
            result = []
            for row in rows:
                d = dict(row)
                d.pop("device_token", None)
                locked = json.loads(d.pop("locked_packages_json", "[]") or "[]")
                d["locked_packages"] = locked
                d["locked_count"] = len(locked)
                d["device_admin_active"] = bool(d["device_admin_active"])
                d["accessibility_active"] = bool(d["accessibility_active"])
                d["timer_running"] = bool(d["timer_running"])
                d["online"] = (now - int(d["last_seen_at"])) <= ONLINE_THRESHOLD_SECONDS
                d["daily_limit_hours"] = float(d.get("daily_limit_hours") or DEFAULT_DAILY_LIMIT_HOURS)
                usage_map, _ = self._compute_timer_usage_by_date(d["device_id"], today)
                d["today_used_seconds"] = int(usage_map.get(today, 0))

                apps_count = self._conn.execute(
                    "SELECT COUNT(*) AS c FROM device_apps WHERE device_id = ?",
                    (d["device_id"],),
                ).fetchone()["c"]
                d["installed_apps_count"] = int(apps_count)

                last_cmd = self._conn.execute(
                    """
                    SELECT id, command_type, status, result_message, created_at, acked_at
                    FROM commands
                    WHERE device_id = ?
                    ORDER BY id DESC LIMIT 1
                    """,
                    (d["device_id"],),
                ).fetchone()
                d["last_command"] = dict(last_cmd) if last_cmd else None
                result.append(d)
            return result

    def rename_device(self, device_id: str, device_name: str, child_name: str) -> bool:
        with self._lock:
            cur = self._conn.execute(
                "UPDATE devices SET device_name = ?, child_name = ? WHERE device_id = ?",
                (device_name.strip() or "Perangkat Anak", child_name.strip(), device_id),
            )
            if cur.rowcount > 0:
                self._log_unlocked(device_id, "RENAME_DEVICE", f"Nama diubah menjadi '{device_name}'")
            self._conn.commit()
            return cur.rowcount > 0

    def delete_device(self, device_id: str) -> bool:
        with self._lock:
            cur = self._conn.execute("DELETE FROM devices WHERE device_id = ?", (device_id,))
            if cur.rowcount > 0:
                self._log_unlocked(device_id, "DELETE_DEVICE", "Perangkat dihapus dari dashboard")
            self._conn.commit()
            return cur.rowcount > 0

    def list_device_apps(self, device_id: str) -> list[dict[str, Any]] | None:
        with self._lock:
            dev = self._conn.execute(
                "SELECT locked_packages_json FROM devices WHERE device_id = ?",
                (device_id,),
            ).fetchone()
            if not dev:
                return None
            locked_set = set(json.loads(dev["locked_packages_json"] or "[]"))
            rows = self._conn.execute(
                """
                SELECT package_name, app_label, is_system
                FROM device_apps
                WHERE device_id = ?
                ORDER BY LOWER(app_label) ASC
                """,
                (device_id,),
            ).fetchall()
            apps = [
                {
                    "package_name": r["package_name"],
                    "app_label": r["app_label"],
                    "is_system": bool(r["is_system"]),
                    "locked": r["package_name"] in locked_set,
                }
                for r in rows
            ]
            # Include any locked package that may not yet appear in device_apps.
            known = {a["package_name"] for a in apps}
            for pkg in sorted(locked_set):
                if pkg not in known:
                    apps.append(
                        {
                            "package_name": pkg,
                            "app_label": pkg,
                            "is_system": False,
                            "locked": True,
                        }
                    )
            return apps

    def set_locked_packages(self, device_id: str, packages: list[str]) -> dict[str, Any] | None:
        clean_pkgs = sorted({p.strip() for p in packages if p and p.strip()})
        with self._lock:
            dev = self._conn.execute(
                "SELECT policy_version FROM devices WHERE device_id = ?",
                (device_id,),
            ).fetchone()
            if not dev:
                return None
            next_version = int(dev["policy_version"]) + 1
            self._conn.execute(
                "UPDATE devices SET locked_packages_json = ?, policy_version = ? WHERE device_id = ?",
                (json.dumps(clean_pkgs), next_version, device_id),
            )
            self._log_unlocked(
                device_id,
                "UPDATE_APP_LOCKS",
                f"{len(clean_pkgs)} aplikasi dikunci",
            )
            self._conn.commit()
            return {"policy_version": next_version, "locked_packages": clean_pkgs}

    def toggle_locked_package(self, device_id: str, package_name: str, locked: bool) -> dict[str, Any] | None:
        pkg = package_name.strip()
        if not pkg:
            return None
        with self._lock:
            dev = self._conn.execute(
                "SELECT locked_packages_json, policy_version FROM devices WHERE device_id = ?",
                (device_id,),
            ).fetchone()
            if not dev:
                return None
            current = set(json.loads(dev["locked_packages_json"] or "[]"))
            if locked:
                current.add(pkg)
            else:
                current.discard(pkg)
            clean_pkgs = sorted(current)
            next_version = int(dev["policy_version"]) + 1
            self._conn.execute(
                "UPDATE devices SET locked_packages_json = ?, policy_version = ? WHERE device_id = ?",
                (json.dumps(clean_pkgs), next_version, device_id),
            )
            app_row = self._conn.execute(
                "SELECT app_label FROM device_apps WHERE device_id = ? AND package_name = ?",
                (device_id, pkg),
            ).fetchone()
            label = app_row["app_label"] if app_row else pkg
            action_txt = "Kunci aplikasi" if locked else "Buka kunci aplikasi"
            self._log_unlocked(device_id, "TOGGLE_APP_LOCK", f"{action_txt}: {label}")
            self._conn.commit()
            return {"policy_version": next_version, "locked_packages": clean_pkgs}

    def enqueue_command(
        self, device_id: str, command_type: str, payload: dict[str, Any], detail: str
    ) -> dict[str, Any] | None:
        now = utc_now()
        with self._lock:
            exists = self._conn.execute(
                "SELECT 1 FROM devices WHERE device_id = ?", (device_id,)
            ).fetchone()
            if not exists:
                return None
            cur = self._conn.execute(
                """
                INSERT INTO commands (device_id, command_type, payload_json, status, created_at)
                VALUES (?, ?, ?, 'pending', ?)
                """,
                (device_id, command_type, json.dumps(payload), now),
            )
            cmd_id = int(cur.lastrowid)
            self._log_unlocked(device_id, command_type, detail)
            self._conn.commit()
            return {
                "id": cmd_id,
                "device_id": device_id,
                "type": command_type,
                "payload": payload,
                "status": "pending",
                "created_at": now,
            }

    def set_narrator_mode(self, device_id: str, mode: str) -> str | None:
        if mode not in narrator_lib.NARRATOR_MODES:
            raise ValueError("Mode narator harus 'name' (sebut nama Rara) atau 'none' (tanpa nama).")
        with self._lock:
            cur = self._conn.execute(
                "UPDATE devices SET narrator_mode = ? WHERE device_id = ?",
                (mode, device_id),
            )
            if cur.rowcount == 0:
                return None
            label = "menyebut nama Rara" if mode == "name" else "tanpa menyebut nama"
            self._log_unlocked(device_id, "SET_NARRATOR", f"Suara narator diatur: {label}")
            self._conn.commit()
            return mode

    def get_narrator_mode(self, device_id: str) -> str:
        with self._lock:
            row = self._conn.execute(
                "SELECT narrator_mode FROM devices WHERE device_id = ?", (device_id,)
            ).fetchone()
        return narrator_lib.normalize_mode(row["narrator_mode"] if row else None)

    def list_narrator_modes(self) -> list[str]:
        with self._lock:
            rows = self._conn.execute("SELECT DISTINCT narrator_mode FROM devices").fetchall()
        return [narrator_lib.normalize_mode(r["narrator_mode"]) for r in rows]

    def set_daily_limit_hours(self, device_id: str, hours: float) -> float | None:
        if hours < 0.5 or hours > 24.0:
            raise ValueError("Batas screen time harian harus antara 0.5 sampai 24 jam.")
        clean_hours = round(float(hours), 2)
        with self._lock:
            cur = self._conn.execute(
                "UPDATE devices SET daily_limit_hours = ? WHERE device_id = ?",
                (clean_hours, device_id),
            )
            if cur.rowcount == 0:
                return None
            self._log_unlocked(
                device_id,
                "SET_DAILY_LIMIT",
                f"Batas screen time harian diatur ke {clean_hours:g} jam",
            )
            self._conn.commit()
            return clean_hours

    def get_daily_screen_time(self, device_id: str, days: int = 7) -> dict[str, Any] | None:
        span = max(1, min(30, int(days)))
        today_dt = datetime.now().date()
        start_dt = today_dt - timedelta(days=span - 1)
        start_str = start_dt.strftime("%Y-%m-%d")
        with self._lock:
            dev = self._conn.execute(
                "SELECT device_id, daily_limit_hours FROM devices WHERE device_id = ?",
                (device_id,),
            ).fetchone()
            if not dev:
                return None
            limit_hours = float(dev["daily_limit_hours"] or DEFAULT_DAILY_LIMIT_HOURS)
            usage_map, sessions_map = self._compute_timer_usage_by_date(device_id, start_str)

        limit_seconds = max(1.0, limit_hours * 3600.0)
        series = []
        for offset in range(span):
            d = start_dt + timedelta(days=offset)
            date_str = d.strftime("%Y-%m-%d")
            used_sec = usage_map.get(date_str, 0)
            ratio = used_sec / limit_seconds
            if ratio >= 1.0:
                status = "reached"
            elif ratio >= DAILY_USAGE_WARNING_RATIO:
                status = "warning"
            else:
                status = "normal"
            series.append(
                {
                    "date": date_str,
                    "label": f"{DAY_NAMES_ID[d.weekday()]}, {d.day}/{d.month}",
                    "used_seconds": used_sec,
                    "used_hours": round(used_sec / 3600.0, 2),
                    "limit_hours": limit_hours,
                    "ratio": round(ratio, 4),
                    "status": status,
                    "sessions": sessions_map.get(date_str, []),
                }
            )
        today_entry = series[-1]
        return {
            "device_id": device_id,
            "daily_limit_hours": limit_hours,
            "today_used_seconds": today_entry["used_seconds"],
            "today_status": today_entry["status"],
            "days": series,
        }

    def list_logs(self, device_id: str | None = None, limit: int = 30) -> list[dict[str, Any]]:
        with self._lock:
            if device_id:
                rows = self._conn.execute(
                    """
                    SELECT id, device_id, action, detail, created_at
                    FROM audit_logs
                    WHERE device_id = ?
                    ORDER BY id DESC LIMIT ?
                    """,
                    (device_id, limit),
                ).fetchall()
            else:
                rows = self._conn.execute(
                    """
                    SELECT id, device_id, action, detail, created_at
                    FROM audit_logs
                    ORDER BY id DESC LIMIT ?
                    """,
                    (limit,),
                ).fetchall()
            return [dict(r) for r in rows]

    def _log_unlocked(self, device_id: str, action: str, detail: str) -> None:
        self._conn.execute(
            "INSERT INTO audit_logs (device_id, action, detail, created_at) VALUES (?, ?, ?, ?)",
            (device_id, action, detail[:300], utc_now()),
        )


def create_handler(
    store: ScreenTimeStore,
    notifier: DeviceNotifier,
    index_path: str = INDEX_PATH,
    narrator: narrator_lib.NarrationService | None = None,
):
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, format: str, *args: Any) -> None:
            # Ringkas agar log systemd bersih
            print(f"[screentime] {self.address_string()} - {format % args}", flush=True)

        def _send_json(
            self,
            status: int,
            data: dict[str, Any],
            extra_headers: dict[str, str] | None = None,
        ) -> None:
            raw = json.dumps(data, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.send_header("Cache-Control", "no-store")
            if extra_headers:
                for k, v in extra_headers.items():
                    self.send_header(k, v)
            self.end_headers()
            self.wfile.write(raw)

        def _send_bytes(self, status: int, content_type: str, raw: bytes) -> None:
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(raw)))
            self.send_header("Cache-Control", "private, max-age=3600")
            self.end_headers()
            self.wfile.write(raw)

        def _send_html(self, path: str) -> None:
            try:
                with open(path, "rb") as fh:
                    raw = fh.read()
            except OSError:
                self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Dashboard tidak ditemukan."})
                return
            self.send_response(HTTPStatus.OK)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.send_header("Cache-Control", "no-cache")
            self.end_headers()
            self.wfile.write(raw)

        def _read_json_body(self) -> dict[str, Any]:
            length = int(self.headers.get("Content-Length", "0") or "0")
            if length <= 0:
                return {}
            if length > 2 * 1024 * 1024:
                raise ValueError("Body terlalu besar.")
            raw = self.rfile.read(length)
            if not raw:
                return {}
            parsed = json.loads(raw.decode("utf-8"))
            if not isinstance(parsed, dict):
                raise ValueError("Payload JSON harus berupa objek.")
            return parsed

        def _is_parent_authenticated(self) -> bool:
            cookie_header = self.headers.get("Cookie", "")
            if not cookie_header:
                return False
            cookie = SimpleCookie()
            cookie.load(cookie_header)
            morsel = cookie.get(SESSION_COOKIE)
            if not morsel:
                return False
            return store.verify_session_token(morsel.value)

        def _require_parent(self) -> bool:
            if not self._is_parent_authenticated():
                self._send_json(HTTPStatus.UNAUTHORIZED, {"ok": False, "error": "Sesi orang tua belum login."})
                return False
            return True

        def _require_device(self) -> dict[str, Any] | None:
            token = (self.headers.get("X-Device-Token") or "").strip()
            device = store.get_device_by_token(token)
            if not device:
                self._send_json(HTTPStatus.UNAUTHORIZED, {"ok": False, "error": "Token perangkat tidak valid."})
                return None
            return device

        def _server_url(self) -> str:
            host_header = (self.headers.get("Host") or "").strip()
            if host_header:
                return f"http://{host_header}"
            return f"http://{detect_lan_ip()}:{PORT}"

        def do_GET(self) -> None:
            parsed = urlparse(self.path)
            path = parsed.path

            if path in ("/", "/index.html"):
                self._send_html(index_path)
                return

            if path == "/api/device/narration":
                device = self._require_device()
                if not device:
                    return
                if narrator is None or not narrator.is_configured():
                    self._send_json(
                        HTTPStatus.SERVICE_UNAVAILABLE,
                        {"ok": False, "error": "Narator GetRun belum dikonfigurasi (GETRUN_API_KEY)."},
                    )
                    return
                qs = parse_qs(parsed.query)
                kind = (qs.get("kind", [""])[0] or "").strip()
                try:
                    minutes = int(qs.get("minutes", ["20"])[0])
                except ValueError:
                    minutes = 20
                if kind not in narrator_lib.NARRATION_KINDS:
                    self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": "Jenis narasi tidak dikenal."})
                    return
                mode = narrator_lib.normalize_mode(store.get_narrator_mode(device["device_id"]))
                try:
                    audio = narrator.get_clip(kind, minutes, mode)
                except narrator_lib.NarratorError as exc:
                    self._send_json(HTTPStatus.BAD_GATEWAY, {"ok": False, "error": str(exc)})
                    return
                self._send_bytes(HTTPStatus.OK, "audio/mpeg", audio)
                return

            if path == "/api/device/latest-release/apk":
                device = self._require_device()
                if not device:
                    return
                status, result = download_latest_github_apk()
                if status != HTTPStatus.OK or isinstance(result, dict):
                    self._send_json(status, result)
                    return
                apk_name, apk_bytes = result
                safe_name = os.path.basename(apk_name).replace('"', "") or "screentime-update.apk"
                self.send_response(HTTPStatus.OK)
                self.send_header("Content-Type", "application/vnd.android.package-archive")
                self.send_header("Content-Disposition", f'attachment; filename="{safe_name}"')
                self.send_header("Content-Length", str(len(apk_bytes)))
                self.end_headers()
                self.wfile.write(apk_bytes)
                return

            if path == "/api/device/latest-release":
                device = self._require_device()
                if not device:
                    return
                status, payload = fetch_latest_github_release()
                self._send_json(status, payload)
                return

            if path == "/api/health":
                self._send_json(HTTPStatus.OK, {"ok": True, "service": "screentime-control"})
                return

            if path == "/api/parent/auth-status":
                self._send_json(
                    HTTPStatus.OK,
                    {
                        "ok": True,
                        "pin_set": store.is_parent_pin_set(),
                        "authenticated": self._is_parent_authenticated(),
                        "server_url": self._server_url(),
                    },
                )
                return

            if path == "/api/parent/devices":
                if not self._require_parent():
                    return
                self._send_json(
                    HTTPStatus.OK,
                    {
                        "ok": True,
                        "devices": store.list_devices(),
                        "server_url": self._server_url(),
                        "server_time": utc_now(),
                    },
                )
                return

            parts = [p for p in path.split("/") if p]
            # GET /api/parent/devices/<id>/apps
            if len(parts) == 5 and parts[:3] == ["api", "parent", "devices"] and parts[4] == "apps":
                if not self._require_parent():
                    return
                apps = store.list_device_apps(parts[3])
                if apps is None:
                    self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Perangkat tidak ditemukan."})
                    return
                self._send_json(HTTPStatus.OK, {"ok": True, "apps": apps})
                return

            # GET /api/parent/devices/<id>/logs
            if len(parts) == 5 and parts[:3] == ["api", "parent", "devices"] and parts[4] == "logs":
                if not self._require_parent():
                    return
                self._send_json(HTTPStatus.OK, {"ok": True, "logs": store.list_logs(parts[3])})
                return

            # GET /api/parent/devices/<id>/screen-time
            if len(parts) == 5 and parts[:3] == ["api", "parent", "devices"] and parts[4] == "screen-time":
                if not self._require_parent():
                    return
                qs = parse_qs(parsed.query)
                try:
                    days = int(qs.get("days", ["7"])[0])
                except ValueError:
                    days = 7
                summary = store.get_daily_screen_time(parts[3], days=days)
                if summary is None:
                    self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Perangkat tidak ditemukan."})
                    return
                self._send_json(HTTPStatus.OK, {"ok": True, **summary})
                return

            self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Endpoint tidak ditemukan."})

        def do_POST(self) -> None:
            parsed = urlparse(self.path)
            path = parsed.path
            qs = parse_qs(parsed.query)

            try:
                body = self._read_json_body()
            except ValueError as exc:
                self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": str(exc)})
                return

            # --- Parent Auth ---
            if path == "/api/parent/setup-pin":
                if store.is_parent_pin_set():
                    self._send_json(HTTPStatus.CONFLICT, {"ok": False, "error": "PIN sudah diatur."})
                    return
                pin = str(body.get("pin") or "").strip()
                try:
                    store.set_parent_pin(pin)
                except ValueError as exc:
                    self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": str(exc)})
                    return
                token = store.create_session_token()
                self._send_json(
                    HTTPStatus.OK,
                    {"ok": True},
                    extra_headers={
                        "Set-Cookie": f"{SESSION_COOKIE}={token}; Path=/; HttpOnly; SameSite=Lax; Max-Age={SESSION_TTL_SECONDS}"
                    },
                )
                return

            if path == "/api/parent/login":
                pin = str(body.get("pin") or "").strip()
                if not store.verify_parent_pin(pin):
                    self._send_json(HTTPStatus.UNAUTHORIZED, {"ok": False, "error": "PIN orang tua salah."})
                    return
                token = store.create_session_token()
                self._send_json(
                    HTTPStatus.OK,
                    {"ok": True},
                    extra_headers={
                        "Set-Cookie": f"{SESSION_COOKIE}={token}; Path=/; HttpOnly; SameSite=Lax; Max-Age={SESSION_TTL_SECONDS}"
                    },
                )
                return

            if path == "/api/parent/logout":
                self._send_json(
                    HTTPStatus.OK,
                    {"ok": True},
                    extra_headers={"Set-Cookie": f"{SESSION_COOKIE}=; Path=/; HttpOnly; SameSite=Lax; Max-Age=0"},
                )
                return

            if path == "/api/parent/change-pin":
                if not self._require_parent():
                    return
                old_pin = str(body.get("old_pin") or "").strip()
                new_pin = str(body.get("new_pin") or "").strip()
                if not store.verify_parent_pin(old_pin):
                    self._send_json(HTTPStatus.UNAUTHORIZED, {"ok": False, "error": "PIN lama tidak cocok."})
                    return
                try:
                    store.set_parent_pin(new_pin)
                except ValueError as exc:
                    self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": str(exc)})
                    return
                self._send_json(HTTPStatus.OK, {"ok": True})
                return

            # --- Parent Pairing & Controls ---
            if path == "/api/parent/pairing-code":
                if not self._require_parent():
                    return
                info = store.create_pairing_code()
                info["server_url"] = self._server_url()
                self._send_json(HTTPStatus.OK, {"ok": True, **info})
                return

            # --- Child Device Endpoints ---
            if path == "/api/device/pair":
                paired = store.pair_device(
                    code=str(body.get("code") or ""),
                    device_id=str(body.get("device_id") or ""),
                    device_name=str(body.get("device_name") or "Perangkat Anak"),
                    child_name=str(body.get("child_name") or ""),
                    android_version=str(body.get("android_version") or ""),
                    app_version=str(body.get("app_version") or ""),
                )
                if not paired:
                    self._send_json(
                        HTTPStatus.BAD_REQUEST,
                        {"ok": False, "error": "Kode pairing salah atau sudah kedaluwarsa."},
                    )
                    return
                self._send_json(HTTPStatus.OK, {"ok": True, **paired})
                return

            if path == "/api/device/sync":
                device = self._require_device()
                if not device:
                    return
                device_id = device["device_id"]
                wait_sec = 0
                if "wait" in qs:
                    try:
                        wait_sec = max(0, min(MAX_WAIT_SECONDS, int(qs["wait"][0])))
                    except ValueError:
                        wait_sec = 0

                known_policy = body.get("known_policy_version")
                store.update_device_heartbeat(device_id, body)

                before_ver = notifier.current_version(device_id)
                sync_data = store.get_sync_payload(device_id)
                has_immediate_work = bool(sync_data["commands"]) or (
                    known_policy is not None and int(known_policy) != int(sync_data["policy_version"])
                )

                if wait_sec > 0 and not has_immediate_work:
                    notifier.wait_for_change(device_id, before_ver, float(wait_sec))
                    sync_data = store.get_sync_payload(device_id)
                    store.update_device_heartbeat(device_id, body)

                if narrator is not None:
                    sync_data["narrator_version"] = narrator.version(sync_data.get("narrator_mode", "name"))
                    sync_data["narrator_ready"] = narrator.is_configured()
                self._send_json(HTTPStatus.OK, {"ok": True, **sync_data})
                return

            if path == "/api/device/apps":
                device = self._require_device()
                if not device:
                    return
                apps = body.get("apps")
                if not isinstance(apps, list):
                    self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": "Field apps harus array."})
                    return
                count = store.replace_device_apps(device["device_id"], apps)
                self._send_json(HTTPStatus.OK, {"ok": True, "count": count})
                return

            parts = [p for p in path.split("/") if p]

            # POST /api/device/commands/<id>/ack
            if len(parts) == 5 and parts[:3] == ["api", "device", "commands"] and parts[4] == "ack":
                device = self._require_device()
                if not device:
                    return
                try:
                    cmd_id = int(parts[3])
                except ValueError:
                    self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": "ID perintah tidak valid."})
                    return
                ok = store.ack_command(
                    device["device_id"],
                    cmd_id,
                    str(body.get("status") or "acked"),
                    str(body.get("message") or ""),
                )
                self._send_json(HTTPStatus.OK, {"ok": ok})
                return

            # Parent device-specific actions: /api/parent/devices/<id>/...
            if len(parts) >= 5 and parts[:3] == ["api", "parent", "devices"]:
                if not self._require_parent():
                    return
                device_id = parts[3]
                action = "/".join(parts[4:])

                if action == "rename":
                    ok = store.rename_device(
                        device_id,
                        str(body.get("device_name") or ""),
                        str(body.get("child_name") or ""),
                    )
                    if not ok:
                        self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Perangkat tidak ditemukan."})
                        return
                    self._send_json(HTTPStatus.OK, {"ok": True})
                    return

                if action == "lock-screen":
                    cmd = store.enqueue_command(
                        device_id,
                        "LOCK_SCREEN",
                        {"announce": bool(body.get("announce", True))},
                        "Perintah kunci layar jarak jauh dikirim",
                    )
                    if not cmd:
                        self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Perangkat tidak ditemukan."})
                        return
                    notifier.notify(device_id)
                    self._send_json(HTTPStatus.OK, {"ok": True, "command": cmd})
                    return

                if action == "timer/start":
                    try:
                        minutes = int(body.get("minutes", 20))
                    except (TypeError, ValueError):
                        minutes = 0
                    if minutes not in ALLOWED_TIMER_MINUTES:
                        self._send_json(
                            HTTPStatus.BAD_REQUEST,
                            {"ok": False, "error": "Pilihan durasi hanya 10, 20, 30, 40, 50, atau 60 menit."},
                        )
                        return
                    user_name = str(body.get("user_name") or "").strip()
                    cmd = store.enqueue_command(
                        device_id,
                        "START_TIMER",
                        {"minutes": minutes, "user_name": user_name},
                        f"Mulai timer jarak jauh {minutes} menit" + (f" ({user_name})" if user_name else ""),
                    )
                    if not cmd:
                        self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Perangkat tidak ditemukan."})
                        return
                    notifier.notify(device_id)
                    self._send_json(HTTPStatus.OK, {"ok": True, "command": cmd})
                    return

                if action == "timer/stop":
                    cmd = store.enqueue_command(
                        device_id,
                        "STOP_TIMER",
                        {},
                        "Hentikan timer dari jarak jauh",
                    )
                    if not cmd:
                        self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Perangkat tidak ditemukan."})
                        return
                    notifier.notify(device_id)
                    self._send_json(HTTPStatus.OK, {"ok": True, "command": cmd})
                    return

                if action == "refresh-apps":
                    cmd = store.enqueue_command(
                        device_id,
                        "REFRESH_APPS",
                        {},
                        "Minta sinkronisasi daftar aplikasi terpasang",
                    )
                    if not cmd:
                        self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Perangkat tidak ditemukan."})
                        return
                    notifier.notify(device_id)
                    self._send_json(HTTPStatus.OK, {"ok": True, "command": cmd})
                    return

                if action == "apps/toggle":
                    pkg = str(body.get("package_name") or "").strip()
                    locked = bool(body.get("locked", True))
                    updated = store.toggle_locked_package(device_id, pkg, locked)
                    if not updated:
                        self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Perangkat atau package tidak valid."})
                        return
                    notifier.notify(device_id)
                    self._send_json(HTTPStatus.OK, {"ok": True, **updated})
                    return

                if action == "narrator":
                    mode = str(body.get("mode") or "").strip()
                    try:
                        saved_mode = store.set_narrator_mode(device_id, mode)
                    except ValueError as exc:
                        self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": str(exc)})
                        return
                    if saved_mode is None:
                        self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Perangkat tidak ditemukan."})
                        return
                    if narrator is not None:
                        narrator.prewarm([saved_mode])
                    notifier.notify(device_id)
                    self._send_json(
                        HTTPStatus.OK,
                        {
                            "ok": True,
                            "narrator_mode": saved_mode,
                            "narrator_ready": bool(narrator and narrator.is_configured()),
                        },
                    )
                    return

                if action == "daily-limit":
                    try:
                        hours = float(body.get("daily_limit_hours"))
                    except (TypeError, ValueError):
                        self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": "Nilai jam tidak valid."})
                        return
                    try:
                        saved = store.set_daily_limit_hours(device_id, hours)
                    except ValueError as exc:
                        self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": str(exc)})
                        return
                    if saved is None:
                        self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Perangkat tidak ditemukan."})
                        return
                    notifier.notify(device_id)
                    summary = store.get_daily_screen_time(device_id, days=7)
                    self._send_json(HTTPStatus.OK, {"ok": True, **(summary or {"daily_limit_hours": saved})})
                    return

            self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Endpoint tidak ditemukan."})

        def do_PUT(self) -> None:
            parsed = urlparse(self.path)
            parts = [p for p in parsed.path.split("/") if p]
            try:
                body = self._read_json_body()
            except ValueError as exc:
                self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": str(exc)})
                return

            if len(parts) == 5 and parts[:3] == ["api", "parent", "devices"] and parts[4] == "locked-apps":
                if not self._require_parent():
                    return
                device_id = parts[3]
                pkgs = body.get("locked_packages")
                if not isinstance(pkgs, list):
                    self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": "locked_packages harus array."})
                    return
                updated = store.set_locked_packages(device_id, [str(p) for p in pkgs])
                if not updated:
                    self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Perangkat tidak ditemukan."})
                    return
                notifier.notify(device_id)
                self._send_json(HTTPStatus.OK, {"ok": True, **updated})
                return

            self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Endpoint tidak ditemukan."})

        def do_DELETE(self) -> None:
            parsed = urlparse(self.path)
            parts = [p for p in parsed.path.split("/") if p]
            if len(parts) == 4 and parts[:3] == ["api", "parent", "devices"]:
                if not self._require_parent():
                    return
                ok = store.delete_device(parts[3])
                if not ok:
                    self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Perangkat tidak ditemukan."})
                    return
                self._send_json(HTTPStatus.OK, {"ok": True})
                return
            self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Endpoint tidak ditemukan."})

    return Handler


def main() -> None:
    store = ScreenTimeStore(DB_PATH)
    notifier = DeviceNotifier()
    narrator = narrator_lib.NarrationService(
        os.path.join(DATA_DIR, "narration"), os.path.join(BASE_DIR, ".env")
    )
    narrator.prewarm(store.list_narrator_modes() or [narrator_lib.DEFAULT_NARRATOR_MODE])
    server = ThreadingHTTPServer((HOST, PORT), create_handler(store, notifier, INDEX_PATH, narrator))
    state = "aktif" if narrator.is_configured() else "nonaktif (isi GETRUN_API_KEY di server/.env)"
    print(f"[screentime] Narator GetRun {state}, suara: {narrator.voice()}", flush=True)
    print(f"[screentime] Parent Control Server listening on http://{HOST}:{PORT} (DB: {DB_PATH})", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
        store.close()


if __name__ == "__main__":
    main()
