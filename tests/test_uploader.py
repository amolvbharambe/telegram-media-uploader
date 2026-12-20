import os
import sys
import time
import asyncio
import unittest
from pathlib import Path

# Add project root to path
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from app import config, db
from app.config import DATA_DIR, UPLOADS_DIR
from app.resumable_uploader import ResumableUploader
from telethon.tl.types import InputFile, InputFileBig

class MockTelegramMessage:
    def __init__(self, msg_id=9999):
        self.id = msg_id

class MockTelegramClient:
    """Mock TelegramClient for testing chunk uploads and resumption."""
    def __init__(self, fail_on_part: int = -1):
        self.fail_on_part = fail_on_part
        self.uploaded_parts = []
        self.sent_files = []

    def is_connected(self):
        return True

    async def is_user_authorized(self):
        return True

    async def __call__(self, request):
        # request is SaveBigFilePartRequest or SaveFilePartRequest
        part_index = request.file_part
        if part_index == self.fail_on_part:
            raise ConnectionError(f"Simulated network drop on part {part_index}!")
        self.uploaded_parts.append(part_index)
        return True

    async def get_input_entity(self, entity):
        return entity

    async def send_file(self, entity, file, **kwargs):
        self.sent_files.append((entity, file, kwargs))
        return MockTelegramMessage(msg_id=777)

class TestResumableUploader(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        # Use a fresh test db
        await db.init_db()
        self.test_file = DATA_DIR / "test_sample_media.dat"
        # 1.5 MB file (3 parts with 512KB chunk size)
        self.test_size = int(1.5 * 1024 * 1024)
        with open(self.test_file, "wb") as f:
            f.write(os.urandom(self.test_size))

    async def asyncTearDown(self):
        if self.test_file.exists():
            self.test_file.unlink()

    async def test_resumable_upload_after_failure(self):
        """
        Verify that when an upload fails mid-way, already uploaded parts
        remain saved in SQLite and the subsequent resume only uploads missing parts.
        """
        chunk_size = 512 * 1024
        total_parts = (self.test_size + chunk_size - 1) // chunk_size
        self.assertEqual(total_parts, 3)

        # Create task in DB
        task_id = await db.create_task(
            file_path=str(self.test_file),
            file_name=self.test_file.name,
            file_size=self.test_size,
            file_id=1234567890123456,
            target_chat="@testchannel",
            chunk_size=chunk_size,
            total_parts=total_parts
        )

        # 1. First run: Mock client simulates network drop on part 1
        mock_client_1 = MockTelegramClient(fail_on_part=1)
        uploader_1 = ResumableUploader(
            client=mock_client_1,
            task_id=task_id,
            max_concurrent=1  # sequential for strict part checking
        )

        with self.assertRaises(ConnectionError):
            await uploader_1.upload()

        # Part 0 should have uploaded successfully
        completed_parts = await db.get_completed_parts(task_id)
        self.assertIn(0, completed_parts)
        self.assertNotIn(1, completed_parts)
        self.assertNotIn(2, completed_parts)
        self.assertEqual(mock_client_1.uploaded_parts, [0])

        # 2. Second run: Resume! Mock client has no failure
        mock_client_2 = MockTelegramClient(fail_on_part=-1)
        uploader_2 = ResumableUploader(
            client=mock_client_2,
            task_id=task_id,
            max_concurrent=1
        )

        msg_id = await uploader_2.upload()
        self.assertEqual(msg_id, 777)

        # Crucial check: mock_client_2 should NOT have uploaded part 0 again!
        # It should ONLY have uploaded part 1 and part 2!
        self.assertEqual(sorted(mock_client_2.uploaded_parts), [1, 2])

        # Verify all 3 parts are recorded in database
        final_parts = await db.get_completed_parts(task_id)
        self.assertEqual(final_parts, {0, 1, 2})

        # Verify task is completed
        task = await db.get_task(task_id)
        self.assertEqual(task["status"], "completed")
        self.assertEqual(task["message_id"], 777)
        self.assertEqual(task["bytes_uploaded"], self.test_size)

    async def test_skip_all_if_already_completed(self):
        """
        If all parts are already uploaded, uploader should jump directly to send_file.
        """
        chunk_size = 512 * 1024
        total_parts = (self.test_size + chunk_size - 1) // chunk_size

        task_id = await db.create_task(
            file_path=str(self.test_file),
            file_name=self.test_file.name,
            file_size=self.test_size,
            file_id=9876543210987654,
            target_chat="@mychannel",
            chunk_size=chunk_size,
            total_parts=total_parts
        )

        # Mark all parts as pre-completed in DB
        for p in range(total_parts):
            await db.record_part_upload(task_id, p, chunk_size, time.time())

        mock_client = MockTelegramClient()
        uploader = ResumableUploader(client=mock_client, task_id=task_id)
        msg_id = await uploader.upload()

        self.assertEqual(msg_id, 777)
        # 0 chunks should have been uploaded to Telegram
        self.assertEqual(mock_client.uploaded_parts, [])
        self.assertEqual(len(mock_client.sent_files), 1)

    async def test_resolve_entity_matching(self):
        """Test entity resolution with integer, username, and dialog title matching."""
        mock_client = MockTelegramClient()
        uploader = ResumableUploader(client=mock_client, task_id=999)

        # 1. 'me'
        self.assertEqual(await uploader.resolve_entity("me"), "me")
        # 2. Integer ID
        self.assertEqual(await uploader.resolve_entity("-1001234567890"), -1001234567890)
        self.assertEqual(await uploader.resolve_entity(123456), 123456)
        # 3. Username
        self.assertEqual(await uploader.resolve_entity("@mychannel"), "@mychannel")

    async def test_migrated_group_resolves_to_supergroup_and_retries_peer_error(self):
        """Legacy basic groups upgraded to supergroups must resolve to InputPeerChannel and recover PeerIdInvalidError."""
        from telethon import errors
        from telethon.tl.types import Chat, InputChannel, InputPeerChannel, InputPeerChat

        class MigratedGroupClient:
            def __init__(self, fail_first_send: bool = False):
                self.fail_first_send = fail_first_send
                self.uploaded_parts = []
                self.sent_entities = []

            async def __call__(self, req):
                self.uploaded_parts.append(req.file_part)
                return True

            async def get_input_entity(self, entity):
                if isinstance(entity, int) and entity == -500000123:
                    return InputPeerChat(500000123)
                return entity

            async def get_entity(self, entity):
                if isinstance(entity, (int, InputPeerChat)):
                    return Chat(
                        id=500000123,
                        title="Test Upgraded Group",
                        photo=None,
                        participants_count=0,
                        date=None,
                        version=1,
                        deactivated=True,
                        migrated_to=InputChannel(channel_id=100000456, access_hash=999999),
                    )
                return entity

            async def send_file(self, entity, file, **kwargs):
                self.sent_entities.append(entity)
                if self.fail_first_send and isinstance(entity, InputPeerChat):
                    raise errors.PeerIdInvalidError(request=None)
                return MockTelegramMessage(msg_id=8888)

        chunk_size = 512 * 1024
        total_parts = (self.test_size + chunk_size - 1) // chunk_size
        task_id = await db.create_task(
            file_path=str(self.test_file),
            file_name=self.test_file.name,
            file_size=self.test_size,
            file_id=112233445566,
            target_chat="-500000123",
            chunk_size=chunk_size,
            total_parts=total_parts,
        )
        for p in range(total_parts):
            await db.record_part_upload(task_id, p, chunk_size, time.time())

        client = MigratedGroupClient()
        uploader = ResumableUploader(client=client, task_id=task_id)
        msg_id = await uploader.upload()
        self.assertEqual(msg_id, 8888)
        self.assertIsInstance(client.sent_entities[0], InputPeerChannel)
        self.assertEqual(client.sent_entities[0].channel_id, 100000456)

        # Duplicate check & known_dialogs should link legacy ID to upgraded supergroup ID
        dialogs = await db.get_known_dialogs()
        dialog_ids = {str(d["id"]) for d in dialogs}
        self.assertNotIn("-500000123", dialog_ids)
        self.assertIn("-100100000456", dialog_ids)
        completed_via_new_id = await db.get_completed_tasks_by_chat("-100100000456")
        self.assertTrue(any(t["id"] == task_id for t in completed_via_new_id))

    async def test_moved_uploads_path_resolution_and_checkpoint(self):
        migrated_file = UPLOADS_DIR / "split_job" / "video.part001"
        migrated_file.parent.mkdir(parents=True, exist_ok=True)
        migrated_file.write_bytes(b"chunkdata")

        old_abs_path = "/Users/example/old_workspace/data/uploads/split_job/video.part001"
        self.assertEqual(
            Path(config.resolve_uploads_path(old_abs_path)).resolve(),
            migrated_file.resolve(),
        )

        task_id = await db.create_task(
            file_path=old_abs_path,
            file_name="video.part001",
            file_size=9,
            file_id=777123,
            target_chat="-1001234567890",
            chunk_size=524288,
            total_parts=1,
        )
        self.assertTrue(task_id > 0)
        protected = await db.get_protected_upload_paths()
        self.assertIn(str(migrated_file.resolve()), protected)
        await db.checkpoint_db()

    async def test_parallel_mtproto_senders_and_fallback(self):
        class FakeExtraSender:
            def __init__(self, fail_on_part=None):
                self.fail_on_part = fail_on_part
                self.parts = []
                self.disconnected = False

            def send(self, req):
                async def _do():
                    await asyncio.sleep(0.01)
                    if self.fail_on_part is not None and req.file_part == self.fail_on_part:
                        raise ConnectionError("Simulated extra socket drop")
                    self.parts.append(req.file_part)
                    return True
                return asyncio.create_task(_do())

            async def disconnect(self):
                self.disconnected = True

        # Create a 6-part file so all 3 sockets get work
        big_file = UPLOADS_DIR / "parallel_test.bin"
        chunk_size = 512 * 1024
        big_file.write_bytes(b"p" * (chunk_size * 6))
        try:
            task_id = await db.create_task(
                file_path=str(big_file),
                file_name=big_file.name,
                file_size=chunk_size * 6,
                file_id=44556677,
                target_chat="@parallel_test",
                chunk_size=chunk_size,
                total_parts=6,
            )
            class SlowPrimaryClient(MockTelegramClient):
                async def __call__(self, request):
                    await asyncio.sleep(0.01)
                    return await super().__call__(request)

            primary_client = SlowPrimaryClient()
            extra_ok = FakeExtraSender()
            extra_flaky = FakeExtraSender(fail_on_part=2)

            uploader = ResumableUploader(
                client=primary_client,
                task_id=task_id,
                max_concurrent=3,
                parallel_sockets=3,
            )

            async def _fake_open(_needed):
                return [extra_ok, extra_flaky]

            uploader._open_extra_senders = _fake_open
            msg_id = await uploader.upload()
            self.assertEqual(msg_id, 777)
            self.assertEqual(uploader.active_socket_count, 3)
            # Both extra senders must be disconnected cleanly on completion
            self.assertTrue(extra_ok.disconnected)
            self.assertTrue(extra_flaky.disconnected)
            # All 6 parts (0..5) must be recorded in DB and distributed across sockets + fallback
            completed = await db.get_completed_parts(task_id)
            self.assertEqual(completed, {0, 1, 2, 3, 4, 5})
            primary_parts = list(primary_client.uploaded_parts)
            self.assertTrue(len(extra_ok.parts) >= 1)
            self.assertIn(2, primary_parts)  # failed part fell back to primary client
        finally:
            if big_file.exists():
                big_file.unlink()

    async def test_caption_includes_filename_and_calls_send_gate(self):
        chunk_size = 512 * 1024
        total_parts = (self.test_size + chunk_size - 1) // chunk_size
        t_empty = await db.create_task(
            file_path=str(self.test_file),
            file_name="clip_001.mp4",
            file_size=self.test_size,
            file_id=919191,
            target_chat="@captest",
            caption="",
            chunk_size=chunk_size,
            total_parts=total_parts,
        )
        t_with_cap = await db.create_task(
            file_path=str(self.test_file),
            file_name="clip_002.mp4",
            file_size=self.test_size,
            file_id=919192,
            target_chat="@captest",
            caption="Trip day 1",
            chunk_size=chunk_size,
            total_parts=total_parts,
        )
        for p in range(total_parts):
            await db.record_part_upload(t_empty, p, chunk_size, time.time())
            await db.record_part_upload(t_with_cap, p, chunk_size, time.time())

        gate_called = []
        async def _gate():
            gate_called.append(True)

        client = MockTelegramClient()
        u1 = ResumableUploader(client=client, task_id=t_empty, include_filename_in_caption=True, before_send_gate=_gate)
        await u1.upload()
        u2 = ResumableUploader(client=client, task_id=t_with_cap, include_filename_in_caption=True, before_send_gate=_gate)
        await u2.upload()

        self.assertEqual(len(gate_called), 2)
        self.assertEqual(client.sent_files[0][2]["caption"], "clip_001.mp4")
        self.assertEqual(client.sent_files[1][2]["caption"], "Trip day 1\n📎 clip_002.mp4")

    async def test_inline_flood_wait_recovers_without_aborting_or_killing_sockets(self):
        from telethon import errors as tg_errors
        from app.rate_limiter import rate_limiter

        class FloodOnceClient(MockTelegramClient):
            def __init__(self):
                super().__init__()
                self.flooded = False

            async def __call__(self, request):
                if request.file_part == 1 and not self.flooded:
                    self.flooded = True
                    err = tg_errors.FloodWaitError(request=None, capture=1)
                    raise err
                return await super().__call__(request)

        chunk_size = 512 * 1024
        total_parts = (self.test_size + chunk_size - 1) // chunk_size
        task_id = await db.create_task(
            file_path=str(self.test_file),
            file_name="flood_recovery.bin",
            file_size=self.test_size,
            file_id=818181,
            target_chat="@floodtest",
            chunk_size=chunk_size,
            total_parts=total_parts,
        )
        prev_target = rate_limiter.get_target_rpcs()
        client = FloodOnceClient()
        uploader = ResumableUploader(client=client, task_id=task_id, max_concurrent=2, parallel_sockets=1)
        msg_id = await uploader.upload()
        self.assertEqual(msg_id, 777)
        self.assertTrue(client.flooded)
        self.assertEqual(await db.get_completed_parts(task_id), {0, 1, 2})
        # Adaptive pacer must have stepped down target RPCs after FloodWait
        self.assertLessEqual(rate_limiter.get_target_rpcs(), prev_target)

if __name__ == "__main__":
    unittest.main()
