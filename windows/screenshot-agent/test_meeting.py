import base64
import unittest

from meeting import Detector, encode_envelope, scale_level

T = 500          # threshold used throughout
LOUD, QUIET = 2000, 50


def run(detector, seconds, mic, out, start=0.0):
    """Feed one reading a second; return (second, event) for every event."""
    events = []
    for i in range(seconds):
        event = detector.feed(mic, out, start + i)
        if event:
            events.append((start + i, event))
    return events


class StartTests(unittest.TestCase):
    def test_thirty_voiced_seconds_in_forty_five_starts(self):
        d = Detector(T)
        self.assertEqual(run(d, 29, LOUD, QUIET), [])
        self.assertEqual(d.feed(LOUD, QUIET, 29), "start")
        self.assertEqual(d.state, "asking_start")

    def test_voiced_seconds_older_than_the_window_do_not_count(self):
        d = Detector(T)
        run(d, 20, LOUD, QUIET)              # 20 voiced
        run(d, 30, QUIET, QUIET, start=20)   # pushes them out of the 45 s window
        self.assertEqual(run(d, 15, LOUD, QUIET, start=50), [])
        self.assertEqual(d.state, "idle")

    def test_desktop_sound_alone_never_starts(self):
        d = Detector(T)
        self.assertEqual(run(d, 600, QUIET, LOUD), [])

    def test_declining_start_snoozes_ten_minutes(self):
        d = Detector(T)
        run(d, 30, LOUD, QUIET)
        d.answer_start(False, 30)
        self.assertEqual(d.state, "idle")
        self.assertEqual(run(d, 599, LOUD, QUIET, start=30), [])   # up to 628 < 630
        events = run(d, 60, LOUD, QUIET, start=629)
        self.assertEqual(events[0][1], "start")
        self.assertGreaterEqual(events[0][0], 630)

    def test_accepting_start_records(self):
        d = Detector(T)
        run(d, 30, LOUD, QUIET)
        d.answer_start(True, 30)
        self.assertEqual(d.state, "recording")


class EndTests(unittest.TestCase):
    def recording(self):
        d = Detector(T)
        run(d, 30, LOUD, QUIET)
        d.answer_start(True, 30)
        return d

    def test_both_silent_for_three_minutes_ends(self):
        d = self.recording()
        self.assertEqual(run(d, 179, QUIET, QUIET, start=30), [])
        self.assertEqual(d.feed(QUIET, QUIET, 209), "end")
        self.assertEqual(d.state, "asking_end")

    def test_only_listening_does_not_end(self):
        d = self.recording()
        self.assertEqual(run(d, 600, QUIET, LOUD, start=30), [])

    def test_only_talking_does_not_end(self):
        d = self.recording()
        self.assertEqual(run(d, 600, LOUD, QUIET, start=30), [])

    def test_sound_resets_the_silence(self):
        d = self.recording()
        run(d, 170, QUIET, QUIET, start=30)
        d.feed(QUIET, LOUD, 200)
        self.assertEqual(run(d, 179, QUIET, QUIET, start=201), [])

    def test_declining_end_counts_silence_again(self):
        d = self.recording()
        run(d, 180, QUIET, QUIET, start=30)
        d.answer_end(False, 210)
        self.assertEqual(d.state, "recording")
        self.assertEqual(run(d, 179, QUIET, QUIET, start=210), [])
        self.assertEqual(d.feed(QUIET, QUIET, 389), "end")

    def test_accepting_end_goes_idle(self):
        d = self.recording()
        run(d, 180, QUIET, QUIET, start=30)
        d.answer_end(True, 210)
        self.assertEqual(d.state, "idle")

    def test_no_end_while_start_is_being_asked(self):
        d = Detector(T)
        run(d, 30, LOUD, QUIET)
        self.assertEqual(run(d, 600, QUIET, QUIET, start=30), [])
        self.assertEqual(d.state, "asking_start")

    def test_after_end_a_new_meeting_needs_thirty_fresh_seconds(self):
        d = self.recording()
        run(d, 180, QUIET, QUIET, start=30)
        d.answer_end(True, 210)
        self.assertEqual(run(d, 29, LOUD, QUIET, start=210), [])
        self.assertEqual(d.feed(LOUD, QUIET, 239), "start")


class EnvelopeTests(unittest.TestCase):
    def test_threshold_maps_to_32(self):
        self.assertEqual(scale_level(T, T), 32)
        self.assertEqual(scale_level(0, T), 0)
        self.assertEqual(scale_level(32767, T), 255)
        self.assertEqual(scale_level(T // 2, T), 16)

    def test_envelope_is_base64url_one_byte_per_second(self):
        levels = [0, 32, 255, 251, 190]
        text = encode_envelope(levels)
        self.assertNotIn("+", text)
        self.assertNotIn("/", text)
        self.assertEqual(list(base64.urlsafe_b64decode(text)), levels)


if __name__ == "__main__":
    unittest.main()
