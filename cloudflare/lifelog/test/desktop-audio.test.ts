import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { DatabaseSync } from "node:sqlite";
import { readFileSync, readdirSync } from "node:fs";
import worker from "../src/index";
import { spokenMinutes, todaysMaterial } from "../src/nudge";
import { findInRange } from "../src/delete-media";

let db: DatabaseSync;
let env: any;
const segmentId = "pca_" + "a".repeat(32);
const mic = "pc-0123456789abcdef-mic";
const out = "pc-0123456789abcdef-out";

function prepare(sql: string) {
  let values: unknown[] = [];
  const execute = (method: "all" | "get" | "run") => {
    const statement = db.prepare(sql);
    return values.length
      ? statement[method](Object.fromEntries(values.map((v, i) => [String(i + 1), v])) as any)
      : statement[method]();
  };
  return {
    bind(...args: unknown[]) { values = args; return this; },
    async all() { return { results: execute("all") }; },
    async first() { return execute("get") ?? null; },
    async run() { return execute("run"); },
  };
}

function put(query: string, token = "desktop-secret", id = segmentId) {
  return worker.fetch(new Request(`https://test/v1/segments/${id}?started_at=${encodeURIComponent("2026-10-21T10:00:00+09:00")}&codec=wav&sample_rate=16000&channels=1&${query}`, {
    method: "PUT", headers: { authorization: "Bearer " + token }, body: "RIFF",
  }), env);
}

function insertTranscribed(id: string, device: string, at: string, transcript: string) {
  db.prepare(
    `INSERT INTO segments (segment_id, device_id, kind, r2_key, started_at, started_epoch, received_at,
       status, transcript, speech_ratio, voiced_ratio, stock_phrase)
     VALUES (?, ?, 'lifelog', ?, ?, ?, ?, 'transcribed', ?, 0.9, 0.9, 0)`,
  ).run(id, device, "audio/" + id + ".wav", at, Math.floor(Date.parse(at) / 1000), at, transcript);
}

function get(path: string, token = "desktop-secret") {
  return worker.fetch(new Request("https://test" + path, { headers: { authorization: "Bearer " + token } }), env);
}

beforeEach(() => {
  db = new DatabaseSync(":memory:");
  for (const name of readdirSync("migrations").filter(n => n.endsWith(".sql")).sort()) {
    db.exec(readFileSync("migrations/" + name, "utf8"));
  }
  env = {
    INGEST_TOKEN: "ingest", ADMIN_TOKEN: "admin", DESKTOP_TOKEN: "desktop-secret", DB: { prepare },
    BUCKET: { put: vi.fn(async () => ({ size: 4 })), get: vi.fn(async () => null) },
    TRANSCRIBE_QUEUE: { send: vi.fn(async () => {}) },
  };
});
afterEach(() => db.close());

describe("PC meeting audio", () => {
  it("desktop token may upload a pc mic segment", async () => {
    expect((await put("device_id=" + mic)).status).toBeLessThan(300);
    expect(db.prepare("SELECT device_id FROM segments").get()).toMatchObject({ device_id: mic });
  });

  it("desktop token may upload a pc output segment", async () => {
    expect((await put("device_id=" + out)).status).toBeLessThan(300);
  });

  it("desktop token may not upload as the R1", async () => {
    for (const device of ["r1-device", "pc-0123456789abcdef", "pc-0123456789abcdef-mic-x", "x-pc-0123-mic"]) {
      expect((await put("device_id=" + device)).status).toBe(403);
    }
    expect((await put("")).status).toBe(403);
  });

  it("desktop token may not upload a query segment", async () => {
    expect((await put(`device_id=${out}&kind=query`)).status).toBe(403);
  });

  it("desktop token may not read segments back", async () => {
    await put("device_id=" + mic);
    expect((await get("/v1/segments/" + segmentId)).status).toBe(403);
  });

  it("talk volume counts only the R1, not the two PC tracks of the same minute", async () => {
    const now = new Date().toISOString();
    for (const [id, device] of [["seg_r1_0001", "r1"], ["seg_pc_mic01", mic], ["seg_pc_out01", out]]) {
      insertTranscribed(id, device, now, "会議の話");
    }
    const talk: any = await (await get("/v1/talk?days=1", "admin")).json();
    expect(talk.today.recorded_minutes).toBe(1);
    expect(talk.today.spoken_minutes).toBe(1);
  });

  it("nudge material and spoken minutes leave PC meetings out", async () => {
    const now = new Date().toISOString();
    insertTranscribed("seg_r1_0001", "r1", now, "R1の話");
    insertTranscribed("seg_pc_mic01", mic, now, "会議の自分");
    insertTranscribed("seg_pc_out01", out, now, "会議の相手");
    const from = Math.floor(Date.now() / 1000) - 3600;
    expect(await spokenMinutes(env, from, 0.15)).toBe(1);
    const material = await todaysMaterial(env, from, 0.15);
    expect(material).toContain("R1の話");
    expect(material).not.toContain("会議");
  });

  it("deleting a time range also deletes PC meeting audio", async () => {
    const now = new Date().toISOString();
    insertTranscribed("seg_pc_mic01", mic, now, "会議の自分");
    const epoch = Math.floor(Date.parse(now) / 1000);
    const found = await findInRange(env, epoch - 1, epoch + 1, ["audio"]);
    expect(found.segments.map((s) => s.segment_id)).toEqual(["seg_pc_mic01"]);
  });

  it("health advertises desktop audio", async () => {
    expect(await (await get("/health")).json()).toMatchObject({ desktop_upload: 1, desktop_audio: 1 });
  });
});
