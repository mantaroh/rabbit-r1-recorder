"""Meeting audio as one-minute 16 kHz mono WAV pieces, plus the look-back buffer."""
from datetime import datetime, timedelta, timezone
import io
from typing import NamedTuple
import wave

import numpy as np

SAMPLE_RATE = 16000
SEGMENT_SECONDS = 60
# Detection needs 30 voiced seconds of the owner; the other side usually
# talks first, so a minute of look-back can miss the opening.
PREROLL_SECONDS = 180
JST = timezone(timedelta(hours=9))


class Chunk(NamedTuple):
    started_epoch: float
    ended_epoch: float
    samples: np.ndarray


def wav_bytes(samples):
    out = io.BytesIO()
    with wave.open(out, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(SAMPLE_RATE)
        w.writeframes(np.asarray(samples, dtype="<i2").tobytes())
    return out.getvalue()


def to_int16_mono(frames):
    mono = np.asarray(frames, dtype=np.float32).mean(axis=1)
    return (np.clip(mono, -1.0, 1.0) * 32767).astype(np.int16)


def second_rms(samples):
    values = np.asarray(samples, dtype=np.float64)
    return [round(float(np.sqrt(np.mean(values[i:i + SAMPLE_RATE] ** 2))))
            for i in range(0, len(values), SAMPLE_RATE)]


class Ring:
    """The last `seconds` of audio, kept in memory and never written to disk."""

    def __init__(self, seconds):
        self.limit = seconds * SAMPLE_RATE
        self.parts, self.size = [], 0

    def push(self, samples):
        self.parts.append(samples)
        self.size += len(samples)
        while self.size - len(self.parts[0]) >= self.limit:
            self.size -= len(self.parts.pop(0))

    def take(self):
        joined = np.concatenate(self.parts) if self.parts else np.zeros(0, dtype=np.int16)
        self.parts, self.size = [], 0
        return joined[-self.limit:]


class Segmenter:
    """Cuts a stream into minutes counted from `start_epoch`.

    Times come from the sample count, so the mic and the output, started at the
    same epoch, are cut at the same instants.
    """

    def __init__(self, start_epoch):
        self.start = start_epoch
        self.emitted = 0  # samples already handed out
        self.parts, self.size = [], 0

    def buffered(self):
        return self.size

    def clock(self):
        """The wall-clock time the stream has reached, by its own sample count."""
        return self.start + (self.emitted + self.size) / SAMPLE_RATE

    def push(self, samples):
        self.parts.append(samples)
        self.size += len(samples)
        chunks, length = [], SEGMENT_SECONDS * SAMPLE_RATE
        if self.size >= length:
            joined = np.concatenate(self.parts)
            whole = len(joined) // length * length
            for i in range(0, whole, length):
                chunks.append(self._chunk(joined[i:i + length]))
            rest = joined[whole:]
            self.parts, self.size = ([rest] if len(rest) else []), len(rest)
        return chunks

    def flush(self):
        if not self.size:
            return None
        joined = np.concatenate(self.parts)
        self.parts, self.size = [], 0
        return self._chunk(joined)

    def _chunk(self, samples):
        started = self.start + self.emitted / SAMPLE_RATE
        self.emitted += len(samples)
        return Chunk(started, started + len(samples) / SAMPLE_RATE, samples)


def drifted(sample_clock, wall_clock):
    """After sleep the sample count falls behind; such a gap is not silence."""
    return abs(wall_clock - sample_clock) >= 5.0


def iso_jst(epoch):
    return datetime.fromtimestamp(epoch, JST).isoformat(timespec="milliseconds")
