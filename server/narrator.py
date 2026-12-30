#!/usr/bin/env python3
"""
Narator suara ramah anak untuk ScreenTime Monitoring.

Owner's decision (2026-12-30): semua suara narator memakai GetRun
`google/gemini-3-8-flash-lite-tts` (https://getrun.id/docs). API key disimpan di
`server/.env` (variabel GETRUN_API_KEY) pada mini server dan TIDAK PERNAH dikirim ke
aplikasi Android: server membuat audio MP3, menyimpannya di cache, lalu aplikasi
mengunduh klip jadi lewat endpoint /api/device/narration.

Dua opsi narasi (per perangkat, diatur dari dashboard):
  - "name": menyebut nama Rara  ("Halo Rara, ...")
  - "none": tanpa menyebut nama ("Halo, ...")
"""

from __future__ import annotations

import hashlib
import json
import os
import threading
import time
import urllib.error
import urllib.request
from typing import Any

GETRUN_BASE_URL = "https://getrun.id/v1"
TTS_MODEL = "google/gemini-3-8-flash-lite-tts"
# Owner's decision (2026-12-30): "Achernar" (karakter lembut/soft) dipilih sebagai suara paling
# ramah untuk anak kecil; bisa diganti lewat GETRUN_VOICE di .env tanpa ubah kode.
DEFAULT_VOICE = "Achernar"
CHILD_NAME = "Rara"
NARRATION_STYLE = (
    "Warm, cheerful and gentle, like a kind older sister talking to a young child. "
    "Speak clear Indonesian at a relaxed, slightly slow pace with a friendly smile in the voice."
)
NARRATOR_MODES = ("name", "none")
DEFAULT_NARRATOR_MODE = "name"
NARRATION_KINDS = ("start", "five_minutes", "time_up")
# Klip yang dibuat lebih dulu agar saat dipakai anak sudah siap (menit timer umum).
PREWARM_START_MINUTES = (1, 10, 20, 30, 40, 50, 60)
TEXT_REVISION = "1"
POLL_INTERVAL_SECONDS = 2.0
POLL_TIMEOUT_SECONDS = 90.0


class NarratorError(Exception):
    """Gagal membuat atau mengambil klip narasi."""


def load_env_file(path: str) -> dict[str, str]:
    values: dict[str, str] = {}
    try:
        with open(path, "r", encoding="utf-8") as fh:
            for raw in fh:
                line = raw.strip()
                if not line or line.startswith("#") or "=" not in line:
                    continue
                key, _, value = line.partition("=")
                values[key.strip()] = value.strip().strip('"').strip("'")
    except OSError:
        pass
    return values


def narration_text(kind: str, minutes: int, mode: str) -> str:
    """Teks narasi; harus sejalan dengan NarrationMessages.kt (fallback TTS bawaan Android)."""
    use_name = mode == "name"
    if kind == "start":
        if use_name:
            return f"Halo {CHILD_NAME}, waktu bermainnya dimulai ya, selama {minutes} menit. Selamat bermain!"
        return f"Halo, waktu bermainnya dimulai ya, selama {minutes} menit. Selamat bermain!"
    if kind == "five_minutes":
        if use_name:
            return f"Halo {CHILD_NAME}, waktu bermainnya tinggal 5 menit lagi ya."
        return "Halo, waktu bermainnya tinggal 5 menit lagi ya."
    if kind == "time_up":
        if use_name:
            return f"{CHILD_NAME}, waktu kamu sudah habis ya. Yuk istirahat dulu."
        return "Waktu kamu sudah habis ya. Yuk istirahat dulu."
    raise ValueError("Jenis narasi tidak dikenal.")


def normalize_mode(mode: str | None) -> str:
    return mode if mode in NARRATOR_MODES else DEFAULT_NARRATOR_MODE


class NarrationService:
    def __init__(self, cache_dir: str, env_path: str) -> None:
        self.cache_dir = cache_dir
        self.env_path = env_path
        self._lock = threading.Lock()
        self._key_locks: dict[str, threading.Lock] = {}
        os.makedirs(cache_dir, exist_ok=True)

    # --- Konfigurasi (dibaca tiap panggilan agar edit .env langsung berlaku) ---

    def _config(self) -> dict[str, str]:
        file_env = load_env_file(self.env_path)
        return {
            "api_key": (file_env.get("GETRUN_API_KEY") or os.environ.get("GETRUN_API_KEY") or "").strip(),
            "voice": (file_env.get("GETRUN_VOICE") or os.environ.get("GETRUN_VOICE") or DEFAULT_VOICE).strip(),
        }

    def is_configured(self) -> bool:
        return bool(self._config()["api_key"])

    def voice(self) -> str:
        return self._config()["voice"]

    def version(self, mode: str) -> str:
        """Berubah bila suara/teks berubah sehingga aplikasi mengunduh ulang klip."""
        mode = normalize_mode(mode)
        texts = "|".join(narration_text(k, 20, mode) for k in NARRATION_KINDS)
        raw = f"{TEXT_REVISION}|{self.voice()}|{TTS_MODEL}|{texts}"
        return hashlib.sha1(raw.encode("utf-8")).hexdigest()[:10]

    # --- Pembuatan & cache klip ---

    def _cache_path(self, text: str) -> str:
        raw = f"{TTS_MODEL}|{self.voice()}|{NARRATION_STYLE}|{text}"
        return os.path.join(self.cache_dir, hashlib.sha1(raw.encode("utf-8")).hexdigest() + ".mp3")

    def get_clip(self, kind: str, minutes: int, mode: str) -> bytes:
        if kind not in NARRATION_KINDS:
            raise NarratorError("Jenis narasi tidak dikenal.")
        minutes = max(1, min(1440, int(minutes)))
        text = narration_text(kind, minutes, normalize_mode(mode))
        path = self._cache_path(text)
        cached = self._read_cache(path)
        if cached:
            return cached
        with self._lock:
            key_lock = self._key_locks.setdefault(path, threading.Lock())
        with key_lock:
            cached = self._read_cache(path)
            if cached:
                return cached
            audio = self._generate(text)
            tmp_path = path + ".tmp"
            with open(tmp_path, "wb") as fh:
                fh.write(audio)
            os.replace(tmp_path, path)
            return audio

    @staticmethod
    def _read_cache(path: str) -> bytes | None:
        try:
            with open(path, "rb") as fh:
                data = fh.read()
            return data or None
        except OSError:
            return None

    def prewarm(self, modes: list[str] | tuple[str, ...]) -> None:
        """Buat klip umum di latar belakang (abaikan error; akan dicoba lagi saat diminta)."""
        if not self.is_configured():
            return

        def worker() -> None:
            for mode in dict.fromkeys(normalize_mode(m) for m in modes):
                jobs = [("start", m) for m in PREWARM_START_MINUTES] + [("five_minutes", 5), ("time_up", 0)]
                for kind, minutes in jobs:
                    try:
                        self.get_clip(kind, minutes or 1, mode)
                    except Exception as exc:  # noqa: BLE001
                        print(f"[narrator] prewarm {kind}/{mode} gagal: {exc}", flush=True)

        threading.Thread(target=worker, name="narrator-prewarm", daemon=True).start()

    # --- Klien GetRun ---

    def _request(self, method: str, url: str, api_key: str, body: dict[str, Any] | None = None,
                 idempotency_key: str | None = None) -> dict[str, Any]:
        headers = {"Authorization": f"Bearer {api_key}", "Accept": "application/json"}
        data = None
        if body is not None:
            data = json.dumps(body).encode("utf-8")
            headers["Content-Type"] = "application/json"
        if idempotency_key:
            headers["Idempotency-Key"] = idempotency_key
        req = urllib.request.Request(url, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                return json.loads(resp.read().decode("utf-8") or "{}")
        except urllib.error.HTTPError as exc:
            detail = ""
            try:
                err = json.loads(exc.read().decode("utf-8")).get("error", {})
                detail = f"{err.get('code', '')}: {err.get('message', '')}".strip(": ")
            except Exception:  # noqa: BLE001
                pass
            raise NarratorError(f"GetRun HTTP {exc.code} {detail}".strip()) from exc
        except (urllib.error.URLError, TimeoutError, ValueError) as exc:
            raise NarratorError(f"GetRun tidak dapat dihubungi: {exc}") from exc

    def _generate(self, text: str) -> bytes:
        cfg = self._config()
        if not cfg["api_key"]:
            raise NarratorError("GETRUN_API_KEY belum diisi di server/.env.")
        payload = {
            "model": TTS_MODEL,
            "input": {
                "speakers": [{"speaker_id": "Speaker 1", "voice_name": cfg["voice"]}],
                "temperature": 0.8,
                "filler_words": False,
                "dialogue_turns": [{"speaker_id": "Speaker 1", "text": text, "style": NARRATION_STYLE}],
            },
        }
        idem = "st-" + hashlib.sha1(f"{cfg['voice']}|{text}|{int(time.time() // 3600)}".encode()).hexdigest()
        task = self._request("POST", f"{GETRUN_BASE_URL}/tasks", cfg["api_key"], payload, idem)
        task_id = task.get("task_id") or task.get("id")
        if not task_id:
            raise NarratorError("Respons GetRun tidak berisi task_id.")

        deadline = time.time() + POLL_TIMEOUT_SECONDS
        result = task
        while True:
            status = str(result.get("status") or "")
            if status == "succeeded":
                break
            if status in ("failed", "cancelled"):
                err = result.get("error") or {}
                raise NarratorError(f"Task TTS {status}: {err.get('message', '') if isinstance(err, dict) else err}")
            if time.time() > deadline:
                raise NarratorError("Task TTS melewati batas waktu.")
            time.sleep(POLL_INTERVAL_SECONDS)
            result = self._request("GET", f"{GETRUN_BASE_URL}/tasks/{task_id}", cfg["api_key"])

        urls = (result.get("output") or {}).get("urls") or []
        if not urls:
            raise NarratorError("Hasil task TTS tidak berisi URL audio.")
        audio_url = urls[0]
        try:
            dl_req = urllib.request.Request(audio_url)
            if "getrun.id" in audio_url or "getcore.id" in audio_url:
                dl_req.add_header("Authorization", f"Bearer {cfg['api_key']}")
            with urllib.request.urlopen(dl_req, timeout=60) as resp:
                audio = resp.read()
        except urllib.error.HTTPError as exc:
            raise NarratorError(f"Gagal mengunduh audio TTS ({audio_url}): HTTP {exc.code}") from exc
        except (urllib.error.URLError, TimeoutError) as exc:
            raise NarratorError(f"Gagal mengunduh audio TTS: {exc}") from exc
        if not audio:
            raise NarratorError("Audio TTS kosong.")
        return audio
