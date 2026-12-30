#!/usr/bin/env python3
"""Integration tests for ScreenTime Parent Control Server."""

from __future__ import annotations

import json
import os
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from http.cookiejar import CookieJar
from http.server import ThreadingHTTPServer

import server as st_server


class ScreenTimeServerTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmpdir = tempfile.TemporaryDirectory()
        self.db_path = os.path.join(self.tmpdir.name, "test.db")
        self.store = st_server.ScreenTimeStore(self.db_path)
        self.notifier = st_server.DeviceNotifier()
        self.httpd = ThreadingHTTPServer(
            ("127.0.0.1", 0),
            st_server.create_handler(self.store, self.notifier, st_server.INDEX_PATH),
        )
        self.port = self.httpd.server_address[1]
        self.base_url = f"http://127.0.0.1:{self.port}"
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()

        self.cookies = CookieJar()
        self.parent_opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.cookies))

    def tearDown(self) -> None:
        self.httpd.shutdown()
        self.httpd.server_close()
        self.store.close()
        self.tmpdir.cleanup()

    def _req(
        self,
        path: str,
        method: str = "GET",
        body: dict | None = None,
        headers: dict | None = None,
        use_parent: bool = True,
    ) -> tuple[int, dict]:
        raw = json.dumps(body).encode("utf-8") if body is not None else None
        req = urllib.request.Request(
            f"{self.base_url}{path}",
            data=raw,
            method=method,
            headers={"Content-Type": "application/json", **(headers or {})},
        )
        opener = self.parent_opener if use_parent else urllib.request.build_opener()
        try:
            with opener.open(req, timeout=10) as resp:
                return resp.status, json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as err:
            return err.code, json.loads(err.read().decode("utf-8"))

    def test_full_parent_and_child_remote_control_flow(self) -> None:
        # 1. Parent auth required before login
        code, _ = self._req("/api/parent/devices")
        self.assertEqual(code, 401)

        # 2. Setup parent PIN
        code, res = self._req("/api/parent/setup-pin", "POST", {"pin": "1234"})
        self.assertEqual(code, 200)
        self.assertTrue(res["ok"])

        # 3. Generate pairing code
        code, pair_res = self._req("/api/parent/pairing-code", "POST", {})
        self.assertEqual(code, 200)
        pair_code = pair_res["code"]
        self.assertEqual(len(pair_code), 6)

        # 4. Child device pairs using code
        code, child = self._req(
            "/api/device/pair",
            "POST",
            {
                "code": pair_code,
                "device_id": "tab-anak-01",
                "device_name": "Galaxy Tab Anak",
                "child_name": "Zaki",
                "android_version": "14",
                "app_version": "1.1.0",
            },
            use_parent=False,
        )
        self.assertEqual(code, 200)
        device_token = child["device_token"]
        self.assertTrue(device_token)

        # Pairing code cannot be reused
        code, _ = self._req(
            "/api/device/pair",
            "POST",
            {"code": pair_code, "device_id": "other-dev", "device_name": "Other"},
            use_parent=False,
        )
        self.assertEqual(code, 400)

        dev_headers = {"X-Device-Token": device_token}

        # 5. Child uploads installed apps
        code, apps_up = self._req(
            "/api/device/apps",
            "POST",
            {
                "apps": [
                    {"package_name": "com.google.android.youtube", "app_label": "YouTube", "is_system": False},
                    {"package_name": "com.roblox.client", "app_label": "Roblox", "is_system": False},
                ]
            },
            headers=dev_headers,
            use_parent=False,
        )
        self.assertEqual(code, 200)
        self.assertEqual(apps_up["count"], 2)

        # 6. Long-poll sync wakes up immediately when parent sends LOCK_SCREEN + locks YouTube
        sync_holder: dict = {}

        def child_long_poll() -> None:
            t0 = time.monotonic()
            st, data = self._req(
                "/api/device/sync?wait=5",
                "POST",
                {
                    "device_admin_active": True,
                    "accessibility_active": True,
                    "battery_pct": 82,
                    "foreground_package": "com.google.android.youtube",
                    "foreground_app_label": "YouTube",
                    "known_policy_version": 1,
                },
                headers=dev_headers,
                use_parent=False,
            )
            sync_holder["elapsed"] = time.monotonic() - t0
            sync_holder["status"] = st
            sync_holder["data"] = data

        t = threading.Thread(target=child_long_poll)
        t.start()
        time.sleep(0.15)

        code, toggle = self._req(
            "/api/parent/devices/tab-anak-01/apps/toggle",
            "POST",
            {"package_name": "com.google.android.youtube", "locked": True},
        )
        self.assertEqual(code, 200)
        self.assertEqual(toggle["locked_packages"], ["com.google.android.youtube"])

        t.join(timeout=4)
        self.assertEqual(sync_holder["status"], 200)
        self.assertLess(sync_holder["elapsed"], 2.0)
        self.assertEqual(sync_holder["data"]["locked_packages"], ["com.google.android.youtube"])

        # 7. Parent sends remote LOCK_SCREEN and START_TIMER
        code, lock_cmd = self._req("/api/parent/devices/tab-anak-01/lock-screen", "POST", {})
        self.assertEqual(code, 200)
        cmd_id = lock_cmd["command"]["id"]

        code, sync2 = self._req(
            "/api/device/sync",
            "POST",
            {"known_policy_version": toggle["policy_version"]},
            headers=dev_headers,
            use_parent=False,
        )
        self.assertEqual(code, 200)
        self.assertEqual(len(sync2["commands"]), 1)
        self.assertEqual(sync2["commands"][0]["type"], "LOCK_SCREEN")

        # Child acknowledges command
        code, ack = self._req(
            f"/api/device/commands/{cmd_id}/ack",
            "POST",
            {"status": "acked", "message": "Layar dikunci"},
            headers=dev_headers,
            use_parent=False,
        )
        self.assertEqual(code, 200)
        self.assertTrue(ack["ok"])

        # Command queue now empty
        code, sync3 = self._req(
            "/api/device/sync",
            "POST",
            {"known_policy_version": toggle["policy_version"]},
            headers=dev_headers,
            use_parent=False,
        )
        self.assertEqual(sync3["commands"], [])

        # 8. Daily screen time limit & chart status (no enforcement command queued)
        code, bad_limit = self._req(
            "/api/parent/devices/tab-anak-01/daily-limit",
            "POST",
            {"daily_limit_hours": 0.1},
        )
        self.assertEqual(code, 400)

        code, set_limit = self._req(
            "/api/parent/devices/tab-anak-01/daily-limit",
            "POST",
            {"daily_limit_hours": 1.0},
        )
        self.assertEqual(code, 200)
        self.assertEqual(set_limit["daily_limit_hours"], 1.0)
        self.assertEqual(len(set_limit["days"]), 7)
        self.assertEqual(set_limit["today_status"], "normal")

        # Simulate timer history via START_TIMER & STOP_TIMER reaching >= 80% (50m = 3000s of 3600s) then >= 100%
        now_ts = st_server.utc_now()
        with self.store._lock:
            self.store._conn.execute(
                """
                INSERT INTO commands (device_id, command_type, payload_json, status, created_at, acked_at)
                VALUES (?, 'START_TIMER', '{"minutes": 60}', 'acked', ?, ?)
                """,
                ("tab-anak-01", now_ts - 4000, now_ts - 4000),
            )
            self.store._conn.execute(
                """
                INSERT INTO commands (device_id, command_type, payload_json, status, created_at, acked_at)
                VALUES (?, 'STOP_TIMER', '{}', 'acked', ?, ?)
                """,
                ("tab-anak-01", now_ts - 1000, now_ts - 1000),
            )
            self.store._conn.commit()

        code, warn_chart = self._req("/api/parent/devices/tab-anak-01/screen-time?days=7")
        self.assertEqual(code, 200)
        self.assertEqual(warn_chart["today_status"], "warning")
        self.assertEqual(warn_chart["days"][-1]["status"], "warning")

        with self.store._lock:
            self.store._conn.execute(
                """
                INSERT INTO commands (device_id, command_type, payload_json, status, created_at, acked_at)
                VALUES (?, 'START_TIMER', '{"minutes": 15}', 'acked', ?, ?)
                """,
                ("tab-anak-01", now_ts - 900, now_ts - 900),
            )
            self.store._conn.commit()

        code, reached_chart = self._req("/api/parent/devices/tab-anak-01/screen-time?days=7")
        self.assertEqual(code, 200)
        self.assertEqual(reached_chart["today_status"], "reached")
        self.assertEqual(len(reached_chart["days"][-1]["sessions"]), 2)

        # Verify no automatic LOCK_SCREEN/STOP_TIMER command was queued
        code, sync4 = self._req(
            "/api/device/sync",
            "POST",
            {"known_policy_version": toggle["policy_version"], "timer_running": True},
            headers=dev_headers,
            use_parent=False,
        )
        self.assertEqual(code, 200)
        self.assertEqual(sync4["commands"], [])

        # 9. Narrator mode (sebut nama Rara / tanpa nama) tersimpan & ikut di payload sync
        code, _ = self._req("/api/parent/devices/tab-anak-01/timer/start", "POST", {"minutes": 15})
        self.assertEqual(code, 400)
        code, _ = self._req("/api/parent/devices/tab-anak-01/timer/start", "POST", {"minutes": 30})
        self.assertEqual(code, 200)
        self.assertEqual(sync4["narrator_mode"], "name")
        code, _ = self._req("/api/parent/devices/tab-anak-01/narrator", "POST", {"mode": "salah"})
        self.assertEqual(code, 400)
        code, nar = self._req("/api/parent/devices/tab-anak-01/narrator", "POST", {"mode": "none"})
        self.assertEqual(code, 200)
        self.assertEqual(nar["narrator_mode"], "none")
        code, sync5 = self._req(
            "/api/device/sync", "POST", {"known_policy_version": toggle["policy_version"]},
            headers=dev_headers, use_parent=False,
        )
        self.assertEqual(sync5["narrator_mode"], "none")

        # Tanpa GETRUN_API_KEY endpoint audio menjawab 503 (aplikasi memakai suara bawaan tablet)
        code, _ = self._req("/api/device/narration?kind=time_up", headers=dev_headers, use_parent=False)
        self.assertEqual(code, 503)


class NarratorTest(unittest.TestCase):
    def test_narration_text_with_and_without_name(self) -> None:
        import narrator

        self.assertEqual(
            narrator.narration_text("start", 20, "name"),
            "Halo Rara, waktu bermainnya dimulai ya, selama 20 menit. Selamat bermain!",
        )
        self.assertEqual(
            narrator.narration_text("start", 20, "none"),
            "Halo, waktu bermainnya dimulai ya, selama 20 menit. Selamat bermain!",
        )
        self.assertEqual(
            narrator.narration_text("five_minutes", 5, "name"),
            "Halo Rara, waktu bermainnya tinggal 5 menit lagi ya.",
        )
        self.assertEqual(
            narrator.narration_text("time_up", 1, "none"),
            "Waktu kamu sudah habis ya. Yuk istirahat dulu.",
        )
        self.assertNotIn("1 menit lagi", narrator.narration_text("five_minutes", 5, "none"))

    def test_clip_is_generated_once_then_served_from_cache(self) -> None:
        import narrator

        with tempfile.TemporaryDirectory() as tmp:
            env_path = os.path.join(tmp, ".env")
            with open(env_path, "w", encoding="utf-8") as fh:
                fh.write("GETRUN_API_KEY=test-key\nGETRUN_VOICE=Achernar\n")
            service = narrator.NarrationService(os.path.join(tmp, "cache"), env_path)
            calls: list[str] = []

            def fake_generate(text: str) -> bytes:
                calls.append(text)
                return b"ID3-fake-mp3"

            service._generate = fake_generate  # type: ignore[method-assign]
            self.assertTrue(service.is_configured())
            self.assertEqual(service.get_clip("start", 20, "name"), b"ID3-fake-mp3")
            self.assertEqual(service.get_clip("start", 20, "name"), b"ID3-fake-mp3")
            service.get_clip("start", 20, "none")
            self.assertEqual(len(calls), 2)
            self.assertNotEqual(service.version("name"), service.version("none"))

    def test_missing_api_key_is_not_configured(self) -> None:
        import narrator

        with tempfile.TemporaryDirectory() as tmp:
            service = narrator.NarrationService(os.path.join(tmp, "cache"), os.path.join(tmp, ".env"))
            if "GETRUN_API_KEY" not in os.environ:
                self.assertFalse(service.is_configured())
                with self.assertRaises(narrator.NarratorError):
                    service._generate("tes")


if __name__ == "__main__":
    unittest.main()
