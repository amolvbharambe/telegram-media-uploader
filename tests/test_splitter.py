import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from fastapi.testclient import TestClient

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from app import config as config_mod, db, main as main_mod, media_utils
from app.main import app


class TestFileSplitter(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self._tmp_dir = tempfile.TemporaryDirectory()
        self._tmp_path = Path(self._tmp_dir.name)
        self._uploads = self._tmp_path / "uploads"
        self._thumbs = self._tmp_path / "thumbs"
        self._uploads.mkdir(parents=True, exist_ok=True)
        self._thumbs.mkdir(parents=True, exist_ok=True)

        self._orig_db_path = db.DB_PATH
        self._orig_db_init = db._db_initialized
        self._orig_uploads = main_mod.UPLOADS_DIR
        self._orig_thumbs = main_mod.THUMBS_DIR
        self._orig_config_file = config_mod.CONFIG_FILE

        db.DB_PATH = self._tmp_path / "test_splitter.db"
        db._db_initialized = False
        main_mod.UPLOADS_DIR = self._uploads
        main_mod.THUMBS_DIR = self._thumbs
        config_mod.CONFIG_FILE = self._tmp_path / "config.json"
        await db.init_db()

        self.client = TestClient(app)

    async def asyncTearDown(self):
        db.DB_PATH = self._orig_db_path
        db._db_initialized = self._orig_db_init
        main_mod.UPLOADS_DIR = self._orig_uploads
        main_mod.THUMBS_DIR = self._orig_thumbs
        config_mod.CONFIG_FILE = self._orig_config_file
        self._tmp_dir.cleanup()

    def test_split_file_binary_exact_reconstruction(self):
        src = self._tmp_path / "archive.bin"
        total_size = int(2.5 * 1024 * 1024)
        payload = bytes((i * 31 + 7) % 251 for i in range(total_size))
        src.write_bytes(payload)

        max_part_bytes = 1024 * 1024
        out_dir = self._tmp_path / "bin_parts"
        parts = media_utils.split_file_binary(
            file_path=str(src),
            max_part_bytes=max_part_bytes,
            output_dir=out_dir,
            original_name="archive.bin",
        )

        self.assertEqual(len(parts), 3)
        reconstructed = bytearray()
        for idx, part in enumerate(parts, start=1):
            p_path = Path(part["path"])
            self.assertTrue(p_path.exists())
            self.assertEqual(part["file_name"], f"archive.bin.part{idx:03d}")
            self.assertLessEqual(part["file_size"], max_part_bytes)
            self.assertEqual(part["total_parts"], 3)
            self.assertEqual(part["part_index"], idx)
            self.assertTrue(part["is_split"])
            self.assertTrue(part["is_split_binary"])
            self.assertTrue(part["force_document"])
            self.assertEqual(part["media_type"], "document")
            reconstructed.extend(p_path.read_bytes())

        self.assertEqual(bytes(reconstructed), payload)

    def test_split_video_by_size_playable_segments(self):
        if not media_utils.FFMPEG_PATH or not media_utils.FFPROBE_PATH:
            self.skipTest("ffmpeg/ffprobe unavailable")

        src_mp4 = self._tmp_path / "sample_long.mp4"
        cmd = [
            media_utils.FFMPEG_PATH,
            "-y",
            "-f", "lavfi",
            "-i", "testsrc2=duration=6:size=640x480:rate=24",
            "-f", "lavfi",
            "-i", "sine=frequency=440:duration=6",
            "-c:v", "libx264",
            "-preset", "ultrafast",
            "-g", "24",
            "-b:v", "1800k",
            "-maxrate", "1800k",
            "-bufsize", "900k",
            "-pix_fmt", "yuv420p",
            "-c:a", "aac",
            "-b:a", "96k",
            str(src_mp4),
        ]
        res = subprocess.run(cmd, capture_output=True, text=True, timeout=60)
        if res.returncode != 0 or not src_mp4.exists():
            self.skipTest(f"Could not synthesize sample MP4: {res.stderr}")

        src_size = src_mp4.stat().st_size
        self.assertGreater(src_size, 900_000)

        max_part_bytes = 600_000
        out_dir = self._tmp_path / "video_parts"
        parts = media_utils.split_video_by_size(
            file_path=str(src_mp4),
            max_part_bytes=max_part_bytes,
            output_dir=out_dir,
            original_name="sample_long.mp4",
        )

        self.assertIsNotNone(parts)
        self.assertGreaterEqual(len(parts), 2)

        for idx, part in enumerate(parts, start=1):
            p_path = Path(part["path"])
            self.assertTrue(p_path.exists())
            self.assertTrue(part["file_name"].endswith(".mp4"))
            self.assertLessEqual(part["file_size"], max_part_bytes)
            self.assertEqual(part["media_type"], "video")
            self.assertFalse(part["force_document"])
            self.assertTrue(part["is_split"])
            self.assertFalse(part["is_split_binary"])
            self.assertEqual(part["part_index"], idx)

            probe = subprocess.run(
                [
                    media_utils.FFPROBE_PATH,
                    "-v", "error",
                    "-show_entries", "format=duration",
                    "-of", "default=noprint_wrappers=1:nokey=1",
                    str(p_path),
                ],
                capture_output=True,
                text=True,
                timeout=15,
            )
            self.assertEqual(probe.returncode, 0, f"ffprobe failed on {p_path}: {probe.stderr}")
            self.assertGreater(float(probe.stdout.strip()), 0.1)

    def test_upload_local_auto_splits_preserves_source_and_cleans_on_delete(self):
        external_src = self._tmp_path / "external_source.zip"
        raw = os.urandom(int(2.5 * 1024 * 1024))
        external_src.write_bytes(raw)

        with patch.object(main_mod.queue_manager, "trigger"):
            resp = self.client.post(
                "/api/upload-local",
                json={
                    "file_path": str(external_src),
                    "target_chat": "-1001234567890",
                    "chat_title": "Test Group",
                    "caption": "Holiday backup",
                    "media_type": "auto",
                    "force_document": False,
                    "skip_duplicates": False,
                    "auto_split": True,
                    "split_size_mb": 1,
                    "split_mode": "binary",
                },
            )

        self.assertEqual(resp.status_code, 200, resp.text)
        data = resp.json()
        self.assertTrue(data["success"])
        self.assertEqual(data["split_parts_count"], 3)
        self.assertEqual(data["queued_count"], 4)  # 3 .partNNN + 1 .RESTORE_INFO.txt
        all_tasks = data["tasks"]
        tasks = [t for t in all_tasks if not t["file_name"].endswith(".RESTORE_INFO.txt")]
        info_tasks = [t for t in all_tasks if t["file_name"].endswith(".RESTORE_INFO.txt")]
        self.assertEqual(len(tasks), 3)
        self.assertEqual(len(info_tasks), 1)
        self.assertIn("JOINED_SHA256:", Path(info_tasks[0]["file_path"]).read_text(encoding="utf-8"))

        for idx, task in enumerate(tasks, start=1):
            self.assertIn(f"[Part {idx}/3]", task["caption"])
            self.assertIn("Holiday backup", task["caption"])
            self.assertTrue(Path(task["file_path"]).exists())
            self.assertLessEqual(task["file_size"], 1024 * 1024)

        # Original local source must never be deleted or modified
        self.assertTrue(external_src.exists())
        self.assertEqual(external_src.read_bytes(), raw)

        # Deleting first queued task must remove its staged split file in UPLOADS_DIR
        first_task = tasks[0]
        first_staged_path = Path(first_task["file_path"])
        with patch.object(main_mod.queue_manager, "cancel_task"):
            del_resp = self.client.delete(f"/api/tasks/{first_task['id']}")
        self.assertEqual(del_resp.status_code, 200)
        self.assertFalse(first_staged_path.exists())
        self.assertTrue(external_src.exists())

    def test_upload_browser_endpoint_auto_split_on_and_off(self):
        big_payload = os.urandom(int(2.5 * 1024 * 1024))
        with patch.object(main_mod.queue_manager, "trigger"):
            resp = self.client.post(
                "/api/upload",
                files={"files": ("big_dump.tar", big_payload, "application/octet-stream")},
                data={
                    "target_chat": "-100999888777",
                    "caption": "Server Dump",
                    "media_type": "auto",
                    "force_document": "false",
                    "skip_duplicates": "false",
                    "auto_split": "true",
                    "split_size_mb": "1",
                    "split_mode": "binary",
                },
            )

        self.assertEqual(resp.status_code, 200, resp.text)
        data = resp.json()
        self.assertEqual(data["split_parts_count"], 3)
        self.assertEqual(data["queued_count"], 4)  # 3 .partNNN + 1 .RESTORE_INFO.txt
        self.assertEqual(len(data["tasks"]), 4)

        # Huge unsplit temp copy of big_dump.tar in UPLOADS_DIR should have been unlinked
        top_level_unsplit = [p for p in self._uploads.glob("*_big_dump.tar") if p.is_file()]
        self.assertEqual(top_level_unsplit, [])

        # With auto_split=false, a 1.5MB file stays 1 unsplit task
        small_payload = os.urandom(int(1.5 * 1024 * 1024))
        with patch.object(main_mod.queue_manager, "trigger"):
            resp_off = self.client.post(
                "/api/upload",
                files={"files": ("keep_single.bin", small_payload, "application/octet-stream")},
                data={
                    "target_chat": "-100999888777",
                    "auto_split": "false",
                    "split_size_mb": "1",
                },
            )

        self.assertEqual(resp_off.status_code, 200, resp_off.text)
        off_data = resp_off.json()
        self.assertEqual(off_data["split_parts_count"], 0)
        self.assertEqual(off_data["queued_count"], 1)
        self.assertEqual(off_data["task"]["file_name"], "keep_single.bin")

    def test_settings_and_status_split_configuration(self):
        status_resp = self.client.get("/api/status")
        self.assertEqual(status_resp.status_code, 200)
        cfg = status_resp.json()["config"]
        self.assertIsInstance(cfg["auto_split_large_files"], bool)
        self.assertIsInstance(cfg["split_size_mb"], int)

        save_resp = self.client.post(
            "/api/settings",
            json={"auto_split_large_files": False, "split_size_mb": 1850},
        )
        self.assertEqual(save_resp.status_code, 200)
        saved = save_resp.json()["settings"]
        self.assertFalse(saved["auto_split_large_files"])
        self.assertEqual(saved["split_size_mb"], 1850)

        status_after = self.client.get("/api/status").json()["config"]
        self.assertFalse(status_after["auto_split_large_files"])
        self.assertEqual(status_after["split_size_mb"], 1850)

    def test_upload_stream_binary_split_exact_reconstruction(self):
        payload = bytes((i * 19 + 3) % 253 for i in range(int(2.5 * 1024 * 1024)))
        with patch.object(main_mod.queue_manager, "trigger"):
            resp = self.client.post(
                "/api/upload-stream",
                params={
                    "file_name": "iPhone13,1_27.0.1_Restore.ipsw",
                    "file_size": len(payload),
                    "target_chat": "-100999888777",
                    "chat_title": "👥 Family Archive",
                    "caption": "iOS Restore",
                    "media_type": "auto",
                    "force_document": "false",
                    "skip_duplicates": "false",
                    "auto_split": "true",
                    "split_size_mb": "1",
                    "split_mode": "binary",
                },
                content=payload,
            )

        self.assertEqual(resp.status_code, 200, resp.text)
        data = resp.json()
        self.assertEqual(data["split_parts_count"], 3)
        self.assertEqual(data["queued_count"], 4)  # 3 .partNNN + 1 .RESTORE_INFO.txt
        all_stream_tasks = data["tasks"]
        tasks = [t for t in all_stream_tasks if not t["file_name"].endswith(".RESTORE_INFO.txt")]
        self.assertEqual(len(tasks), 3)
        self.assertEqual(len(all_stream_tasks), 4)

        # Must NEVER stage full unsplit file in UPLOADS_DIR
        self.assertEqual(list(self._uploads.glob("*_iPhone13*")), [])

        rebuilt = bytearray()
        split_dir = Path(tasks[0]["file_path"]).parent
        for idx, t in enumerate(tasks, start=1):
            p = Path(t["file_path"])
            self.assertTrue(p.exists())
            self.assertEqual(t["file_name"], f"iPhone13,1_27.0.1_Restore.ipsw.part{idx:03d}")
            self.assertIn(f"[Part {idx}/3]", t["caption"])
            rebuilt.extend(p.read_bytes())

        self.assertEqual(bytes(rebuilt), payload)

        # Deleting all tasks (parts + RESTORE_INFO.txt) should clean up split files AND the empty split_* directory
        with patch.object(main_mod.queue_manager, "cancel_task"):
            for t in all_stream_tasks:
                del_resp = self.client.delete(f"/api/tasks/{t['id']}")
                self.assertEqual(del_resp.status_code, 200)
        self.assertFalse(split_dir.exists())

    def test_upload_stream_rejects_insufficient_disk_space(self):
        payload = b"x" * (2 * 1024 * 1024)
        with patch.object(media_utils, "check_disk_space", return_value=(False, 100 * 1024 * 1024)):
            resp = self.client.post(
                "/api/upload-stream",
                params={
                    "file_name": "huge_backup.ipsw",
                    "file_size": 11 * 1024 * 1024 * 1024,
                    "target_chat": "-100999888777",
                    "split_mode": "binary",
                    "auto_split": "true",
                },
                content=payload,
            )

        self.assertEqual(resp.status_code, 507, resp.text)
        self.assertIn("Not enough disk space", resp.json()["detail"])
        self.assertEqual(list(self._uploads.iterdir()), [])

    def test_streaming_binary_splitter_abort_cleans_partial_files(self):
        out_dir = self._tmp_path / "abort_split"
        splitter = media_utils.StreamingBinarySplitter("big.ipsw", 3 * 1024 * 1024, 1024 * 1024, out_dir)
        splitter.write_chunk(b"A" * (1024 * 1024 + 123))
        self.assertTrue(out_dir.exists())
        self.assertEqual(len(list(out_dir.iterdir())), 2)
        splitter.abort()
        self.assertFalse(out_dir.exists())

    def test_audio_mime_types_and_join_with_sha256_verification(self):
        expected = {
            "song.mp3": "audio/mpeg",
            "track.m4a": "audio/mp4",
            "hi_res.flac": "audio/flac",
            "studio.wav": "audio/wav",
            "voice.ogg": "audio/ogg",
            "chat.opus": "audio/opus",
            "radio.aac": "audio/aac",
            "old.wma": "audio/x-ms-wma",
            "master.aiff": "audio/aiff",
            "lossless.alac": "audio/mp4",
        }
        dummy = self._tmp_path / "dummy.bin"
        dummy.write_bytes(b"0")
        for fname, mime in expected.items():
            self.assertEqual(media_utils.detect_media_type(fname), "audio")
            _attrs, _thumb, _stream, actual_mime = media_utils.prepare_telegram_media_attributes(
                str(dummy), fname, media_type="auto", force_document=False
            )
            self.assertEqual(actual_mime, mime, fname)

        # Binary split -> RESTORE_INFO.txt -> lossless join + SHA-256 verification via API
        src = self._tmp_path / "album.flac"
        payload = bytes((i * 17 + 11) % 251 for i in range(int(2.2 * 1024 * 1024)))
        src.write_bytes(payload)
        parts_dir = self._tmp_path / "flac_parts"
        parts = media_utils.split_file_binary(str(src), 1024 * 1024, parts_dir, original_name="album.flac")
        info = media_utils.write_restore_info_file("album.flac", parts, parts_dir)
        self.assertTrue(Path(info["path"]).exists())

        out_file = self._tmp_path / "rebuilt_album.flac"
        join_resp = self.client.post("/api/join-local", json={"parts_dir": str(parts_dir), "output_path": str(out_file)})
        self.assertEqual(join_resp.status_code, 200, join_resp.text)
        body = join_resp.json()
        self.assertTrue(body["verified"])
        self.assertEqual(body["parts_count"], 3)
        self.assertEqual(out_file.read_bytes(), payload)

        # Corrupt one part -> SHA-256 mismatch must fail cleanly
        first_part = Path(parts[0]["path"])
        raw0 = bytearray(first_part.read_bytes())
        raw0[0] ^= 0xFF
        first_part.write_bytes(bytes(raw0))
        bad_resp = self.client.post("/api/join-local", json={"parts_dir": str(parts_dir), "output_path": str(self._tmp_path / "bad.flac")})
        self.assertEqual(bad_resp.status_code, 400)
        self.assertFalse((self._tmp_path / "bad.flac").exists())
