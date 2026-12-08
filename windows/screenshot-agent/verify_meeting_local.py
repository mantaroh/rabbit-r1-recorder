"""Meeting audio end to end against wrangler.desktop-test.jsonc, never production.

Two synthetic minutes (mic and output) go through the real outbox and
upload_segment; the day view must then show them as 自分 and 相手.
"""
import argparse
import json
from pathlib import Path
import tempfile
import time
from urllib import request

import numpy as np

from agent import Agent
from audio_segment import SAMPLE_RATE, iso_jst, second_rms, wav_bytes
from config import defaults
from meeting import encode_envelope, scale_level


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--endpoint", default="http://127.0.0.1:8798")
    args = parser.parse_args()

    def day(date):
        req = request.Request(f"{args.endpoint}/v1/day?date={date}&page=1&per_page=50",
                              headers={"Authorization": "Bearer desktop-test-admin"})
        with request.urlopen(req, timeout=15) as response:
            return json.load(response)

    start = time.time() - 120
    tone = (np.sin(np.arange(60 * SAMPLE_RATE) * 2 * np.pi * 440 / SAMPLE_RATE) * 3000).astype(np.int16)
    with tempfile.TemporaryDirectory(prefix="lifelog-meeting-e2e-") as directory:
        config = {**defaults(), "endpoint": args.endpoint, "token": "desktop-test-desktop"}
        agent = Agent(Path(directory), config)
        ids = []
        for suffix in ("-mic", "-out"):
            levels = [scale_level(r, config["meeting_threshold"]) for r in second_rms(tone)]
            ids.append(agent.store.add_audio(config["device_id"] + suffix, iso_jst(start), iso_jst(start + 60),
                                             wav_bytes(tone), encode_envelope(levels), True))
        while agent.process_audio_one():
            assert agent.send_status == "送信済み", agent.send_status
        assert agent.store.stats()["audio_pending"] == 0, agent.store.stats()

        date = iso_jst(start)[:10]
        deadline = time.time() + 30
        while True:
            entries = {e["id"]: e for e in day(date)["entries"] if e.get("kind") == "audio"}
            if all(i in entries and entries[i]["text"] for i in ids) or time.time() > deadline:
                break
            time.sleep(1)
        result = {i: (entries.get(i, {}).get("label"), entries.get(i, {}).get("text")) for i in ids}
        print(json.dumps(result, ensure_ascii=False))
        assert result[ids[0]][0] == "PC · 自分" and result[ids[1]][0] == "PC · 相手", result
        assert all(text for _, text in result.values()), "not transcribed"
        print("OK")


if __name__ == "__main__":
    main()
