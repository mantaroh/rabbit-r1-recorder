"""Listens to the microphone and records a meeting: the mic and the output.

One step() a tick reads both devices. While idle the audio only goes into the
look-back rings; once the microphone has been busy long enough the rings
become the head of two recordings, written a minute at a time and held back
from sending until the start question is answered yes or left alone.
"""
import logging
import queue
import shutil
import threading
import time

import numpy as np

from audio_segment import (PREROLL_SECONDS, SAMPLE_RATE, Ring, Segmenter, drifted, iso_jst, second_rms,
                           wav_bytes)
from meeting import Detector, encode_envelope, scale_level

RETRY_SECONDS = 30
MIN_FREE_BYTES = 512 * 1024 * 1024


def open_wasapi(loopback):
    import wasapi
    return wasapi.Capture(loopback)


class MeetingRecorder:
    def __init__(self, store, snapshot, ask, paused, stop, open_capture=open_wasapi, now=time.time,
                 disk_free=None):
        self.store, self.snapshot, self.ask = store, snapshot, ask
        self.paused, self.stop = paused, stop
        self.open_capture, self.now = open_capture, now
        self.disk_free = disk_free or (lambda: shutil.disk_usage(store.path.parent).free)
        self.status = "会議: オフ"
        self.devices = None
        self.retry_at = 0.0
        self.detector, self.settings = None, None
        self.replies = queue.Queue()
        self.asking = None
        self.question = 0  # bumps whenever an open question stops mattering
        self._reset_streams()

    def _reset_streams(self):
        self.rings = (Ring(PREROLL_SECONDS), Ring(PREROLL_SECONDS))
        self.pending = [np.zeros(0, dtype=np.int16), np.zeros(0, dtype=np.int16)]
        self.segmenters = None
        self.confirmed = False

    # ------------------------------------------------------------ loop ---

    def run(self):
        import wasapi
        wasapi.com_init()
        try:
            while not self.stop.is_set():
                try:
                    self.step()
                except Exception as exc:
                    logging.warning("Meeting recorder: %s", type(exc).__name__)
                    self._close()
                    self.retry_at = self.now() + RETRY_SECONDS
                self.stop.wait(0.1)
        finally:
            self.finish()

    def step(self):
        self._take_reply()
        config = self.snapshot()
        if not config.get("meeting_enabled") or self.paused.is_set():
            self._abandon()
            self._close()
            self.status = "会議: 一時停止中" if config.get("meeting_enabled") else "会議: オフ"
            return
        if self.devices is None and not self._open(config):
            return
        try:
            mic, out = (device.read() for device in self.devices)
        except OSError:
            # The headset was unplugged or the device changed under us.
            self._abandon()
            self._close()
            self.status = "マイクが見つかりません"
            self.retry_at = self.now() + RETRY_SECONDS
            return
        now = self.now()
        if self.segmenters is not None:
            self._record(mic, out, now, config)
        else:
            if drifted(self.last_read + len(mic) / SAMPLE_RATE, now):
                # Slept while waiting: what is in the look-back is from before
                # the sleep and would be stored as if it had just been said.
                self.rings = (Ring(PREROLL_SECONDS), Ring(PREROLL_SECONDS))
                self.pending = [np.zeros(0, dtype=np.int16), np.zeros(0, dtype=np.int16)]
                self.detector.voiced.clear()
            self.rings[0].push(mic)
            self.rings[1].push(out)
        self.last_read = now
        self._listen(mic, out, now, config)

    def finish(self):
        """On exit: what was agreed to is kept, what was not is dropped."""
        self._abandon()
        self._close()

    def wait_for_answer(self, timeout=None):
        if self.asking is not None:
            self.asking.join(timeout)
        self._take_reply()

    # ---------------------------------------------------------- devices ---

    def _open(self, config):
        if self.now() < self.retry_at:
            return False
        mic = None
        try:
            mic = self.open_capture(False)
            self.devices = (mic, self.open_capture(True))
        except OSError:
            # A microphone left open here would never be closed, and another
            # one would be opened every retry.
            if mic is not None:
                mic.close()
            self.status = "出力デバイスが見つかりません" if mic is not None else "マイクが見つかりません"
            self.retry_at = self.now() + RETRY_SECONDS
            return False
        settings = tuple(config[k] for k in ("meeting_threshold", "meeting_window", "meeting_need", "meeting_quiet"))
        if self.detector is None or settings != self.settings:
            threshold, window, need, quiet = settings
            self.detector, self.settings = Detector(threshold, window, need, quiet), settings
        self.status = "会議: 待機中"
        self.last_read = self.now()
        return True

    def _close(self):
        for device in self.devices or ():
            try:
                device.close()
            except OSError:
                pass
        self.devices = None

    # -------------------------------------------------------- detection ---

    def _listen(self, mic, out, now, config):
        self.pending[0] = np.concatenate([self.pending[0], mic])
        self.pending[1] = np.concatenate([self.pending[1], out])
        while min(len(p) for p in self.pending) >= SAMPLE_RATE:
            levels = [second_rms(p[:SAMPLE_RATE])[0] for p in self.pending]
            self.pending = [p[SAMPLE_RATE:] for p in self.pending]
            event = self.detector.feed(levels[0], levels[1], now)
            if event == "start":
                self._start(now, config)
            elif event == "end":
                self._ask("end", config)

    def _start(self, now, config):
        if self.disk_free() < MIN_FREE_BYTES:
            self.detector.answer_start(False, now)
            self.status = "空き容量が512MiB未満のため会議を録音しません"
            return
        mic, out = (ring.take() for ring in self.rings)
        length = min(len(mic), len(out))
        start = now - length / SAMPLE_RATE
        self.segmenters = (Segmenter(start), Segmenter(start))
        self.confirmed = False
        self._write(config, self.segmenters[0].push(mic[-length:] if length else mic[:0]),
                    self.segmenters[1].push(out[-length:] if length else out[:0]))
        self.status = "会議: 録音中（確認待ち）"
        self._ask("start", config)

    def _ask(self, kind, config):
        token = self.question
        timeout = config["meeting_ask_timeout"]

        def worker():
            try:
                answer = self.ask(kind, timeout)
            except Exception:
                answer = None  # a popup that failed to show counts as no answer
            self.replies.put((token, kind, answer))

        self.asking = threading.Thread(target=worker, daemon=True)
        self.asking.start()

    def _take_reply(self):
        while True:
            try:
                token, kind, answer = self.replies.get_nowait()
            except queue.Empty:
                return
            if token != self.question or self.detector is None:
                continue
            now = self.now()
            if kind == "start" and self.detector.state == "asking_start":
                if answer is False:
                    self.store.discard_unconfirmed_audio()
                    self._reset_streams()
                    self.detector.answer_start(False, now)
                    self.status = "会議: 待機中"
                else:  # yes, or nobody answered: keep recording
                    self.confirmed = True
                    self.store.confirm_audio()
                    self.detector.answer_start(True, now)
                    self.status = "会議: 録音中（自分・相手）"
            elif kind == "end" and self.detector.state == "asking_end":
                if answer is False:
                    self.detector.answer_end(False, now)
                else:  # yes, or nobody answered: stop
                    self._flush(self.snapshot())
                    self._reset_streams()
                    self.detector.answer_end(True, now)
                    self.status = "会議: 待機中"

    def _abandon(self):
        """Pause, exit, or a lost device: keep the confirmed part, drop the rest."""
        self.question += 1
        if self.segmenters is not None:
            if self.confirmed:
                self._flush(self.snapshot())
            else:
                self.store.discard_unconfirmed_audio()
        self._reset_streams()
        if self.detector is not None:
            threshold, window, need, quiet = self.settings
            self.detector = Detector(threshold, window, need, quiet)

    # -------------------------------------------------------- recording ---

    def _record(self, mic, out, now, config):
        if drifted(self.segmenters[0].clock() + len(mic) / SAMPLE_RATE, now):
            # The PC slept. Close what we have and carry on from now, rather
            # than counting the gap as audio.
            self._flush(config)
            start = now - len(mic) / SAMPLE_RATE
            self.segmenters = (Segmenter(start), Segmenter(start))
        self._write(config, self.segmenters[0].push(mic), self.segmenters[1].push(out))

    def _flush(self, config):
        if self.segmenters is None:
            return
        tails = [s.flush() for s in self.segmenters]
        self._write(config, [tails[0]] if tails[0] else [], [tails[1]] if tails[1] else [])

    def _write(self, config, mic_chunks, out_chunks):
        threshold = config["meeting_threshold"]
        for suffix, chunks in (("-mic", mic_chunks), ("-out", out_chunks)):
            for chunk in chunks:
                levels = [scale_level(r, threshold) for r in second_rms(chunk.samples)]
                self.store.add_audio(config["device_id"] + suffix, iso_jst(chunk.started_epoch),
                                     iso_jst(chunk.ended_epoch), wav_bytes(chunk.samples),
                                     encode_envelope(levels), self.confirmed)
