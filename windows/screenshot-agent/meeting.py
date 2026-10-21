"""Decides when a meeting starts and ends from one loudness reading a second.

No audio devices here, so the rules can be tested from plain numbers. The
recorder feeds it and shows the popups it asks for.
"""
import base64
from collections import deque


class Detector:
    """idle → asking_start → recording → asking_end → idle.

    Only the microphone can start a meeting: the desktop also plays YouTube.
    Ending needs both sides quiet, or listening (or talking) alone would stop it.
    """

    def __init__(self, threshold, window=45, need=30, quiet=180, snooze=600):
        self.threshold, self.need, self.quiet, self.snooze = threshold, need, quiet, snooze
        self.voiced = deque(maxlen=window)
        self.silent = 0
        self.snoozed_until = float("-inf")
        self.state = "idle"

    def feed(self, mic_rms, out_rms, now):
        mic, out = mic_rms >= self.threshold, out_rms >= self.threshold
        if self.state == "idle":
            self.voiced.append(mic)
            if now >= self.snoozed_until and sum(self.voiced) >= self.need:
                self.state = "asking_start"
                return "start"
        elif self.state == "recording":
            self.silent = 0 if mic or out else self.silent + 1
            if self.silent >= self.quiet:
                self.state = "asking_end"
                return "end"
        return None

    def answer_start(self, accepted, now):
        self.voiced.clear()
        self.silent = 0
        if accepted:
            self.state = "recording"
        else:
            self.state = "idle"
            self.snoozed_until = now + self.snooze

    def answer_end(self, accepted, now):
        self.silent = 0
        self.voiced.clear()
        self.state = "idle" if accepted else "recording"


def scale_level(rms, threshold):
    """One envelope byte, scaled so this PC's threshold lands on the server's 32."""
    return min(255, round(rms * 32 / threshold))


def encode_envelope(levels):
    return base64.urlsafe_b64encode(bytes(levels)).decode()
