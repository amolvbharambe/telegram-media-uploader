import gzip
import json
import sys
import time
import unittest
from pathlib import Path
from unittest.mock import patch
from fastapi.testclient import TestClient

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from app import db
from app.config import save_config, load_config
from app.main import app
from app.telegram_client import merge_cloud_sync_payloads


class _DummyResp:
    def __init__(self, json_data=None, content=b"", status_code=200):
        self._json = json_data
        self.content = content
        self.status_code = status_code
        self.ok = 200 <= status_code < 300

    def json(self):
        return self._json


class TestCloudSync(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        await db.init_db()
        self.client = TestClient(app)
        self._orig_cfg = load_config()

    async def asyncTearDown(self):
        save_config({
            "bot_token": self._orig_cfg.get("bot_token"),
            "sync_channel_id": self._orig_cfg.get("sync_channel_id", ""),
        })

    def test_merge_respects_timestamps_hidden_migrations_and_no_secrets(self):
        local = {
            "version": 1,
            "dialogs": [
                {"id": "-12345", "title": "Old Basic", "type": "group", "updated_at": 1700000000},  # seconds
                {"id": "-100222", "title": "-100222", "type": "group", "updated_at": 1700000005000},
                {"id": "-100333", "title": "Stale Active", "type": "group", "updated_at": 1700000001000},
                {"id": "-100444", "title": "Re-added Group", "type": "group", "updated_at": 1700000010000},
            ],
            "hidden_dialogs": [],
            "migrations": [
                {"old_id": "-12345", "new_id": "-100999", "title": "Migrated Super", "updated_at": 1700000002},
            ],
            "completed_files": [
                {"file_name": "clip.mp4", "file_size": 5000, "target_chat": "-12345", "message_id": 11, "bot_token": "MUST_DROP"},
            ],
        }
        remote = {
            "version": 1,
            "dialogs": [
                {"id": "-100222", "title": "Real Group Title", "type": "group", "updated_at": 1700000002000},
            ],
            "hidden_dialogs": [
                {"id": "-100333", "updated_at": 1700000005000},  # newer hide wins over stale active
                {"id": "-100444", "updated_at": 1700000002000},  # older hide loses to re-add
            ],
            "migrations": [],
            "completed_files": [
                {"file_name": "android.jpg", "file_size": 2500, "target_chat": "-100999", "message_id": 22},
            ],
        }

        merged, needs_upload = merge_cloud_sync_payloads(local, remote)
        self.assertTrue(needs_upload)
        active_ids = {d["id"]: d for d in merged["dialogs"]}
        hidden_ids = {h["id"] for h in merged["hidden_dialogs"]}

        self.assertIn("-100999", active_ids)
        self.assertNotIn("-12345", active_ids)
        self.assertEqual(active_ids["-100222"]["title"], "Real Group Title")
        self.assertIn("-100333", hidden_ids)
        self.assertNotIn("-100333", active_ids)
        self.assertIn("-100444", active_ids)
        self.assertNotIn("-100444", hidden_ids)

        # Remapped completed files and zero secrets leaked
        files_map = {(f["target_chat"], f["file_name"]): f for f in merged["completed_files"]}
        self.assertIn(("-100999", "clip.mp4"), files_map)
        self.assertIn(("-100999", "android.jpg"), files_map)
        serialized = json.dumps(merged)
        self.assertNotIn("MUST_DROP", serialized)
        self.assertNotIn("bot_token", serialized)

        # Second merge against exact merged payload skips re-upload
        merged2, needs_upload2 = merge_cloud_sync_payloads(merged, merged)
        self.assertFalse(needs_upload2)
        self.assertEqual(len(merged2["dialogs"]), len(merged["dialogs"]))

    async def test_db_synced_files_visible_in_duplicate_lookup(self):
        await db.apply_cloud_sync_snapshot({
            "dialogs": [{"id": "-100777", "title": "Cloud Synced Chat", "type": "group", "updated_at": int(time.time() * 1000)}],
            "hidden_dialogs": [],
            "migrations": [],
            "completed_files": [
                {"file_name": "phone_upload.mov", "file_size": 987654, "original_file_size": 987654, "target_chat": "-100777", "message_id": 88, "completed_at": "2026-12-09T10:00:00Z"}
            ],
        })
        known = await db.get_known_dialogs()
        self.assertTrue(any(d["id"] == "-100777" and d["title"] == "Cloud Synced Chat" for d in known))
        completed = await db.get_completed_tasks_by_chat("-100777")
        self.assertTrue(any(c["file_name"] == "phone_upload.mov" and c["file_size"] == 987654 for c in completed))

    def test_cloud_sync_api_upload_pin_and_skip_when_unchanged(self):
        save_config({"bot_token": "999999:FAKE_TOKEN_FOR_TEST", "sync_channel_id": ""})
        pinned_state = {"doc_bytes": None, "pinned_msg_ids": []}

        def fake_get(url, params=None, timeout=10):
            if url.endswith("/getChat"):
                pinned_msg = None
                if pinned_state["doc_bytes"] is not None:
                    pinned_msg = {
                        "message_id": pinned_state["pinned_msg_ids"][-1],
                        "document": {"file_id": "FILE_SYNC_1", "file_name": "telegram_uploader_sync.json.gz"},
                    }
                return _DummyResp({"ok": True, "result": {"id": -100555111, "title": "Private Sync", "pinned_message": pinned_msg}})
            if url.endswith("/getFile"):
                return _DummyResp({"ok": True, "result": {"file_path": "documents/sync.json.gz"}})
            if "/file/bot" in url:
                return _DummyResp(content=pinned_state["doc_bytes"])
            return _DummyResp({"ok": False}, status_code=404)

        def fake_post(url, data=None, files=None, json=None, timeout=10):
            if url.endswith("/sendDocument"):
                _, file_bytes, _ = files["document"]
                pinned_state["doc_bytes"] = file_bytes
                msg_id = 100 + len(pinned_state["pinned_msg_ids"]) + 1
                return _DummyResp({"ok": True, "result": {"message_id": msg_id}})
            if url.endswith("/pinChatMessage"):
                self.assertTrue(json["disable_notification"])
                pinned_state["pinned_msg_ids"].append(json["message_id"])
                return _DummyResp({"ok": True, "result": True})
            return _DummyResp({"ok": False}, status_code=404)

        with patch("requests.get", side_effect=fake_get), patch("requests.post", side_effect=fake_post):
            res1 = self.client.post("/api/cloud-sync", json={"sync_channel_id": "-100555111"})
            self.assertEqual(res1.status_code, 200)
            body1 = res1.json()
            self.assertTrue(body1["success"])
            self.assertTrue(body1["uploaded"])
            self.assertEqual(len(pinned_state["pinned_msg_ids"]), 1)

            # Uploaded gzip must NEVER contain bot token
            decoded = gzip.decompress(pinned_state["doc_bytes"]).decode("utf-8")
            self.assertNotIn("FAKE_TOKEN_FOR_TEST", decoded)

            # Second sync with no changes must skip re-uploading/pinning
            res2 = self.client.post("/api/cloud-sync", json={})
            self.assertEqual(res2.status_code, 200)
            body2 = res2.json()
            self.assertTrue(body2["success"])
            self.assertFalse(body2["uploaded"])
            self.assertEqual(len(pinned_state["pinned_msg_ids"]), 1)


if __name__ == "__main__":
    unittest.main()
