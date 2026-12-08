import asyncio
import hashlib
import io
import json
from pathlib import Path
import tempfile
import threading
import time
import unittest
from unittest.mock import patch
from urllib.parse import parse_qs, urlparse

from PIL import Image, ImageDraw, ImageFont
import capture
import config
from store import Store
from transport import multipart, upload, upload_segment


class OutboxTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.directory = Path(self.temp.name)
        self.store = Store(self.directory)

    def add(self):
        return self.store.add("2026-09-16T00:00:00Z", dict(device_id="pc-test", capture_id="a" * 32,
                              monitor_id="DISPLAY1", width=1920, height=1080), b"png")

    def test_identical_frames_remain_distinct_across_restart(self):
        first, second = self.add(), self.add()
        self.assertNotEqual(first, second)
        self.assertEqual(Store(self.directory).stats()["pending"], 2)

    def test_failed_send_retains_frame_and_delays_retry(self):
        record_id = self.add()
        self.store.failed(record_id, 0, "offline")
        self.assertIsNone(self.store.next())
        self.assertEqual(self.store.get(record_id)["png"], b"png")
        self.store.retry_now()
        self.assertEqual(self.store.next()["id"], record_id)

    def test_prepare_is_durable_until_receipt(self):
        record_id = self.add()
        self.store.prepared(record_id, "文字", b"jpeg")
        row = Store(self.directory).get(record_id)
        self.assertEqual(row["ocr_text"], "文字")
        self.assertEqual(row["jpeg"], b"jpeg")
        self.assertIsNone(row["png"])
        self.store.acknowledge(record_id)
        self.assertEqual(self.store.stats()["pending"], 0)

    def test_caption_copy_is_kept_until_receipt(self):
        record_id = self.add()
        self.store.prepared(record_id, "文字", b"jpeg", b"small")
        self.assertEqual(Store(self.directory).get(record_id)["caption_jpeg"], b"small")
        self.assertEqual(self.store.stats()["bytes"], len(b"jpeg") + len(b"small"))

    def test_outbox_from_before_the_caption_copy_still_opens(self):
        import sqlite3
        older = self.directory / "older"
        older.mkdir()
        db = sqlite3.connect(older / "outbox.sqlite3")
        db.executescript("""
            CREATE TABLE captures (
                id TEXT PRIMARY KEY, taken_at TEXT NOT NULL, metadata TEXT NOT NULL,
                png BLOB, jpeg BLOB, ocr_text TEXT,
                attempts INTEGER NOT NULL DEFAULT 0, retry_at REAL NOT NULL DEFAULT 0,
                error TEXT, created REAL NOT NULL);
            INSERT INTO captures(id,taken_at,metadata,jpeg,ocr_text,created)
            VALUES('pc_old','2026-09-16T00:00:00Z','{}',x'ffd8','文字',1);
        """)
        db.commit()
        db.close()
        store = Store(older)
        self.assertIsNone(store.get("pc_old")["caption_jpeg"])
        Store(older)  # Opening twice must not try to add the column again.

    def test_two_screens_every_time_even_without_change(self):
        screens = [("left", (-1920, 0, 0, 1080)), ("right", (0, 0, 2560, 1440))]
        with patch.object(capture, "desktop_available", return_value=True), patch.object(capture, "monitors", return_value=screens), patch.object(capture.ImageGrab, "grab", return_value=Image.new("RGB", (50, 30))):
            self.assertEqual(capture.take(self.store, "pc-test"), 2)
            self.assertEqual(capture.take(self.store, "pc-test"), 2)
        with self.store.connect() as db:
            rows = db.execute("SELECT metadata FROM captures ORDER BY created").fetchall()
        meta = [json.loads(r[0]) for r in rows]
        self.assertEqual(len(meta), 4)
        self.assertEqual(meta[0]["capture_id"], meta[1]["capture_id"])
        self.assertNotEqual(meta[0]["capture_id"], meta[2]["capture_id"])

    def test_locked_desktop_does_not_create_fake_frame(self):
        with patch.object(capture, "desktop_available", return_value=False):
            self.assertEqual(capture.take(self.store, "pc-test"), 0)

    def test_bad_receipt_is_not_success(self):
        record_id = self.add()
        self.store.prepared(record_id, "画面", b"jpeg")
        class Response:
            status = 200
            def __enter__(self): return self
            def __exit__(self, *args): pass
            def read(self, *args): return b'{"photo_id":"wrong","source":"r1"}'
        class Opener:
            def open(self, req, **kwargs):
                response = Response()
                if req.get_method() == "GET":
                    response.read = lambda *args: b'{"ok":true,"desktop_upload":1}'
                return response
        with self.assertRaises(RuntimeError):
            upload(dict(endpoint="http://localhost:8787", access_id="", token="test"), self.store.get(record_id), Opener())
        self.assertEqual(self.store.stats()["pending"], 1)

    def test_old_server_never_receives_screenshot_bytes(self):
        record_id = self.add()
        self.store.prepared(record_id, "画面", b"jpeg")
        methods = []
        class Response:
            status = 200
            def __enter__(self): return self
            def __exit__(self, *args): pass
            def read(self, *args): return b'{"ok":true}'
        class Opener:
            def open(self, req, **kwargs):
                methods.append(req.get_method())
                return Response()
        with self.assertRaisesRegex(RuntimeError, "未対応"):
            upload(dict(endpoint="http://localhost:8787", access_id="", token="test"), self.store.get(record_id), Opener())
        self.assertEqual(methods, ["GET"])

    def test_caption_copy_travels_as_its_own_part(self):
        body, _ = multipart(b"ORIGINAL", {"ocr_text": ""}, b"SMALL")
        self.assertIn(b'name="caption_image"; filename="caption.jpg"\r\nContent-Type: image/jpeg\r\n\r\nSMALL\r\n', body)
        self.assertIn(b'name="image"; filename="screen.jpg"\r\nContent-Type: image/jpeg\r\n\r\nORIGINAL\r\n', body)
        body, _ = multipart(b"ORIGINAL", {"ocr_text": ""}, None)
        self.assertNotIn(b"caption_image", body)

    def test_upload_sends_the_caption_copy_it_has(self):
        record_id = self.add()
        self.store.prepared(record_id, "画面", b"jpeg", b"small")
        sent = []
        class Response:
            status = 201
            def __enter__(self): return self
            def __exit__(self, *args): pass
            def read(self, *args): return json.dumps({"photo_id": record_id, "source": "desktop"}).encode()
        class Opener:
            def open(self, req, **kwargs):
                response = Response()
                if req.get_method() == "GET":
                    response.status = 200
                    response.read = lambda *args: b'{"ok":true,"desktop_upload":1}'
                else:
                    sent.append(req.data)
                return response
        upload(dict(endpoint="http://localhost:8787", access_id="", token="test"), self.store.get(record_id), Opener())
        self.assertIn(b'name="caption_image"', sent[0])

    def test_default_interval_is_one_minute(self):
        self.assertEqual(config.defaults()["interval_seconds"], 60)

    def test_second_instance_is_told_the_first_is_running(self):
        from agent import single_instance
        first = single_instance(self.directory)
        self.assertIsNotNone(first)
        try:
            # Reading the locked byte used to raise PermissionError here,
            # which surfaced as a startup failure instead of this answer.
            self.assertIsNone(single_instance(self.directory))
        finally:
            first.close()
        again = single_instance(self.directory)
        self.assertIsNotNone(again)
        again.close()

    def test_resume_wake_does_not_capture_twice_immediately(self):
        from agent import Agent
        service = Agent(self.directory, {**config.defaults(), "token": "test", "interval_seconds": 0.2})
        stamps = []
        def captured(*args):
            stamps.append(time.monotonic())
            if len(stamps) == 3:
                service.stop.set()
            return 1
        # A pending resume signal at a due time caused two immediate frames.
        service.wake.set()
        with patch("agent.take", side_effect=captured):
            thread = threading.Thread(target=service.capture_loop)
            thread.start()
            thread.join(timeout=3)
            service.stop.set()
            thread.join(timeout=1)
        self.assertEqual(len(stamps), 3)
        self.assertTrue(all(b - a >= 0.15 for a, b in zip(stamps, stamps[1:])), stamps)

    def test_dpapi_roundtrip_does_not_store_plain_credentials(self):
        configured = {**config.defaults(), "token": "test-secret-123", "access_id": "test-id", "access_secret": "test-access-secret"}
        config.save(configured, self.directory)
        self.assertEqual(config.load(self.directory), configured)
        self.assertNotIn("test-secret-123", (self.directory / "config.json").read_text())

    def test_only_localhost_may_use_plain_http(self):
        configured = {**config.defaults(), "token": "test", "endpoint": "http://example.com"}
        with self.assertRaises(ValueError): config.validate(configured)
        configured["endpoint"] = "http://127.0.0.1:8787"
        config.validate(configured)


class FakeServer:
    """An opener that answers /health with `health` and records every request."""

    def __init__(self, health, receipt=None):
        self.health, self.receipt, self.requests = health, receipt, []

    def open(self, req, **kwargs):
        self.requests.append(req)
        body = self.health if req.get_method() == "GET" else self.receipt(req)
        class Response:
            status = 200
            def __enter__(self): return self
            def __exit__(self, *args): pass
            def read(self, *args): return json.dumps(body).encode()
        return Response()


class AudioOutboxTests(unittest.TestCase):
    config = dict(endpoint="http://localhost:8787", access_id="", token="test")

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.directory = Path(self.temp.name)
        self.store = Store(self.directory)

    def add(self, confirmed=True, device="pc-0123456789abcdef-mic"):
        return self.store.add_audio(device, "2026-10-21T10:00:00.000+09:00", "2026-10-21T10:01:00.000+09:00",
                                    b"RIFFwav", "ICAg", confirmed)

    def test_audio_id_is_accepted_by_the_server(self):
        self.assertRegex(self.add(), r"^pca_[0-9a-f]{32}$")

    def test_unconfirmed_audio_is_never_sent(self):
        self.add(confirmed=False)
        self.assertIsNone(self.store.next_audio())
        self.assertEqual(self.store.stats()["audio_pending"], 1)

    def test_confirm_then_send_then_acknowledge_removes(self):
        record_id = self.add(confirmed=False)
        self.store.confirm_audio()
        row = self.store.next_audio()
        self.assertEqual(row["id"], record_id)
        self.store.acknowledge_audio(record_id)
        self.assertIsNone(self.store.next_audio())
        self.assertEqual(self.store.stats()["audio_pending"], 0)

    def test_failed_send_is_delayed_and_kept(self):
        record_id = self.add()
        self.store.failed_audio(record_id, 0, "送信HTTP 500")
        self.assertIsNone(self.store.next_audio())
        self.store.retry_now()
        self.assertEqual(self.store.next_audio()["error"], "送信HTTP 500")

    def test_discard_removes_only_unconfirmed(self):
        kept = self.add(confirmed=True)
        self.add(confirmed=False)
        self.assertEqual(self.store.discard_unconfirmed_audio(), 1)
        self.assertEqual(self.store.next_audio()["id"], kept)
        self.assertEqual(self.store.stats()["audio_pending"], 1)

    def test_leftover_unconfirmed_is_discarded_on_open(self):
        self.add(confirmed=False)
        kept = self.add(confirmed=True)
        reopened = Store(self.directory)
        self.assertEqual(reopened.stats()["audio_pending"], 1)
        self.assertEqual(reopened.next_audio()["id"], kept)

    def test_old_server_never_receives_audio_bytes(self):
        self.add()
        server = FakeServer({"ok": True, "desktop_upload": 1})
        with self.assertRaisesRegex(RuntimeError, "未対応"):
            upload_segment(self.config, self.store.next_audio(), server)
        self.assertEqual([r.get_method() for r in server.requests], ["GET"])

    def test_segment_receipt_must_match(self):
        self.add()
        server = FakeServer({"ok": True, "desktop_audio": 1}, lambda req: {"segment_id": "other"})
        with self.assertRaises(RuntimeError):
            upload_segment(self.config, self.store.next_audio(), server)

    def test_segment_query_carries_device_rms_and_sha(self):
        record_id = self.add()
        server = FakeServer({"ok": True, "desktop_audio": 1}, lambda req: {"segment_id": record_id, "status": "pending"})
        upload_segment(self.config, self.store.next_audio(), server)
        put = server.requests[1]
        url = urlparse(put.full_url)
        query = parse_qs(url.query)
        self.assertEqual(put.get_method(), "PUT")
        self.assertEqual(url.path, "/v1/segments/" + record_id)
        self.assertEqual(put.data, b"RIFFwav")
        self.assertEqual(put.get_header("Content-type"), "audio/wav")
        self.assertEqual(put.get_header("Authorization"), "Bearer test")
        self.assertEqual({k: v[0] for k, v in query.items()}, dict(
            started_at="2026-10-21T10:00:00.000+09:00", ended_at="2026-10-21T10:01:00.000+09:00",
            device_id="pc-0123456789abcdef-mic", codec="wav", sample_rate="16000", channels="1", rms="ICAg",
            sha256=hashlib.sha256(b"RIFFwav").hexdigest()))


class AgentAudioSendTests(unittest.TestCase):
    def setUp(self):
        from agent import Agent
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.agent = Agent(Path(self.temp.name), {**config.defaults(), "token": "test",
                                                  "endpoint": "http://localhost:8787"})
        self.store = self.agent.store

    def add(self):
        return self.store.add_audio("pc-0123456789abcdef-out", "2026-10-21T10:00:00.000+09:00",
                                    "2026-10-21T10:01:00.000+09:00", b"RIFF", "ICAg", True)

    def test_sent_audio_leaves_the_outbox(self):
        record_id = self.add()
        with patch("agent.upload_segment", return_value={"segment_id": record_id}) as sent:
            self.assertTrue(self.agent.process_audio_one())
        self.assertEqual(sent.call_args.args[1]["id"], record_id)
        self.assertEqual(self.store.stats()["audio_pending"], 0)

    def test_failed_audio_stays_for_retry(self):
        self.add()
        with patch("agent.upload_segment", side_effect=RuntimeError("サーバに接続できません。再送待ちです")):
            self.assertTrue(self.agent.process_audio_one())
        self.assertEqual(self.store.stats()["audio_pending"], 1)
        self.assertIsNone(self.store.next_audio())  # backing off
        self.assertEqual(self.agent.send_status, "サーバに接続できません。再送待ちです")

    def test_nothing_to_send(self):
        self.assertFalse(self.agent.process_audio_one())

    def test_shutdown_waits_for_the_recorder_to_save(self):
        saved = threading.Event()
        class SlowRecorder:
            status = ""
            def __init__(self, store, snapshot, ask, paused, stop):
                self.stop = stop
            def run(self):
                self.stop.wait()
                time.sleep(0.3)       # writing the last minute to SQLite
                saved.set()
        with patch("agent.MeetingRecorder", SlowRecorder), patch.object(self.agent, "capture_loop", lambda: None), \
                patch.object(self.agent, "send_loop", lambda: None):
            self.agent.start()
            self.agent.shutdown()
        self.assertTrue(saved.is_set())


class MaskTests(unittest.TestCase):
    # Stacks are (masked, rect) from the front window to the back one.

    def test_only_the_uncovered_part_is_black(self):
        stack = [(False, (100, 0, 300, 200)), (True, (0, 0, 200, 200))]
        self.assertEqual(capture.black_regions(stack), [(0, 0, 100, 200)])

    def test_fully_covered_window_leaves_nothing(self):
        stack = [(False, (0, 0, 500, 500)), (True, (100, 100, 200, 200))]
        self.assertEqual(capture.black_regions(stack), [])

    def test_window_behind_does_not_cover(self):
        stack = [(True, (0, 0, 200, 200)), (False, (0, 0, 500, 500))]
        self.assertEqual(capture.black_regions(stack), [(0, 0, 200, 200)])

    def test_several_masked_windows_stay_black_where_seen(self):
        stack = [(True, (150, 0, 250, 100)), (False, (100, 0, 200, 100)), (True, (0, 0, 200, 100))]
        regions = capture.black_regions(stack)
        black = {(x, y) for x in range(0, 300, 10) for y in range(0, 100, 10)
                 if any(l <= x < r and t <= y < b for l, t, r, b in regions)}
        expected = {(x, y) for x in range(0, 300, 10) for y in range(0, 100, 10) if x < 100 or 150 <= x < 250}
        self.assertEqual(black, expected)

    def test_hole_in_the_middle_leaves_a_frame(self):
        stack = [(False, (40, 40, 60, 60)), (True, (0, 0, 100, 100))]
        regions = capture.black_regions(stack)
        self.assertEqual(sum((r - l) * (b - t) for l, t, r, b in regions), 100 * 100 - 20 * 20)

    def test_paint_uses_each_screen_coordinates(self):
        left = Image.new("RGB", (100, 50), "white")
        right = Image.new("RGB", (100, 50), "white")
        regions = [(-20, 10, 30, 20)]  # straddles both screens
        capture.paint(left, (-100, 0, 0, 50), regions)
        capture.paint(right, (0, 0, 100, 50), regions)
        self.assertEqual(left.getpixel((80, 15)), (0, 0, 0))
        self.assertEqual(left.getpixel((79, 15)), (255, 255, 255))
        self.assertEqual(left.getpixel((99, 15)), (0, 0, 0))
        self.assertEqual(right.getpixel((29, 19)), (0, 0, 0))
        self.assertEqual(right.getpixel((30, 15)), (255, 255, 255))
        self.assertEqual(right.getpixel((10, 20)), (255, 255, 255))


class MaskedCaptureTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.store = Store(Path(self.temp.name))

    def run_take(self, stacks):
        screens = [("one", (0, 0, 100, 100))]
        grabs = []
        def grab(**kwargs):
            grabs.append(kwargs)
            return Image.new("RGB", (100, 100), "white")
        with patch.object(capture, "desktop_available", return_value=True), patch.object(capture, "monitors", return_value=screens), \
                patch.object(capture.ImageGrab, "grab", side_effect=grab), patch.object(capture, "window_stack", side_effect=stacks):
            capture.take(self.store, "pc-test", ["Secret.exe"])
        image = Image.open(io.BytesIO(self.store.next()["png"]))
        return image, len(grabs)

    def test_stored_frame_is_already_black(self):
        stack = ((True, (0, 0, 50, 100)),)
        image, grabs = self.run_take([stack, stack])
        self.assertEqual(grabs, 1)
        self.assertEqual(image.getpixel((49, 50)), (0, 0, 0))
        self.assertEqual(image.getpixel((50, 50)), (255, 255, 255))

    def test_windows_changed_while_grabbing_takes_it_again(self):
        moved, still = ((True, (0, 0, 10, 10)),), ((True, (0, 0, 50, 100)),)
        image, grabs = self.run_take([moved, still, still, still])
        self.assertEqual(grabs, 2)
        self.assertEqual(image.getpixel((5, 50)), (0, 0, 0))

    def test_still_changing_blacks_both_positions(self):
        a, b, c, d = (((True, (x, 0, x + 10, 10)),) for x in (0, 20, 40, 60))
        image, grabs = self.run_take([a, b, c, d])
        self.assertEqual(grabs, 2)
        self.assertEqual(image.getpixel((45, 5)), (0, 0, 0))
        self.assertEqual(image.getpixel((65, 5)), (0, 0, 0))
        self.assertEqual(image.getpixel((5, 5)), (255, 255, 255))

    def test_masked_apps_are_matched_without_case(self):
        with patch.object(capture, "window_stack", return_value=()) as stack, \
                patch.object(capture, "desktop_available", return_value=True), patch.object(capture, "monitors", return_value=[]):
            capture.take(self.store, "pc-test", ["Secret.EXE", "other.exe"])
        self.assertEqual(stack.call_args[0][0], {"secret.exe", "other.exe"})

    def test_full_path_picks_one_install_of_the_same_exe(self):
        stable, nightly = r"c:\program files\mozilla firefox\firefox.exe", r"c:\program files\firefox nightly\firefox.exe"
        masked = capture.normalized(["C:/Program Files/Mozilla Firefox/firefox.exe"])
        self.assertTrue(capture.matches(stable, masked))
        self.assertFalse(capture.matches(nightly, masked))
        masked = capture.normalized(["Firefox.exe"])
        self.assertTrue(capture.matches(stable, masked))
        self.assertTrue(capture.matches(nightly, masked))
        self.assertFalse(capture.matches("", masked))


class MaskedAppsConfigTests(unittest.TestCase):
    def test_exe_names_are_required(self):
        configured = {**config.defaults(), "token": "test", "endpoint": "http://localhost:8787"}
        configured["masked_apps"] = ["KeePassXC.exe", "1Password.exe", r"C:\Program Files\Mozilla Firefox\firefox.exe",
                                     "C:/Program Files/Google/Chrome/Application/chrome.exe"]
        config.validate(configured)
        for bad in ([r"Apps\KeePassXC.exe"], [r"\\server\share\x.exe"], [r"C:\Apps\KeePassXC"], ["KeePassXC"], [""], "KeePassXC.exe"):
            configured["masked_apps"] = bad
            with self.assertRaises(ValueError):
                config.validate(configured)

    def test_config_from_before_masking_still_loads(self):
        with tempfile.TemporaryDirectory() as directory:
            configured = {**config.defaults(), "token": "test", "endpoint": "http://localhost:8787"}
            config.save(configured, Path(directory))
            path = Path(directory) / "config.json"
            saved = json.loads(path.read_text(encoding="utf-8"))
            del saved["masked_apps"]
            path.write_text(json.dumps(saved), encoding="utf-8")
            self.assertEqual(config.load(Path(directory))["masked_apps"], [])


class MeetingConfigTests(unittest.TestCase):
    def configured(self, **changes):
        return {**config.defaults(), "token": "test", "endpoint": "http://localhost:8787", **changes}

    def test_meeting_settings_default_off(self):
        defaults = config.defaults()
        self.assertEqual({k: defaults[k] for k in ("meeting_enabled", "meeting_window", "meeting_need",
                                                    "meeting_quiet", "meeting_ask_timeout")},
                         dict(meeting_enabled=False, meeting_window=45, meeting_need=30,
                              meeting_quiet=180, meeting_ask_timeout=60))
        self.assertIsInstance(defaults["meeting_threshold"], int)
        config.validate(self.configured())

    def test_config_from_before_meeting_still_loads(self):
        with tempfile.TemporaryDirectory() as directory:
            config.save(self.configured(), Path(directory))
            path = Path(directory) / "config.json"
            saved = json.loads(path.read_text(encoding="utf-8"))
            for key in [k for k in saved if k.startswith("meeting_")]:
                del saved[key]
            path.write_text(json.dumps(saved), encoding="utf-8")
            loaded = config.load(Path(directory))
            self.assertFalse(loaded["meeting_enabled"])
            self.assertEqual(loaded["meeting_quiet"], 180)

    def test_meeting_need_cannot_exceed_window(self):
        with self.assertRaises(ValueError):
            config.validate(self.configured(meeting_window=40, meeting_need=41))

    def test_meeting_numbers_are_bounded_integers(self):
        for key, bad in [("meeting_threshold", 0), ("meeting_threshold", 32768), ("meeting_window", 9),
                         ("meeting_window", 601), ("meeting_need", 0), ("meeting_quiet", 29),
                         ("meeting_quiet", 3601), ("meeting_ask_timeout", 9), ("meeting_ask_timeout", 601),
                         ("meeting_quiet", 180.5), ("meeting_quiet", True), ("meeting_enabled", "yes")]:
            with self.subTest(key=key, value=bad), self.assertRaises(ValueError):
                config.validate(self.configured(**{key: bad}))


class WindowsOcrTests(unittest.TestCase):
    def test_japanese_text_at_original_resolution(self):
        from ocr import recognize
        image = Image.new("RGB", (1920, 1080), "white")
        font = ImageFont.truetype("C:/Windows/Fonts/meiryo.ttc", 40)
        ImageDraw.Draw(image).text((80, 80), "画面記録 動作確認 12345", font=font, fill="black")
        data = io.BytesIO()
        image.save(data, "PNG")
        text, jpeg, small = asyncio.run(recognize(data.getvalue()))
        self.assertIn("12345", text)
        self.assertIn("画面", text.replace(" ", ""))
        self.assertEqual(Image.open(io.BytesIO(jpeg)).size, (1920, 1080))
        self.assertEqual(Image.open(io.BytesIO(small)).size, (960, 540))


class CaptionCopyTests(unittest.TestCase):
    def test_long_edge_becomes_960(self):
        from ocr import caption_copy
        for size, expected in [((2560, 1440), (960, 540)), ((1080, 1920), (540, 960)), ((800, 600), (800, 600))]:
            small = Image.open(io.BytesIO(caption_copy(Image.new("RGB", size, "white"))))
            self.assertEqual(small.format, "JPEG")
            self.assertEqual(small.size, expected)


if __name__ == "__main__":
    unittest.main()
