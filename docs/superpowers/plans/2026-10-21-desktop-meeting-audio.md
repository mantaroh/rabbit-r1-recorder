# PC の会議音声を lifelog に残す 実装計画

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** マイクに声が続いたら PC のマイクと出力音を 2 本録り、60 秒ごとの segment として lifelog に送って Whisper で文字起こしする。

**Architecture:** Worker は PC 用トークンに音声 segment の送信を許し、PC の segment を集計から外し、自分／相手のラベルを返す。PC 側（Lifelog PC）は、判定ロジック・WAV 化・区切りを純粋な関数／クラスに分けてテストし、`soundcard` で録る部分とポップアップは薄く保つ。送信は既存の outbox と同じく、受領確認まで SQLite に残す。

**Tech Stack:** Cloudflare Workers + D1 + R2（TypeScript, Vitest）、Python 3.11 ARM64、`soundcard` 0.4.6、`numpy`、Tkinter、`unittest`

**Spec:** `docs/superpowers/specs/2026-10-21-desktop-meeting-audio-design.md`

## Global Constraints

- 音声形式: WAV / 16 kHz / モノラル / 16bit。segment は 60 秒（最後だけ短くてよい）
- `device_id`: `<既存のPCのdevice_id>-mic`（自分）と `<既存のPCのdevice_id>-out`（相手）
- 先読み: マイクと出力の直近 **180 秒**をメモリに持ち、開始判定時に頭に付ける
- 開始判定: マイクだけで、直近 45 秒のうち 30 秒以上が声あり
- 終了判定: マイクと出力の両方が 3 分（180 秒）続けて無音
- ポップアップの待ち時間 60 秒。開始は無回答で続行、終了は無回答で停止
- 開始で「いいえ」のあと 10 分（600 秒）は開始判定しない
- 包絡: 1 秒 1 バイト、PC で実測したしきい値が `32` になるよう換算、上限 255、base64url
- `started_at` / `ended_at` は `+09:00` 付き ISO 8601
- 空き容量 512 MiB 未満なら録音を始めない
- Worker の DB 変更なし。`kind` は増やさない。reader Worker は触らない
- ラベル文言: 「PC · 自分」「PC · 相手」
- PC 側の UI 文言は日本語
- 本番 Worker へのデプロイと `git push` は、それぞれ事前に利用者の承認を取る

## Review Focus

1. **ヘッドセットが抜けている・既定デバイスがない** — 落ちずに状態欄へ「マイクが見つかりません」を出し、30 秒ごとに開き直す（Task 7 のテスト）
2. **録音中のスリープ・ロック** — 復帰後に、サンプル数から出した時刻と実時刻が 5 秒以上ずれたら区切り直す。スリープ中の分を無音で埋めない（Task 5 のテスト）
3. **仮録音中・録音中のアプリ終了** — 録音中なら途中までを確定 segment として保存。起動時に残っている未確定の行は捨てる（Task 6 のテスト）
4. **数時間の会議** — メモリに溜めず、60 秒ごとに outbox へ書き出す（Task 5 のテスト）
5. **古い Worker** — `/health` に `desktop_audio: 1` がなければ送らずに残す（Task 6 のテスト）

---

### Task 1: Worker が PC の音声 segment を受け付ける

**Files:**
- Modify: `cloudflare/lifelog/src/index.ts`（`authorise` の `who === "desktop"` 節、`/health` の応答）
- Test: `cloudflare/lifelog/test/desktop-audio.test.ts`（新規。`test/desktop-corpus.test.ts` の `prepare` と同じ node:sqlite の偽 D1 を使う）

**Interfaces:**
- Produces: `GET /health` → `{ ok: true, desktop_upload: 1, desktop_audio: 1 }`
- Produces: `DESKTOP_TOKEN` で `PUT /v1/segments/:id` が通る条件 = `device_id` が `/^pc-[A-Za-z0-9]{1,32}-(mic|out)$/` に一致し、`kind` が `query` でない

- [ ] **Step 1: 失敗するテストを書く**

```ts
it("desktop token may upload a pc mic segment", async () => {
  const res = await put("/v1/segments/pca_" + "a".repeat(32) +
    "?started_at=2026-10-21T10:00:00%2B09:00&device_id=pc-0123456789abcdef-mic&codec=wav&sample_rate=16000&channels=1",
    DESKTOP);
  expect(res.status).toBeLessThan(300);
});
it("desktop token may not upload as the R1", async () => {
  expect((await put(".../v1/segments/...&device_id=r1-device", DESKTOP)).status).toBe(403);
});
it("desktop token may not upload a query segment", async () => {
  expect((await put("...&device_id=pc-0123456789abcdef-out&kind=query", DESKTOP)).status).toBe(403);
});
it("desktop token may not read segments back", async () => {
  expect((await get("/v1/segments/pca_...", DESKTOP)).status).toBe(403);
});
it("health advertises desktop audio", async () => {
  expect(await (await get("/health")).json()).toMatchObject({ desktop_upload: 1, desktop_audio: 1 });
});
```

- [ ] **Step 2: 失敗を確認** — Run: `cd cloudflare/lifelog && npx vitest run test/desktop-audio.test.ts` / Expected: 上の 4 件が FAIL
- [ ] **Step 3: `authorise` の desktop 節に条件を足し、`/health` に `desktop_audio: 1` を足す**
- [ ] **Step 4: 通過を確認** — Run: `npx vitest run && npx tsc --noEmit` / Expected: 全件 PASS、型エラーなし
- [ ] **Step 5: Commit** — `git commit -m "PC 用トークンで会議音声の segment を送れるようにする"`

### Task 2: PC の segment を集計と nudge から外す

**Files:**
- Modify: `cloudflare/lifelog/src/index.ts`（`/v1/stats` の SELECT、1130 行目付近）
- Modify: `cloudflare/lifelog/src/nudge.ts`（`spokenMinutes` と `todaysMaterial` の SELECT、690〜730 行目付近）
- Test: `cloudflare/lifelog/test/desktop-audio.test.ts`

**Interfaces:**
- 3 つの SELECT の WHERE に `AND device_id NOT LIKE 'pc-%'` を足すだけ。関数の形は変えない

- [ ] **Step 1: 失敗するテストを書く** — R1 の segment 1 件と `pc-…-mic`・`pc-…-out` を同じ分に 1 件ずつ入れ、`/v1/stats` の当日 `segments` が `1`、nudge の材料に PC の文字起こしが含まれないことを確認する（nudge 側は `todaysMaterial` を export していなければテスト用に export する）
- [ ] **Step 2: 失敗を確認** — Expected: `segments` が `3` で FAIL
- [ ] **Step 3: 3 つの SELECT に条件を足す**
- [ ] **Step 4: 通過を確認** — Run: `npx vitest run && npx tsc --noEmit`
- [ ] **Step 5: 時間帯の削除を確認** — `delete-media.ts` の範囲指定 WHERE が `device_id` で絞っていないことを読んで確かめ、`delete-media.test.ts` に PC の segment も消えるテストを 1 件足す
- [ ] **Step 6: Commit** — `git commit -m "PC の会議音声を録音分数と nudge に数えない"`

### Task 3: 自分／相手のラベルを日ビュー・検索・MCP に出す

**Files:**
- Modify: `cloudflare/lifelog/src/day-page.ts`（`SegmentHead`、`dayEntries` の並び）
- Modify: `cloudflare/lifelog/src/index.ts`（日ビューの segment SELECT、`audioEntry`、`searchData`、`contextData`）
- Modify: `cloudflare/lifelog/src/ui.ts`（音声エントリにラベルを表示。312 行目付近と 410 行目の検索結果）
- Test: `cloudflare/lifelog/test/day-page.test.ts`、`test/desktop-audio.test.ts`

**Interfaces:**
- Produces: `export function deviceLabel(deviceId: string | null): string | null` in `day-page.ts` — `-mic` で終わる `pc-` → `"PC · 自分"`、`-out` → `"PC · 相手"`、それ以外 → `null`
- Produces: `SegmentHead.device_id: string | null`
- Produces: `audioEntry` / 検索の音声ヒット / `contextData` の各行に `device_id` と `label`

- [ ] **Step 1: 失敗するテストを書く**

```ts
expect(deviceLabel("pc-0123456789abcdef-mic")).toBe("PC · 自分");
expect(deviceLabel("pc-0123456789abcdef-out")).toBe("PC · 相手");
expect(deviceLabel("r1-device")).toBeNull();
expect(deviceLabel(null)).toBeNull();
// 同じ started_at の -out と -mic を逆順で渡しても、並びは どちらの向きでも 自分 → 相手
// /v1/day の entries[i].label、searchData の audio[i].label、contextData の行の label
```

- [ ] **Step 2: 失敗を確認**
- [ ] **Step 3: 実装** — `dayEntries` の並びは、時刻が同じとき `-mic` を先に置く比較を足す（新しい順・古い順の両方で）。UI はラベルがあるときだけ、時刻の横に小さく出す
- [ ] **Step 4: 通過を確認** — Run: `npx vitest run && npx tsc --noEmit`
- [ ] **Step 5: Commit** — `git commit -m "会議音声に自分と相手のラベルを付けて返す"`

### Task 4: 開始・終了の判定（純粋なロジック）

**Files:**
- Create: `windows/screenshot-agent/meeting.py`
- Test: `windows/screenshot-agent/test_meeting.py`

**Interfaces:**
- Produces:
  - `class Detector(threshold: int, window: int = 45, need: int = 30, quiet: int = 180, snooze: int = 600)`
  - `Detector.state: str` — `"idle" | "asking_start" | "recording" | "asking_end"`
  - `Detector.feed(mic_rms: int, out_rms: int, now: float) -> str | None` — 1 秒に 1 回呼ぶ。RMS は int16 の生の値。`"start"` か `"end"` を返したときだけ状態が `asking_*` に進む
  - `Detector.answer_start(accepted: bool, now: float) -> None` — `True`（はい・無回答）で `recording`、`False` で `idle` かつ `now + snooze` まで開始判定しない
  - `Detector.answer_end(accepted: bool, now: float) -> None` — `True`（はい・無回答）で `idle`、`False` で `recording` に戻り無音の数え直し
  - `scale_level(rms: int, threshold: int) -> int` — `min(255, round(rms * 32 / threshold))`
  - `encode_envelope(levels: list[int]) -> str` — `base64.urlsafe_b64encode(bytes(levels)).decode()`

- [ ] **Step 1: 失敗するテストを書く**

```python
def test_thirty_voiced_seconds_in_forty_five_starts(self):  # 29 秒では None、30 秒目で "start"
def test_voiced_seconds_older_than_the_window_do_not_count(self):
def test_desktop_sound_alone_never_starts(self):            # out だけ大きくても None（YouTube）
def test_declining_start_snoozes_ten_minutes(self):         # 599 秒後は None、600 秒後は判定する
def test_both_silent_for_three_minutes_ends(self):          # 179 秒では None、180 秒目で "end"
def test_only_listening_does_not_end(self):                 # mic 無音・out 声ありが続いても None
def test_declining_end_counts_silence_again(self):          # answer_end(False) 後、さらに 180 秒で "end"
def test_no_end_while_start_is_being_asked(self):
def test_threshold_maps_to_32(self):                        # scale_level(t, t) == 32、上限 255、0 は 0
def test_envelope_is_base64url_one_byte_per_second(self):
```

- [ ] **Step 2: 失敗を確認** — Run: `cd windows/screenshot-agent && ./.venv/Scripts/python.exe -m unittest -v test_meeting` / Expected: ImportError
- [ ] **Step 3: `meeting.py` を実装** — 声ありの判定は `rms >= threshold`。直近の窓は `collections.deque(maxlen=window)`
- [ ] **Step 4: 通過を確認** — 同じコマンドで全件 PASS
- [ ] **Step 5: Commit** — `git commit -m "会議の開始と終了を音量から判定する"`

### Task 5: 先読み・60 秒区切り・WAV 化

**Files:**
- Create: `windows/screenshot-agent/audio_segment.py`
- Modify: `windows/screenshot-agent/requirements.txt`（`numpy==2.4.6`、`cffi==2.1.1`、`soundcard==0.4.6` を追加。`soundcard` が引く他の依存も固定する）
- Test: `windows/screenshot-agent/test_audio_segment.py`

**Interfaces:**
- Produces:
  - `SAMPLE_RATE = 16000`、`SEGMENT_SECONDS = 60`、`PREROLL_SECONDS = 180`
  - `wav_bytes(samples: np.ndarray) -> bytes` — int16 モノラルの RIFF/WAVE（`wave` 標準モジュールで書く）
  - `to_int16_mono(frames: np.ndarray) -> np.ndarray` — `soundcard` の float32 `(n, ch)` を平均して int16 に
  - `second_rms(samples: np.ndarray) -> list[int]` — 1 秒ごとの RMS（int16 の生の値）
  - `class Ring(seconds: int)` — `push(samples)`、`take() -> np.ndarray`（中身を返して空にする）
  - `class Segmenter(start_epoch: float)` — `push(samples) -> list[Chunk]`（満杯の 60 秒ぶんだけ返す）、`flush() -> Chunk | None`
  - `Chunk = NamedTuple(started_epoch: float, ended_epoch: float, samples: np.ndarray)`
  - `iso_jst(epoch: float) -> str` — `2026-10-21T10:00:00.000+09:00` の形
  - `drifted(sample_clock: float, wall_clock: float) -> bool` — 差が 5 秒以上で `True`

- [ ] **Step 1: 失敗するテストを書く**

```python
def test_wav_header_says_16k_mono_16bit(self):
def test_ring_keeps_only_the_last_180_seconds(self):
def test_preroll_becomes_three_one_minute_chunks(self):     # 180 秒 push → 60 秒 × 3、started_epoch が 60 ずつ
def test_mic_and_out_chunks_share_boundaries(self):         # 同じ start_epoch の 2 つの Segmenter は同じ時刻で区切る
def test_segmenter_holds_less_than_one_minute(self):        # 3 時間ぶん push しても内部は 60 秒未満（Review Focus 4）
def test_flush_returns_the_short_tail(self):
def test_drift_of_five_seconds_is_detected(self):           # 4.9 秒 False、5 秒 True（Review Focus 2）
def test_iso_jst_has_offset(self):
```

- [ ] **Step 2: 失敗を確認** — Run: `./.venv/Scripts/python.exe -m pip install -r requirements.txt && ./.venv/Scripts/python.exe -m unittest -v test_audio_segment`
- [ ] **Step 3: `audio_segment.py` を実装**
- [ ] **Step 4: 通過を確認**
- [ ] **Step 5: Commit** — `git commit -m "会議音声を先読みつきで 60 秒ごとの WAV に区切る"`

### Task 6: 音声の outbox と送信

**Files:**
- Modify: `windows/screenshot-agent/store.py`
- Modify: `windows/screenshot-agent/transport.py`
- Test: `windows/screenshot-agent/test_agent.py`（`OutboxTests` の隣に `AudioOutboxTests`）

**Interfaces:**
- Consumes: Task 5 の `wav_bytes`、`iso_jst`。Task 4 の `encode_envelope`
- Produces（`Store`）:
  - テーブル `audio_segments(id TEXT PRIMARY KEY, device_id TEXT, started_at TEXT, ended_at TEXT, wav BLOB, rms TEXT, confirmed INTEGER, attempts INTEGER DEFAULT 0, retry_at REAL DEFAULT 0, error TEXT, created REAL)`
  - `add_audio(device_id: str, started_at: str, ended_at: str, wav: bytes, rms: str, confirmed: bool) -> str` — id は `"pca_" + uuid4().hex`
  - `confirm_audio() -> None`、`discard_unconfirmed_audio() -> int`
  - `next_audio() -> sqlite3.Row | None`（`confirmed=1` かつ `retry_at<=now`、古い順）
  - `acknowledge_audio(id)`、`failed_audio(id, attempts, error)`（遅延は `failed` と同じ式）
  - `stats()` に `audio_pending` を足す
- Produces（`transport`）: `upload_segment(config, row, opener=None) -> dict` — `/health` で `desktop_audio == 1` を確かめてから `PUT /v1/segments/<id>?started_at&ended_at&device_id&codec=wav&sample_rate=16000&channels=1&rms&sha256`、`Content-Type: audio/wav`。受領の `segment_id` が `row["id"]` と違えば `RuntimeError`

- [ ] **Step 1: 失敗するテストを書く**

```python
def test_unconfirmed_audio_is_never_sent(self):
def test_confirm_then_send_then_acknowledge_removes(self):
def test_discard_removes_only_unconfirmed(self):
def test_leftover_unconfirmed_is_discarded_on_open(self):   # Review Focus 3: Store を開き直すと未確定の行が消える
def test_old_server_never_receives_audio_bytes(self):       # Review Focus 5: health に desktop_audio がなければ PUT しない
def test_segment_receipt_must_match(self):
def test_segment_query_carries_device_rms_and_sha(self):
```

- [ ] **Step 2: 失敗を確認** — Run: `./.venv/Scripts/python.exe -m unittest -v test_agent`
- [ ] **Step 3: 実装** — `Store.__init__` の最後で `discard_unconfirmed_audio()` を呼ぶ
- [ ] **Step 4: 通過を確認** — 既存のテストも含めて全件 PASS
- [ ] **Step 5: Commit** — `git commit -m "会議音声を outbox に残して受領確認まで再送する"`

### Task 7: 録音スレッド・ポップアップ・設定

**Files:**
- Create: `windows/screenshot-agent/recorder.py`
- Modify: `windows/screenshot-agent/config.py`（既定値と検証）
- Modify: `windows/screenshot-agent/agent.py`（スレッド起動、送信ループに音声を足す、ポップアップ、設定欄、状態表示、`--measure-audio`）
- Test: `windows/screenshot-agent/test_agent.py`

**Interfaces:**
- Consumes: Task 4〜6 のすべて
- Produces（`config.defaults()` に追加）: `meeting_enabled=False`、`meeting_threshold=500`（仮。Task 8 で実測値に置き換える）、`meeting_window=45`、`meeting_need=30`、`meeting_quiet=180`、`meeting_ask_timeout=60`
- 検証: `meeting_threshold` 1〜32767、`meeting_need` 1〜`meeting_window`、`meeting_window` 10〜600、`meeting_quiet` 30〜3600、`meeting_ask_timeout` 10〜600（すべて整数）。古い設定ファイルは `setdefault` で読めること
- Produces（`recorder.py`）: `class MeetingRecorder(store, snapshot: Callable[[], dict], ask: Callable[[str, int], bool | None], paused: threading.Event, stop: threading.Event)`、`run() -> None`、`status: str`
  - `ask(kind, timeout)` は `"start"` / `"end"` を受け、はい=`True`、いいえ=`False`、無回答=`None`。`None` は開始では続行、終了では停止として扱う
  - デバイスは `soundcard.default_microphone()` と `soundcard.get_microphone(soundcard.default_speaker().id, include_loopback=True)`。16 kHz で開けなければ、開けたレートで録って `to_int16_mono` の前に間引く
  - 開けなければ `status = "マイクが見つかりません"` にして 30 秒後に開き直す（Review Focus 1）
  - 一時停止: 録音中なら `flush` して確定、仮録音中なら `discard_unconfirmed_audio()`
  - `stop` で終了するとき録音中なら `flush` して確定（Review Focus 3）
  - `drifted` が `True` なら Segmenter を `flush` して実時刻から作り直す
  - 開始前に空き容量 512 MiB 未満なら始めず、状態欄に出す
- Produces（`agent.py`）: ポップアップは Tk の `Toplevel`、最前面、`meeting_ask_timeout` 秒で自動的に閉じて `None` を返す。録音スレッドからは既存の `commands` キュー経由で UI スレッドに頼み、結果を `queue.Queue` で受け取る
- 文言: 開始「会議を録音しますか？」、終了「録音を止めますか？」、ボタン「はい」「いいえ」、残り秒数を表示

- [ ] **Step 1: 失敗するテストを書く**

```python
def test_meeting_settings_default_off(self):
def test_config_from_before_meeting_still_loads(self):
def test_meeting_need_cannot_exceed_window(self):
def test_missing_device_reports_and_retries(self):          # soundcard を patch して例外 → status と再試行
def test_pause_while_provisional_discards(self):            # 偽のデバイスで数秒流し、paused を立てる
def test_unanswered_start_keeps_recording_and_unanswered_end_stops(self):
```

- [ ] **Step 2: 失敗を確認**
- [ ] **Step 3: 実装** — `send_loop` は画像の次に `next_audio()` を処理する。状態欄に「会議: 待機中／録音中（自分・相手）／マイクが見つかりません」を出す
- [ ] **Step 4: 通過を確認** — Run: `./.venv/Scripts/python.exe -m unittest -v test_agent test_meeting test_audio_segment`
- [ ] **Step 5: Commit** — `git commit -m "会議を検知して PC のマイクと出力音を録る"`

### Task 8: 実機で測って確かめる

**Files:**
- Modify: `windows/screenshot-agent/config.py`（`meeting_threshold` の既定値を実測値に）
- Modify: `windows/screenshot-agent/README.md`
- Create: `docs/superpowers/plans/2026-10-21-desktop-meeting-audio-verification.md`（確認記録とスクショ）

- [ ] **Step 1: しきい値を測る** — `./.venv/Scripts/python.exe agent.py --measure-audio` で 20 秒ずつ「黙っている」「話す」を測り、1 秒ごとの RMS を記録。黙っているときの最大と話しているときの中央値の間に置く
- [ ] **Step 2: ローカル Worker で通しを確認** — `wrangler.desktop-test.jsonc` で起動し（8799 番は埋まっていることがあるので別ポート、D1 の保存先は `lifelog/.wrangler/<専用名>`）、PC から 2 本の segment が届いてラベル付きで日ビューに出ることを確認
- [ ] **Step 3: 本番 Worker のデプロイ（要・事前承認）** — 承認を得てから `npx wrangler deploy`。Account ID を確認してから実行し、報告に書く
- [ ] **Step 4: 実際の会議（またはテスト通話）で確認** — 開始・終了のポップアップ、YouTube だけでは開始しないこと、`-mic` と `-out` の文字起こしが lifelog に出ることを確認し、スクショを確認記録に貼る
- [ ] **Step 5: README に使い方を追記** — 設定項目、ポップアップの既定動作、YouTube も入ること
- [ ] **Step 6: Commit** — `git commit -m "会議音声のしきい値を実測値にし、使い方と確認記録を追加"`

## ターン数

| 項目 | 予定 | 実際 |
|---|---|---|
| **設計** | 8 | 10 |
| **計画** | 1 | 1 |
| **実装** | 8 | — |
