from pathlib import Path
import tempfile
import threading
import unittest

import numpy as np

import config
from audio_segment import SAMPLE_RATE
from recorder import MeetingRecorder
from store import Store
from wasapi import silence_to_add

LOUD, QUIET = 2000, 10
START = 1792540800.0  # 2026-10-21T09:00:00+09:00


class Clock:
    def __init__(self):
        self.t = START

    def __call__(self):
        return self.t


class FakeCapture:
    """One second of samples per read, at the level the script gives for that second."""

    def __init__(self, recorder_test, loopback):
        self.test, self.loopback = recorder_test, loopback
        self.closed = False

    def read(self):
        level = self.test.out_level if self.loopback else self.test.mic_level
        return np.full(SAMPLE_RATE, level, dtype=np.int16)

    def close(self):
        self.closed = True


class RecorderTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.store = Store(Path(self.temp.name))
        self.clock = Clock()
        self.mic_level, self.out_level = QUIET, QUIET
        self.answers = []          # what the popup returns, in order
        self.asked = []
        self.paused, self.stop = threading.Event(), threading.Event()
        self.free = 10 * 1024 ** 3
        self.opened = []
        self.config = dict(config.defaults(), device_id="pc-0123456789abcdef", meeting_enabled=True,
                           meeting_threshold=500)
        self.recorder = MeetingRecorder(self.store, lambda: self.config, self.ask, self.paused, self.stop,
                                        open_capture=self.open_capture, now=self.clock,
                                        disk_free=lambda: self.free)

    def open_capture(self, loopback):
        self.opened.append(loopback)
        return FakeCapture(self, loopback)

    def ask(self, kind, timeout):
        self.asked.append((kind, timeout))
        answer = self.answers.pop(0)
        return answer.wait() or None if isinstance(answer, threading.Event) else answer

    def seconds(self, n, mic, out):
        self.mic_level, self.out_level = mic, out
        for _ in range(n):
            self.clock.t += 1
            self.recorder.step()
            self.recorder.wait_for_answer()

    def rows(self, confirmed=None):
        with self.store.connect() as db:
            sql = "SELECT device_id, started_at, ended_at, confirmed, LENGTH(wav) AS bytes FROM audio_segments"
            if confirmed is not None:
                sql += f" WHERE confirmed={int(confirmed)}"
            return [dict(r) for r in db.execute(sql + " ORDER BY started_at, device_id")]

    def meeting(self, answers=(True, True)):
        self.answers = list(answers)
        self.seconds(30, LOUD, QUIET)          # start detected at the 30th second
        self.seconds(90, LOUD, LOUD)           # talking
        self.seconds(180, QUIET, QUIET)        # both silent → end asked

    def test_disabled_never_opens_the_microphone(self):
        self.config["meeting_enabled"] = False
        self.seconds(60, LOUD, QUIET)
        self.assertEqual(self.opened, [])

    def test_meeting_records_both_tracks_from_the_look_back(self):
        self.meeting()
        self.assertEqual(self.asked, [("start", 60), ("end", 60)])
        rows = self.rows(confirmed=True)
        self.assertEqual({r["device_id"] for r in rows}, {"pc-0123456789abcdef-mic", "pc-0123456789abcdef-out"})
        mic = [r for r in rows if r["device_id"].endswith("-mic")]
        out = [r for r in rows if r["device_id"].endswith("-out")]
        # The 30 seconds before detection are in the first segment.
        self.assertEqual(mic[0]["started_at"], "2026-10-21T09:00:00.000+09:00")
        self.assertEqual([r["started_at"] for r in mic], [r["started_at"] for r in out])
        self.assertEqual(sum(r["bytes"] - 44 for r in mic) // 2, 300 * SAMPLE_RATE)
        self.assertEqual(self.recorder.detector.state, "idle")

    def test_declined_start_keeps_nothing(self):
        self.answers = [False]
        self.seconds(30, LOUD, QUIET)
        self.seconds(90, LOUD, LOUD)
        self.assertEqual(self.rows(), [])
        self.assertEqual(self.asked, [("start", 60)])

    def test_unanswered_start_keeps_recording_and_unanswered_end_stops(self):
        self.meeting(answers=(None, None))
        self.assertTrue(self.rows(confirmed=True))
        self.assertEqual(self.rows(confirmed=False), [])
        self.assertEqual(self.recorder.detector.state, "idle")

    def test_declined_end_keeps_recording(self):
        self.meeting(answers=(True, False))
        self.assertEqual(self.recorder.detector.state, "recording")

    def test_recording_while_the_start_question_is_open(self):
        pending = threading.Event()
        self.answers = [pending]
        self.mic_level = LOUD
        for _ in range(90):
            self.clock.t += 1
            self.recorder.step()
        self.assertTrue(self.rows(confirmed=False))   # minutes written, not yet sendable
        self.assertIsNone(self.store.next_audio())
        pending.set()
        self.recorder.wait_for_answer()
        self.recorder.step()
        self.assertIsNotNone(self.store.next_audio())

    def test_pause_while_provisional_discards(self):
        pending = threading.Event()
        self.answers = [pending]
        self.mic_level = LOUD
        for _ in range(90):
            self.clock.t += 1
            self.recorder.step()
        self.paused.set()
        self.recorder.step()
        pending.set()
        self.recorder.wait_for_answer()
        self.recorder.step()
        self.assertEqual(self.rows(), [])

    def test_pause_while_recording_keeps_what_was_confirmed(self):
        self.answers = [True]
        self.seconds(30, LOUD, QUIET)
        self.seconds(45, LOUD, LOUD)
        self.paused.set()
        self.recorder.step()
        rows = self.rows()
        self.assertTrue(rows and all(r["confirmed"] for r in rows))
        self.assertEqual(sum(r["bytes"] - 44 for r in rows if r["device_id"].endswith("-mic")) // 2, 75 * SAMPLE_RATE)

    def test_stop_while_recording_keeps_the_last_part(self):
        self.answers = [True]
        self.seconds(30, LOUD, QUIET)
        self.seconds(20, LOUD, LOUD)
        self.stop.set()
        self.recorder.finish()
        self.assertEqual(sum(r["bytes"] - 44 for r in self.rows(True) if r["device_id"].endswith("-mic")) // 2,
                         50 * SAMPLE_RATE)

    def test_sleep_starts_a_new_segment_instead_of_inventing_silence(self):
        self.answers = [True]
        self.seconds(30, LOUD, QUIET)
        self.seconds(30, LOUD, LOUD)
        self.clock.t += 3600                    # the lid was closed
        self.seconds(60, LOUD, LOUD)
        self.stop.set()
        self.recorder.finish()
        mic = [r for r in self.rows(True) if r["device_id"].endswith("-mic")]
        self.assertEqual(sum(r["bytes"] - 44 for r in mic) // 2, 120 * SAMPLE_RATE)
        self.assertIn("2026-10-21T10:01:00.000+09:00", [r["started_at"] for r in mic])

    def test_missing_device_reports_and_retries(self):
        def broken(loopback):
            self.opened.append(loopback)
            raise OSError("no device")
        self.recorder.open_capture = broken
        self.seconds(1, LOUD, QUIET)
        self.assertEqual(self.recorder.status, "マイクが見つかりません")
        attempts = len(self.opened)
        self.seconds(29, LOUD, QUIET)
        self.assertEqual(len(self.opened), attempts)
        self.seconds(1, LOUD, QUIET)
        self.assertGreater(len(self.opened), attempts)

    def test_output_device_failing_closes_the_microphone(self):
        captures = []
        def half_broken(loopback):
            if loopback:
                raise OSError("no output device")
            captures.append(FakeCapture(self, loopback))
            return captures[-1]
        self.recorder.open_capture = half_broken
        self.seconds(1, LOUD, QUIET)
        self.seconds(30, LOUD, QUIET)
        self.assertEqual(len(captures), 2)
        self.assertTrue(all(c.closed for c in captures))
        self.assertEqual(self.recorder.status, "出力デバイスが見つかりません")

    def test_sleep_while_waiting_forgets_the_audio_before_it(self):
        self.answers = [True]
        self.seconds(25, LOUD, QUIET)          # talking, but not a meeting yet
        self.clock.t += 3600                   # the lid was closed
        self.seconds(29, LOUD, QUIET)
        self.assertEqual(self.asked, [])       # the 25 seconds before the sleep do not count
        self.seconds(1, LOUD, QUIET)
        self.seconds(30, LOUD, LOUD)
        self.stop.set()
        self.recorder.finish()
        mic = [r for r in self.rows(True) if r["device_id"].endswith("-mic")]
        self.assertEqual(mic[0]["started_at"], "2026-10-21T10:00:25.000+09:00")
        self.assertEqual(sum(r["bytes"] - 44 for r in mic) // 2, 60 * SAMPLE_RATE)

    def test_low_disk_does_not_start(self):
        self.free = 100 * 1024 ** 2
        self.seconds(60, LOUD, QUIET)
        self.assertEqual(self.asked, [])
        self.assertEqual(self.rows(), [])
        self.assertIn("空き容量", self.recorder.status)

    def test_youtube_alone_never_asks(self):
        self.seconds(300, QUIET, LOUD)
        self.assertEqual(self.asked, [])


class LoopbackSilenceTests(unittest.TestCase):
    def test_small_lag_is_left_alone(self):
        self.assertEqual(silence_to_add(1.0, SAMPLE_RATE - 100), 0)

    def test_nothing_playing_is_filled_with_silence(self):
        self.assertEqual(silence_to_add(2.0, SAMPLE_RATE), SAMPLE_RATE)

    def test_a_sleep_resets_instead_of_filling_an_hour(self):
        self.assertEqual(silence_to_add(3600.0, SAMPLE_RATE), -1)


if __name__ == "__main__":
    unittest.main()
