import io
import unittest
import wave

import numpy as np

from audio_segment import (PREROLL_SECONDS, SAMPLE_RATE, SEGMENT_SECONDS, Ring, Segmenter, drifted,
                           iso_jst, second_rms, to_int16_mono, wav_bytes)


def seconds(n, value=100):
    return np.full(n * SAMPLE_RATE, value, dtype=np.int16)


class WavTests(unittest.TestCase):
    def test_wav_header_says_16k_mono_16bit(self):
        data = wav_bytes(seconds(2))
        with wave.open(io.BytesIO(data)) as w:
            self.assertEqual((w.getframerate(), w.getnchannels(), w.getsampwidth(), w.getnframes()),
                             (16000, 1, 2, 32000))

    def test_float_stereo_becomes_int16_mono(self):
        frames = np.array([[1.0, 0.0], [-1.0, -1.0], [0.5, 0.5]], dtype=np.float32)
        mono = to_int16_mono(frames)
        self.assertEqual(mono.dtype, np.int16)
        self.assertEqual(mono.tolist(), [16383, -32767, 16383])

    def test_loud_sample_is_clipped_not_wrapped(self):
        self.assertEqual(to_int16_mono(np.array([[2.0]], dtype=np.float32)).tolist(), [32767])

    def test_rms_per_second(self):
        samples = np.concatenate([seconds(1, 1000), seconds(1, 0), np.full(8000, 300, dtype=np.int16)])
        self.assertEqual(second_rms(samples), [1000, 0, 300])


class RingTests(unittest.TestCase):
    def test_ring_keeps_only_the_last_180_seconds(self):
        ring = Ring(PREROLL_SECONDS)
        ring.push(seconds(100, 1))
        ring.push(seconds(100, 2))
        kept = ring.take()
        self.assertEqual(len(kept), 180 * SAMPLE_RATE)
        self.assertEqual(int(kept[0]), 1)
        self.assertEqual(int(kept[-1]), 2)
        self.assertEqual(len(ring.take()), 0)


class SegmenterTests(unittest.TestCase):
    def test_preroll_becomes_three_one_minute_chunks(self):
        s = Segmenter(1000.0)
        chunks = s.push(seconds(PREROLL_SECONDS))
        self.assertEqual([c.started_epoch for c in chunks], [1000.0, 1060.0, 1120.0])
        self.assertEqual([c.ended_epoch for c in chunks], [1060.0, 1120.0, 1180.0])
        self.assertTrue(all(len(c.samples) == SEGMENT_SECONDS * SAMPLE_RATE for c in chunks))

    def test_mic_and_out_chunks_share_boundaries(self):
        mic, out = Segmenter(1000.0), Segmenter(1000.0)
        a = mic.push(seconds(30)) + mic.push(seconds(45))
        b = out.push(seconds(50)) + out.push(seconds(25))
        self.assertEqual([c.started_epoch for c in a], [c.started_epoch for c in b])

    def test_segmenter_holds_less_than_one_minute(self):
        s = Segmenter(0.0)
        emitted = 0
        for _ in range(3 * 3600 // 10):
            emitted += len(s.push(seconds(10)))
            self.assertLess(s.buffered(), SEGMENT_SECONDS * SAMPLE_RATE)
        self.assertEqual(emitted, 180)

    def test_flush_returns_the_short_tail(self):
        s = Segmenter(0.0)
        s.push(seconds(75))
        tail = s.flush()
        self.assertEqual((tail.started_epoch, tail.ended_epoch, len(tail.samples)), (60.0, 75.0, 15 * SAMPLE_RATE))
        self.assertIsNone(s.flush())

    def test_drift_of_five_seconds_is_detected(self):
        self.assertFalse(drifted(100.0, 104.9))
        self.assertTrue(drifted(100.0, 105.0))
        self.assertTrue(drifted(105.0, 100.0))


class TimeTests(unittest.TestCase):
    def test_iso_jst_has_offset(self):
        self.assertEqual(iso_jst(0), "1970-01-01T09:00:00.000+09:00")
        self.assertEqual(iso_jst(1792540800.25), "2026-10-21T09:00:00.250+09:00")


if __name__ == "__main__":
    unittest.main()
