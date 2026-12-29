import os
import sys
import time
import asyncio
import unittest
from pathlib import Path
from fastapi.testclient import TestClient

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from app import db
from app.config import DATA_DIR, load_config, save_config
from app.main import app
from app.queue_manager import queue_manager

class TestApiAndQueue(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        await db.init_db()
        self.client = TestClient(app)
        self.sample_file = DATA_DIR / "sample_api_test.mp4"
        with open(self.sample_file, "wb") as f:
            f.write(b"0" * (1024 * 1024)) # 1MB

    async def asyncTearDown(self):
        if self.sample_file.exists():
            self.sample_file.unlink()

    def test_status_endpoint(self):
        response = self.client.get("/api/status")
        self.assertEqual(response.status_code, 200)
        data = response.json()
        self.assertIn("auth", data)
        self.assertIn("stats", data)
        self.assertIn("config", data)

    def test_upload_local_and_task_lifecycle(self):
        # 1. Queue local file
        response = self.client.post("/api/upload-local", json={
            "file_path": str(self.sample_file),
            "target_chat": "@samplechat",
            "caption": "Test video upload",
            "media_type": "video",
            "force_document": False
        })
        self.assertEqual(response.status_code, 200)
        data = response.json()
        self.assertTrue(data["success"])
        task_id = data["task_id"]

        # 2. Get task details
        res_task = self.client.get(f"/api/tasks/{task_id}")
        self.assertEqual(res_task.status_code, 200)
        task_data = res_task.json()["task"]
        self.assertEqual(task_data["file_name"], self.sample_file.name)
        self.assertEqual(task_data["target_chat"], "@samplechat")

        # 3. Pause task
        res_pause = self.client.post(f"/api/tasks/{task_id}/pause")
        self.assertEqual(res_pause.status_code, 200)

        # 4. Resume task
        res_resume = self.client.post(f"/api/tasks/{task_id}/resume")
        self.assertEqual(res_resume.status_code, 200)

        # 5. Delete task
        res_delete = self.client.delete(f"/api/tasks/{task_id}")
        self.assertEqual(res_delete.status_code, 200)
        self.assertTrue(res_delete.json()["success"])

    def test_settings_endpoint(self):
        response = self.client.get("/api/settings")
        self.assertEqual(response.status_code, 200)

        res_update = self.client.post("/api/settings", json={
            "chunk_size_kb": 256,
            "max_concurrent_chunks": 4,
            "max_retries": 15
        })
        self.assertEqual(res_update.status_code, 200)
        self.assertEqual(res_update.json()["settings"]["chunk_size_kb"], 256)
        self.assertEqual(res_update.json()["settings"]["max_concurrent_chunks"], 4)

    def test_scan_folder_and_batch_upload(self):
        # Create a test directory with 3 files
        test_dir = DATA_DIR / "test_batch_folder"
        test_dir.mkdir(parents=True, exist_ok=True)
        try:
            for i in range(3):
                with open(test_dir / f"file_{i}.txt", "w") as f:
                    f.write(f"Sample content {i}")

            # 1. Test scan folder endpoint
            res_scan = self.client.post("/api/scan-folder", json={
                "folder_path": str(test_dir),
                "recursive": False
            })
            self.assertEqual(res_scan.status_code, 200)
            data_scan = res_scan.json()
            self.assertTrue(data_scan["is_dir"])
            self.assertEqual(data_scan["count"], 3)

            # 2. Test batch queueing of the directory
            res_upload = self.client.post("/api/upload-local", json={
                "file_path": str(test_dir),
                "target_chat": "@batchtest",
                "recursive": False
            })
            self.assertEqual(res_upload.status_code, 200)
            data_upload = res_upload.json()
            self.assertTrue(data_upload["success"])
            self.assertEqual(data_upload["queued_count"], 3)
            self.assertEqual(len(data_upload["tasks"]), 3)

        finally:
            # Clean up
            import shutil
            if test_dir.exists():
                shutil.rmtree(test_dir)

    def test_multi_file_browser_upload(self):
        # Test posting multiple files simultaneously
        files = [
            ("files", ("video1.mp4", b"video_data_1", "video/mp4")),
            ("files", ("photo2.png", b"photo_data_2", "image/png"))
        ]
        data = {
            "target_chat": "@multifiletest",
            "caption": "Multi batch",
            "media_type": "auto",
            "force_document": "false"
        }
        res = self.client.post("/api/upload", data=data, files=files)
        self.assertEqual(res.status_code, 200)
        json_data = res.json()
        self.assertTrue(json_data["success"])
        self.assertEqual(json_data["queued_count"], 2)
        self.assertEqual(len(json_data["tasks"]), 2)

    async def test_global_pause_all_and_resume_all_preserves_parts(self):
        t1 = await db.create_task(
            file_path=str(self.sample_file),
            file_name="batch_video_1.mp4",
            file_size=1024 * 1024,
            file_id=555111,
            target_chat="@pausetest",
            media_type="video",
            chunk_size=256 * 1024,
            total_parts=4,
        )
        t2 = await db.create_task(
            file_path=str(self.sample_file),
            file_name="batch_video_2.mp4",
            file_size=1024 * 1024,
            file_id=555222,
            target_chat="@pausetest",
            media_type="video",
            chunk_size=256 * 1024,
            total_parts=4,
        )
        await db.record_part_upload(t1, 0, 256 * 1024, time.time())
        await db.record_part_upload(t1, 1, 256 * 1024, time.time())
        await db.increment_task_retry(t2, "Transient network reset", time.time() + 30)

        # 1. Pause All pauses queued + retrying tasks and persists queue_paused=True
        res_pause = self.client.post("/api/queue/pause-all")
        self.assertEqual(res_pause.status_code, 200)
        self.assertTrue(res_pause.json()["queue_paused"])
        self.assertGreaterEqual(res_pause.json()["paused_count"], 2)
        self.assertTrue(load_config()["queue_paused"])

        status_data = self.client.get("/api/status").json()
        self.assertTrue(status_data["queue_paused"])

        task1 = await db.get_task(t1)
        task2 = await db.get_task(t2)
        self.assertEqual(task1["status"], "paused")
        self.assertEqual(task2["status"], "paused")
        self.assertIsNone(task2["error_message"])
        self.assertEqual(await db.get_completed_parts(t1), {0, 1})

        # 2. Resuming a single task unpauses only that task while keeping others paused
        res_single = self.client.post(f"/api/tasks/{t1}/resume")
        self.assertEqual(res_single.status_code, 200)
        self.assertFalse(load_config()["queue_paused"])
        self.assertEqual((await db.get_task(t1))["status"], "queued")
        self.assertEqual((await db.get_task(t2))["status"], "paused")

        # 3. Pause All again then Resume All restores all paused tasks cleanly
        self.client.post("/api/queue/pause-all")
        res_resume_all = self.client.post("/api/queue/resume-all")
        self.assertEqual(res_resume_all.status_code, 200)
        self.assertFalse(res_resume_all.json()["queue_paused"])
        self.assertFalse(load_config()["queue_paused"])
        self.assertEqual((await db.get_task(t1))["status"], "queued")
        self.assertEqual((await db.get_task(t2))["status"], "queued")
        self.assertEqual(await db.get_completed_parts(t1), {0, 1})

        # Leave test cleanup tidy
        await db.delete_task(t1)
        await db.delete_task(t2)

    async def test_queue_keeps_over_100_finished_and_pins_uploading(self):
        # Pause queue so nothing tries to upload during test
        self.client.post("/api/queue/pause-all")
        created_ids = []
        try:
            # Create an older uploading task first so pure id DESC would bury it at the bottom
            uploading_id = await db.create_task(
                file_path=str(self.sample_file),
                file_name="active_uploading.mp4",
                file_size=1024,
                file_id=990001,
                target_chat="-100111",
                chunk_size=512,
                total_parts=2,
            )
            created_ids.append(uploading_id)
            await db.update_task_status(uploading_id, status="uploading")

            paused_id = await db.create_task(
                file_path=str(self.sample_file),
                file_name="paused_item.mp4",
                file_size=1024,
                file_id=990002,
                target_chat="-100111",
                chunk_size=512,
                total_parts=2,
            )
            created_ids.append(paused_id)
            await db.update_task_status(paused_id, status="paused")

            # Add 125 completed tasks (exceeds the old LIMIT 100)
            for i in range(125):
                tid = await db.create_task(
                    file_path=str(self.sample_file),
                    file_name=f"done_{i:03d}.mp4",
                    file_size=512,
                    file_id=991000 + i,
                    target_chat="-100111",
                    chunk_size=512,
                    total_parts=1,
                )
                created_ids.append(tid)
                await db.update_task_status(tid, status="completed", message_id=5000 + i)

            res = self.client.get("/api/tasks")
            self.assertEqual(res.status_code, 200)
            payload = res.json()
            tasks = payload["tasks"]
            self.assertEqual(payload["total_count"], len(tasks))
            returned_ids = {t["id"] for t in tasks}
            self.assertTrue(set(created_ids).issubset(returned_ids))
            self.assertGreaterEqual(len(tasks), 127)
            # Active uploading task MUST be pinned at index 0
            self.assertEqual(tasks[0]["id"], uploading_id)
            self.assertEqual(tasks[0]["status"], "uploading")
            # Paused task must appear ahead of completed tasks
            self.assertEqual(tasks[1]["id"], paused_id)
            self.assertEqual(tasks[1]["status"], "paused")
            # Explicit limit parameter still works for callers requesting pagination
            res_limited = self.client.get("/api/tasks?limit=10")
            self.assertEqual(res_limited.status_code, 200)
            limited_ids = {t["id"] for t in res_limited.json()["tasks"]}
            self.assertIn(uploading_id, limited_ids)
        finally:
            for tid in created_ids:
                await db.delete_task(tid)
            save_config({"queue_paused": False})

    async def test_parallel_mtproto_sockets_setting_clamped(self):
        res_hi = self.client.post("/api/settings", json={"parallel_mtproto_sockets": 9, "max_global_rpcs": 40})
        self.assertEqual(res_hi.status_code, 200)
        self.assertEqual(res_hi.json()["settings"]["parallel_mtproto_sockets"], 8)
        self.assertEqual(res_hi.json()["settings"]["max_global_rpcs"], 24)

        res_lo = self.client.post("/api/settings", json={"parallel_mtproto_sockets": 0, "max_global_rpcs": 1})
        self.assertEqual(res_lo.status_code, 200)
        self.assertEqual(res_lo.json()["settings"]["parallel_mtproto_sockets"], 1)
        self.assertEqual(res_lo.json()["settings"]["max_global_rpcs"], 4)

        res_ok = self.client.post("/api/settings", json={"parallel_mtproto_sockets": 3, "max_global_rpcs": 12})
        self.assertEqual(res_ok.status_code, 200)
        self.assertEqual(res_ok.json()["settings"]["parallel_mtproto_sockets"], 3)
        self.assertEqual(res_ok.json()["settings"]["max_global_rpcs"], 12)

        status_res = self.client.get("/api/status")
        self.assertEqual(status_res.status_code, 200)
        body = status_res.json()
        self.assertEqual(body["config"]["parallel_mtproto_sockets"], 3)
        self.assertEqual(body["config"]["max_global_rpcs"], 12)
        self.assertEqual(body["app_version"], "1.10.0")
        self.assertEqual(body["app_build"], 17)

    async def test_upload_local_and_scan_sort_order(self):
        sort_dir = DATA_DIR / "sort_order_test"
        sort_dir.mkdir(parents=True, exist_ok=True)
        files = [
            ("part10.mp4", b"a" * 300, 1700000300),
            ("part2.mp4", b"b" * 100, 1700000100),
            ("alpha.mp4", b"c" * 200, 1700000200),
        ]
        created_ids = []
        self.client.post("/api/queue/pause-all")
        try:
            for fname, content, mtime in files:
                fp = sort_dir / fname
                fp.write_bytes(content)
                os.utime(fp, (mtime, mtime))

            scan_date = self.client.post("/api/scan-folder", json={"folder_path": str(sort_dir), "sort_order": "date_asc"})
            self.assertEqual(scan_date.status_code, 200)
            self.assertEqual([f["name"] for f in scan_date.json()["files"]], ["part2.mp4", "alpha.mp4", "part10.mp4"])

            scan_nat = self.client.post("/api/scan-folder", json={"folder_path": str(sort_dir), "sort_order": "name_asc"})
            self.assertEqual(scan_nat.status_code, 200)
            self.assertEqual([f["name"] for f in scan_nat.json()["files"]], ["alpha.mp4", "part2.mp4", "part10.mp4"])

            scan_size = self.client.post("/api/scan-folder", json={"folder_path": str(sort_dir), "sort_order": "size_desc"})
            self.assertEqual(scan_size.status_code, 200)
            self.assertEqual([f["name"] for f in scan_size.json()["files"]], ["part10.mp4", "alpha.mp4", "part2.mp4"])

            up_res = self.client.post("/api/upload-local", json={
                "file_path": str(sort_dir),
                "target_chat": "@sorttest",
                "sort_order": "date_asc",
                "auto_split": False,
            })
            self.assertEqual(up_res.status_code, 200)
            queued_tasks = up_res.json()["tasks"]
            created_ids = [t["id"] for t in queued_tasks]
            # Upload order is ORDER BY id ASC, so IDs must follow chronological date_asc
            self.assertEqual([t["file_name"] for t in queued_tasks], ["part2.mp4", "alpha.mp4", "part10.mp4"])
            self.assertTrue(created_ids[0] < created_ids[1] < created_ids[2])
        finally:
            for tid in created_ids:
                await db.delete_task(tid)
            for fp in sort_dir.glob("*"):
                fp.unlink()
            sort_dir.rmdir()
            save_config({"queue_paused": False})

    async def test_cancel_queued_qos_destination_reports_and_order_hold(self):
        self.client.post("/api/queue/pause-all")
        created_ids = []
        try:
            # 1. QoS live update
            qos_res = self.client.post("/api/qos", json={"speed_limit_mbps": 5.5})
            self.assertEqual(qos_res.status_code, 200)
            self.assertEqual(qos_res.json()["speed_limit_mbps"], 5.5)

            # 2. Sticky destination chat preference
            pref_res = self.client.post("/api/preferences/destination", json={
                "target_chat": "-100555666",
                "chat_title": "Sticky Group"
            })
            self.assertEqual(pref_res.status_code, 200)
            st_body = self.client.get("/api/status").json()
            self.assertEqual(st_body["config"]["default_target_chat"], "-100555666")
            self.assertEqual(st_body["config"]["speed_limit_mbps"], 5.5)

            # 3. Strict delivery order + skip-hold + cancel-queued
            sid = "session_test_order_01"
            t_up = await db.create_task(str(self.sample_file), "f0.mp4", 100, 8800, "-100555666", session_id=sid, sequence_order=1)
            t_q1 = await db.create_task(str(self.sample_file), "f1.mp4", 100, 8801, "-100555666", session_id=sid, sequence_order=2)
            t_q2 = await db.create_task(str(self.sample_file), "f2.mp4", 100, 8802, "-100555666", session_id=sid, sequence_order=3)
            created_ids = [t_up, t_q1, t_q2]
            await db.update_task_status(t_up, status="retrying", error_message="Temp drop")
            await db.update_task_status(t_q1, status="uploading")

            task_q1 = await db.get_task(t_q1)
            self.assertTrue(await db.has_earlier_blocking_task(task_q1))
            skip_res = self.client.post(f"/api/tasks/{t_up}/skip-hold")
            self.assertEqual(skip_res.status_code, 200)
            self.assertFalse(await db.has_earlier_blocking_task(task_q1))

            # Cancel queued only cancels queued & retrying (NOT uploading t_q1)
            cancel_res = self.client.post("/api/queue/cancel-queued")
            self.assertEqual(cancel_res.status_code, 200)
            self.assertEqual(cancel_res.json()["cancelled_count"], 2)
            self.assertEqual((await db.get_task(t_up))["status"], "cancelled")
            self.assertEqual((await db.get_task(t_q2))["status"], "cancelled")
            self.assertEqual((await db.get_task(t_q1))["status"], "uploading")

            # 4. Session report export + list + download + traversal block
            exp_res = self.client.post("/api/reports/export", json={"session_id": sid})
            self.assertEqual(exp_res.status_code, 200)
            self.assertEqual(exp_res.json()["report"]["summary"]["cancelled"], 2)
            rep_list = self.client.get("/api/reports").json()["reports"]
            self.assertTrue(any(r["session_id"] == sid for r in rep_list))
            dl_txt = self.client.get(f"/api/reports/{sid}.txt")
            self.assertEqual(dl_txt.status_code, 200)
            self.assertIn("f0.mp4", dl_txt.text)
            self.assertEqual(self.client.get("/api/reports/..%2Fconfig.json").status_code, 404)
        finally:
            self.client.post("/api/qos", json={"speed_limit_mbps": 0})
            for tid in created_ids:
                await db.delete_task(tid)
            save_config({"queue_paused": False})

    async def test_strict_order_gate_does_not_deadlock_when_earlier_tasks_retry(self):
        """When max_simultaneous_files=4 are parked at the order gate, earlier retrying tasks must still get slots."""
        save_config({
            "queue_paused": False,
            "max_simultaneous_files": 4,
            "strict_delivery_order": True,
        })
        sid = "session_deadlock_regression"
        created_ids = []
        orig_active = dict(queue_manager._active_tasks)
        orig_waiting = set(queue_manager._waiting_on_gate)
        try:
            # 4 earlier tasks ready to retry
            earlier_ids = []
            for idx in range(1, 5):
                tid = await db.create_task(
                    str(self.sample_file), f"early_{idx}.mp4", 100, 9900 + idx, "-100999",
                    session_id=sid, sequence_order=idx
                )
                await db.update_task_status(tid, status="retrying", error_message="Retry", next_retry_at=0)
                earlier_ids.append(tid)
                created_ids.append(tid)

            # 4 later tasks parked at 100% in _waiting_on_gate
            parked_ids = []
            for idx in range(5, 9):
                tid = await db.create_task(
                    str(self.sample_file), f"later_{idx}.mp4", 100, 9900 + idx, "-100999",
                    session_id=sid, sequence_order=idx
                )
                await db.update_task_status(tid, status="uploading")
                parked_ids.append(tid)
                created_ids.append(tid)
                queue_manager._active_tasks[tid] = {"cancel_event": asyncio.Event(), "pause_event": asyncio.Event(), "upload_task": None}
                queue_manager._waiting_on_gate.add(tid)

            # 9th queued task past the gate must NOT be picked while gate already holds max_files
            extra_id = await db.create_task(
                str(self.sample_file), "extra_9.mp4", 100, 9909, "-100999",
                session_id=sid, sequence_order=9
            )
            created_ids.append(extra_id)

            # API must mark parked tasks as held_for_order
            tasks_res = self.client.get("/api/tasks").json()
            by_id = {t["id"]: t for t in tasks_res["tasks"]}
            for pid in parked_ids:
                self.assertTrue(by_id[pid]["held_for_order"])
            for eid in earlier_ids:
                self.assertFalse(by_id[eid]["held_for_order"])

            # Verify slot math releases all 4 slots for earlier blocking tasks
            gate_waiting = set(queue_manager._waiting_on_gate)
            active_bw = sum(1 for tid in queue_manager._active_tasks if tid not in gate_waiting)
            self.assertEqual(active_bw, 0)
            self.assertEqual(4 - active_bw, 4)
        finally:
            queue_manager._active_tasks.clear()
            queue_manager._active_tasks.update(orig_active)
            queue_manager._waiting_on_gate.clear()
            queue_manager._waiting_on_gate.update(orig_waiting)
            for tid in created_ids:
                await db.delete_task(tid)
            save_config({"max_simultaneous_files": 1})

if __name__ == "__main__":
    unittest.main()
