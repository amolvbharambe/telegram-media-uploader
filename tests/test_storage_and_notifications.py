import unittest
from pathlib import Path
from fastapi.testclient import TestClient

from app.main import app
from app import db, notifications, reports
from app.config import UPLOADS_DIR, THUMBS_DIR
from app.telegram_client import merge_cloud_sync_payloads


class TestStorageNotificationsAndSplitSync(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        await db.init_db()
        await db.clear_notifications()
        self.client = TestClient(app)

    async def test_storage_breakdown_and_safe_clear(self):
        # Seed reclaimable upload, thumb, and session report files
        up_file = UPLOADS_DIR / "test_reclaim_sample.bin"
        th_file = THUMBS_DIR / "test_thumb_sample.jpg"
        up_file.write_bytes(b"x" * 2048)
        th_file.write_bytes(b"y" * 1024)
        rdir = reports.get_reports_dir()
        rep_file = rdir / "session_test_cleanup.txt"
        rep_file.write_text("sample report", encoding="utf-8")

        res = self.client.get("/api/storage/breakdown")
        self.assertEqual(res.status_code, 200)
        body = res.json()
        cats = {c["key"]: c for c in body["categories"]}
        self.assertIn("uploads", cats)
        self.assertIn("thumbs", cats)
        self.assertIn("reports", cats)
        self.assertIn("db", cats)
        self.assertIn("sessions", cats)
        self.assertIn("config", cats)
        self.assertGreaterEqual(cats["uploads"]["bytes"], 2048)
        self.assertGreaterEqual(cats["thumbs"]["bytes"], 1024)
        self.assertGreaterEqual(cats["reports"]["bytes"], 13)

        # Protected categories must strictly reject clearing
        for blocked in ("sessions", "config", "venv"):
            bad = self.client.post("/api/storage/clear", json={"category": blocked})
            self.assertEqual(bad.status_code, 400)

        # Clear individual safe categories + vacuum DB
        r_up = self.client.post("/api/storage/clear", json={"category": "uploads"})
        self.assertEqual(r_up.status_code, 200)
        self.assertFalse(up_file.exists())

        r_th = self.client.post("/api/storage/clear", json={"category": "thumbs"})
        self.assertEqual(r_th.status_code, 200)
        self.assertFalse(th_file.exists())

        r_rp = self.client.post("/api/storage/clear", json={"category": "reports"})
        self.assertEqual(r_rp.status_code, 200)
        self.assertFalse(rep_file.exists())

        r_db = self.client.post("/api/storage/clear", json={"category": "vacuum_db"})
        self.assertEqual(r_db.status_code, 200)
        self.assertTrue(r_db.json()["success"])

    async def test_notifications_lifecycle_and_token_redaction(self):
        fake_token = "123456789:ABCDEFGHIJKLMNOPQRSTUVWXYZabcd"
        self.assertNotIn(fake_token, notifications.redact_secrets(f"Error using {fake_token}"))
        self.assertIn("[REDACTED_TOKEN]", notifications.redact_secrets(f"Error using {fake_token}"))

        await notifications.emit_notification(
            event_type="error",
            title=f"Failed {fake_token}",
            body=f"Bad token {fake_token}",
            level="error",
        )
        res = self.client.get("/api/notifications")
        self.assertEqual(res.status_code, 200)
        data = res.json()
        self.assertGreaterEqual(data["unread_count"], 1)
        self.assertNotIn(fake_token, data["notifications"][0]["title"])
        self.assertNotIn(fake_token, data["notifications"][0]["body"])
        self.assertIn("[REDACTED_TOKEN]", data["notifications"][0]["body"])

        read_res = self.client.post("/api/notifications/read-all")
        self.assertEqual(read_res.status_code, 200)
        self.assertEqual(read_res.json()["unread_count"], 0)

        del_res = self.client.delete("/api/notifications")
        self.assertEqual(del_res.status_code, 200)
        after = self.client.get("/api/notifications").json()
        self.assertEqual(after["notifications"], [])
        self.assertEqual(after["unread_count"], 0)

    async def test_parent_sha256_split_sets_cloud_and_wifi_sync(self):
        local = {
            "version": 1,
            "updated_at": 1000,
            "dialogs": [],
            "hidden_dialogs": [],
            "migrations": [{"old_id": "-12345", "new_id": "-100999888", "title": "Migrated Group", "updated_at": 500}],
            "completed_files": [],
            "split_sets": [
                {
                    "target_chat": "-12345",
                    "parent_sha256": "AABBCCDD" * 8,
                    "source_name": "movie.mp4",
                    "source_size": 120000000,
                    "total_parts": 3,
                    "first_message_id": 42,
                    "completed_at": 2000,
                }
            ],
        }
        # Remote has no split_sets (backward-compatible older client snapshot)
        remote = {
            "version": 1,
            "updated_at": 900,
            "dialogs": [],
            "hidden_dialogs": [],
            "migrations": [],
            "completed_files": [],
        }
        merged, needs_upload = merge_cloud_sync_payloads(local, remote)
        self.assertTrue(needs_upload)
        self.assertEqual(len(merged["split_sets"]), 1)
        ss = merged["split_sets"][0]
        self.assertEqual(ss["target_chat"], "-100999888")
        self.assertEqual(ss["parent_sha256"], ("aabbccdd" * 8))
        self.assertEqual(ss["first_message_id"], 42)

        # Wi-Fi /api/dialogs/sync + /api/mobile/sync round-trip
        sync_post = self.client.post("/api/dialogs/sync", json={"dialogs": [], "split_sets": merged["split_sets"]})
        self.assertEqual(sync_post.status_code, 200)
        self.assertTrue(any(x["parent_sha256"] == ("aabbccdd" * 8) for x in sync_post.json()["split_sets"]))

        sync_get = self.client.get("/api/mobile/sync")
        self.assertEqual(sync_get.status_code, 200)
        self.assertTrue(any(x["source_name"] == "movie.mp4" for x in sync_get.json()["split_sets"]))

    async def test_desktop_forget_and_parent_sha256_completion_and_no_default_creds(self):
        from app import config as app_config
        self.assertIsNone(app_config.DEFAULT_API_ID)
        self.assertEqual(app_config.DEFAULT_API_HASH, "")

        sample = UPLOADS_DIR / "test_split_a.part001"
        sample.write_bytes(b"a" * 512)
        t1 = await db.create_task(str(sample), "big.iso.part001", 512, 7001, "-100888777")
        t2 = await db.create_task(str(sample), "big.iso.part002", 512, 7002, "-100888777")
        phash = "11223344" * 8
        await db.attach_split_set_metadata([t1, t2], phash, 2, "big.iso", 1024)

        # Non-completed task cannot be forgotten
        bad = self.client.post(f"/api/tasks/{t1}/forget")
        self.assertEqual(bad.status_code, 400)

        await db.update_task_status(t1, status="completed", message_id=10)
        self.assertFalse(await db.record_split_set_if_complete(await db.get_task(t1)))

        await db.update_task_status(t2, status="completed", message_id=11)
        self.assertTrue(await db.record_split_set_if_complete(await db.get_task(t2)))
        sets = await db.get_completed_split_sets_for_sync()
        self.assertTrue(any(s["parent_sha256"] == phash and s["first_message_id"] == 10 for s in sets))

        fg = self.client.post(f"/api/tasks/{t1}/forget")
        self.assertEqual(fg.status_code, 200)
        self.assertGreaterEqual(fg.json()["removed_count"], 1)
        sets_after = await db.get_completed_split_sets_for_sync()
        self.assertFalse(any(s["parent_sha256"] == phash for s in sets_after))
        await db.delete_task(t2)
        sample.unlink(missing_ok=True)


if __name__ == "__main__":
    unittest.main()
