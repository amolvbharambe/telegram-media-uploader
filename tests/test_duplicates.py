import os
import sys
import unittest
from pathlib import Path
from unittest.mock import AsyncMock, MagicMock, patch
from fastapi.testclient import TestClient

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from app import db
from app.config import DATA_DIR
from app.main import app, queue_manager, telegram_manager


class TestDuplicateChecking(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        await db.init_db()
        self.client = TestClient(app)
        self.target_chat = "-1001234567890"
        self.test_file = DATA_DIR / "test_dup_sample.mp4"
        with open(self.test_file, "wb") as f:
            f.write(b"DUPLICATE_TEST_DATA_BYTES")

    async def asyncTearDown(self):
        if self.test_file.exists():
            self.test_file.unlink()

    async def test_check_duplicates_flow(self):
        # 1. Check with a file that is not in DB
        res = self.client.post("/api/check-duplicates", json={
            "target_chat": self.target_chat,
            "files": [{"name": "brand_new_video_12345.mp4", "size": 12345}]
        })
        self.assertEqual(res.status_code, 200)
        data = res.json()
        self.assertEqual(data["checked_files_count"], 1)
        self.assertEqual(data["duplicate_count"], 0)
        self.assertEqual(data["file_matches"][0]["status"], "unique")

        # 2. Insert a simulated completed task into DB with original pre-faststart size
        orig_size = len(b"DUPLICATE_TEST_DATA_BYTES")
        remuxed_size = orig_size + 128
        task_id = await db.create_task(
            file_path=str(self.test_file),
            file_name="already_uploaded_video.mp4",
            file_size=remuxed_size,
            file_id=999888777,
            target_chat=self.target_chat,
            chat_title="Test Media Group",
            caption="Test",
            media_type="video",
            force_document=False,
            chunk_size=512 * 1024,
            total_parts=1,
            max_retries=3,
            original_file_size=orig_size,
        )
        await db.update_task_status(task_id, "completed", message_id=888)

        # 3. Check duplicate matching using original pre-faststart byte size
        res2 = self.client.post("/api/check-duplicates", json={
            "target_chat": self.target_chat,
            "files": [{"name": "already_uploaded_video.mp4", "size": orig_size}]
        })
        self.assertEqual(res2.status_code, 200)
        data2 = res2.json()
        self.assertEqual(data2["duplicate_count"], 1)
        self.assertEqual(data2["file_matches"][0]["status"], "exact_duplicate")
        self.assertEqual(data2["file_matches"][0]["matched_with"]["message_id"], 888)

        # 4. Legacy .MOV row (no original_file_size stored, slightly altered faststart size) should still classify as exact_duplicate
        legacy_chat = "-1009998887776"
        legacy_id = await db.create_task(
            file_path=str(self.test_file),
            file_name="IMG_7550.MOV",
            file_size=278_604_847,
            file_id=111222333,
            target_chat=legacy_chat,
            chat_title="Legacy Group",
            caption="",
            media_type="video",
            force_document=False,
            chunk_size=512 * 1024,
            total_parts=1,
            max_retries=3,
            original_file_size=None,
        )
        await db.update_task_status(legacy_id, "completed", message_id=8)

        res_mov = self.client.post("/api/check-duplicates", json={
            "target_chat": legacy_chat,
            "files": [{"name": "IMG_7550.MOV", "size": 278_590_000}]
        })
        self.assertEqual(res_mov.status_code, 200)
        data_mov = res_mov.json()
        self.assertEqual(data_mov["duplicate_count"], 1)
        self.assertEqual(data_mov["file_matches"][0]["status"], "exact_duplicate")
        self.assertEqual(data_mov["file_matches"][0]["matched_with"]["message_id"], 8)

        # 5. Test upload-local with skip_duplicates=True
        res3 = self.client.post("/api/upload-local", json={
            "file_path": str(self.test_file),
            "target_chat": self.target_chat,
            "skip_duplicates": True
        })
        self.assertEqual(res3.status_code, 200)
        # File name on disk is test_dup_sample.mp4, which is not already_uploaded_video.mp4
        self.assertEqual(res3.json()["queued_count"], 1)

        # Clean up created tasks
        await db.delete_task(task_id)
        await db.delete_task(legacy_id)
        await db.delete_task(res3.json()["tasks"][0]["id"])

    async def test_upload_faststart_stores_original_size_and_skips_reupload(self):
        target_chat = "-1004445556667"
        raw_bytes = b"ORIGINAL_MOV_BYTES_" * 500
        remuxed_bytes = raw_bytes + b"FASTSTART_MOOV_SHIFT"

        def fake_faststart(path: str) -> str:
            with open(path, "wb") as fh:
                fh.write(remuxed_bytes)
            return path

        with patch("app.media_utils.ensure_mp4_faststart", side_effect=fake_faststart), \
             patch.object(queue_manager, "trigger", new=MagicMock(return_value=None)):
            res_up = self.client.post(
                "/api/upload",
                data={"target_chat": target_chat, "media_type": "video", "skip_duplicates": "true"},
                files=[("files", ("clip_demo.mov", raw_bytes, "video/quicktime"))],
            )
            self.assertEqual(res_up.status_code, 200)
            up_data = res_up.json()
            self.assertEqual(up_data["queued_count"], 1)
            created_task = up_data["tasks"][0]
            self.assertEqual(created_task["file_size"], len(remuxed_bytes))
            self.assertEqual(created_task["original_file_size"], len(raw_bytes))

            task_id = created_task["id"]
            await db.update_task_status(task_id, "completed", message_id=42)

            # Re-uploading exact original bytes should be skipped as duplicate
            res_reup = self.client.post(
                "/api/upload",
                data={"target_chat": target_chat, "media_type": "video", "skip_duplicates": "true"},
                files=[("files", ("clip_demo.mov", raw_bytes, "video/quicktime"))],
            )
            self.assertEqual(res_reup.status_code, 200)
            reup_data = res_reup.json()
            self.assertEqual(reup_data["queued_count"], 0)
            self.assertEqual(reup_data["skipped_duplicates_count"], 1)

            # Clean up task and temp file
            if os.path.exists(created_task["file_path"]):
                os.unlink(created_task["file_path"])
            await db.delete_task(task_id)

    async def test_dialog_add_hide_and_mobile_sync(self):
        hidden_chat = "-1007776665554"
        await db.save_known_dialog(hidden_chat, "Temporary Test Group", d_type="group", unhide=True)
        tid = await db.create_task(
            file_path=str(self.test_file),
            file_name="synced_video.mov",
            file_size=4096,
            file_id=777111,
            target_chat=hidden_chat,
            chat_title="Temporary Test Group",
            caption="",
            media_type="video",
            force_document=False,
            chunk_size=512 * 1024,
            total_parts=1,
            max_retries=3,
            original_file_size=4000,
        )
        await db.update_task_status(tid, "completed", message_id=99)

        # Hide/remove dialog from dropdown — must NOT resurrect from completed tasks table
        res_del = self.client.delete(f"/api/dialogs/{hidden_chat}")
        self.assertEqual(res_del.status_code, 200)
        ids_after_del = [d["id"] for d in res_del.json()["dialogs"]]
        self.assertNotIn(hidden_chat, ids_after_del)

        # Mobile sync returns active dialogs (without hidden_chat) and completed file signatures
        res_sync = self.client.get("/api/mobile/sync")
        self.assertEqual(res_sync.status_code, 200)
        sync_data = res_sync.json()
        self.assertNotIn(hidden_chat, [d["id"] for d in sync_data["dialogs"]])
        matching_sigs = [s for s in sync_data["completed_files"] if s["target_chat"] == hidden_chat]
        self.assertEqual(len(matching_sigs), 1)
        self.assertEqual(matching_sigs[0]["original_file_size"], 4000)

        # Explicitly adding the dialog again unhides it in the dropdown
        mocked_dialog = {
            "id": hidden_chat,
            "title": "Temporary Test Group",
            "username": None,
            "type": "group",
            "unread_count": 0,
        }
        with patch("app.telegram_client.load_config", return_value={"bot_token": "123:test"}), \
             patch.object(telegram_manager, "_fetch_bot_chat", new=AsyncMock(return_value=mocked_dialog)):
            res_add = self.client.post("/api/dialogs/add", json={"target_chat": hidden_chat})
            self.assertEqual(res_add.status_code, 200)
            self.assertEqual(res_add.json()["dialog"]["id"], hidden_chat)
            ids_after_add = [d["id"] for d in res_add.json()["dialogs"]]
            self.assertIn(hidden_chat, ids_after_add)

        await db.delete_task(tid)

    async def test_bot_dialogs_discovers_my_chat_member_and_paginates(self):
        class FakeResponse:
            def __init__(self, payload):
                self.ok = True
                self._payload = payload
            def json(self):
                return self._payload

        page1 = [
            {
                "update_id": 1000 + i,
                "message": {"chat": {"id": -1001112220000, "type": "supergroup", "title": "Busy Group"}}
            }
            for i in range(100)
        ]
        page2 = [
            {
                "update_id": 2001,
                "my_chat_member": {
                    "chat": {"id": -1003332221110, "type": "supergroup", "title": "New Added Group"},
                    "new_chat_member": {"status": "member"},
                }
            },
            {
                "update_id": 2002,
                "my_chat_member": {
                    "chat": {"id": -1009990001112, "type": "supergroup", "title": "Kicked Group"},
                    "new_chat_member": {"status": "kicked"},
                }
            },
        ]

        seen_offsets = []
        def fake_requests_get(url, params=None, timeout=5):
            seen_offsets.append((params or {}).get("offset"))
            self.assertIn("my_chat_member", (params or {}).get("allowed_updates", ""))
            if (params or {}).get("offset") is None:
                return FakeResponse({"ok": True, "result": page1})
            return FakeResponse({"ok": True, "result": page2})

        with patch("app.telegram_client.load_config", return_value={"auth_mode": "bot", "bot_token": "123:test"}), \
             patch("requests.get", side_effect=fake_requests_get), \
             patch.object(telegram_manager, "_fetch_bot_chat", new=AsyncMock(return_value=None)):
            res = self.client.get("/api/dialogs")
            self.assertEqual(res.status_code, 200)
            dialogs_by_id = {d["id"]: d for d in res.json()["dialogs"]}
            self.assertEqual(seen_offsets, [None, 1100])
            self.assertIn("-1001112220000", dialogs_by_id)
            self.assertIn("-1003332221110", dialogs_by_id)
            self.assertEqual(dialogs_by_id["-1003332221110"]["title"], "New Added Group")
            self.assertNotIn("-1009990001112", dialogs_by_id)

    async def test_dialogs_sync_merges_mobile_dialogs_and_respects_hidden(self):
        hidden_cid = "-1007770001112"
        phone_cid = "-1006665554443"
        old_basic = "-555444333"
        new_super = "-1005554443330"
        await db.hide_known_dialog(hidden_cid)
        await db.mark_dialog_migrated(old_basic, new_super, title="Migrated Family Chat", d_type="group")

        res = self.client.post("/api/dialogs/sync", json={
            "dialogs": [
                {"id": hidden_cid, "title": "Should Stay Hidden", "type": "group"},
                {"id": old_basic, "title": "Migrated Family Chat", "type": "group"},
                {"id": phone_cid, "title": "Discovered On Phone", "type": "group"},
            ]
        })
        self.assertEqual(res.status_code, 200)
        ids = [d["id"] for d in res.json()["dialogs"]]
        self.assertNotIn(hidden_cid, ids)
        self.assertNotIn(old_basic, ids)
        self.assertIn(new_super, ids)
        self.assertIn(phone_cid, ids)
        mig_pairs = {(m["old_id"], m["new_id"]) for m in res.json()["migrations"]}
        self.assertIn((old_basic, new_super), mig_pairs)


if __name__ == "__main__":
    unittest.main()
