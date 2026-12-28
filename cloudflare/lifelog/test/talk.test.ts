import { afterEach, describe, expect, it, vi } from "vitest";
import {
  mintTalkSession,
  talkSessionBody,
  talkSessionReply,
  TALK_IDLE_SECONDS,
  TALK_MAX_SECONDS,
  TALK_MODEL,
} from "../src/talk";

afterEach(() => vi.unstubAllGlobals());

describe("talkSessionBody", () => {
  it("は声かけと同じ音声設定でセッションを組む", () => {
    const body = talkSessionBody() as any;
    expect(body.session.type).toBe("realtime");
    expect(body.session.model).toBe(TALK_MODEL);
    expect(body.session.audio.input).toEqual({
      noise_reduction: { type: "far_field" },
      transcription: { model: "gpt-realtime-whisper" },
      turn_detection: { type: "server_vad" },
    });
  });

  it("は読み上げ向けの指示を入れる", () => {
    const body = talkSessionBody() as any;
    expect(body.session.instructions).toContain("日本語で話します");
    expect(body.session.instructions).toContain("調べ物はできません");
  });
});

describe("talkSessionReply", () => {
  it("は鍵と接続先と二つの上限だけを返す", () => {
    const reply = talkSessionReply({ value: "ek_abc", expires_at: 123, session: { id: "x" } });
    expect(reply).toEqual({
      ok: true,
      body: {
        ok: true,
        client_secret: "ek_abc",
        expires_at: 123,
        model: TALK_MODEL,
        url: `wss://api.openai.com/v1/realtime?model=${TALK_MODEL}`,
        max_seconds: TALK_MAX_SECONDS,
        idle_seconds: TALK_IDLE_SECONDS,
      },
    });
  });

  it("は古い形の応答からも鍵を取り出す", () => {
    const reply = talkSessionReply({ client_secret: { value: "ek_old" } });
    expect(reply.ok && reply.body.client_secret).toBe("ek_old");
  });

  it("は鍵が無ければ失敗にする", () => {
    expect(talkSessionReply({}).ok).toBe(false);
    expect(talkSessionReply({ value: "" }).ok).toBe(false);
    expect(talkSessionReply(null).ok).toBe(false);
  });
});

describe("mintTalkSession", () => {
  it("は API キーが無ければ OpenAI を呼ばずに 500 を返す", async () => {
    const fetchMock = vi.fn();
    vi.stubGlobal("fetch", fetchMock);
    const response = await mintTalkSession({});
    expect(response.status).toBe(500);
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it("は鍵を発行して端末向けの形で返す", async () => {
    const fetchMock = vi.fn(async () => new Response(JSON.stringify({ value: "ek_abc", expires_at: 9 })));
    vi.stubGlobal("fetch", fetchMock);

    const response = await mintTalkSession({ OPENAI_API_KEY: "sk-test" });
    expect(response.status).toBe(200);
    const body = (await response.json()) as any;
    expect(body.client_secret).toBe("ek_abc");
    expect(body.max_seconds).toBe(TALK_MAX_SECONDS);

    const [url, init] = fetchMock.mock.calls[0] as unknown as [string, RequestInit];
    expect(url).toBe("https://api.openai.com/v1/realtime/client_secrets");
    expect((init.headers as Record<string, string>).authorization).toBe("Bearer sk-test");
    expect(JSON.parse(init.body as string)).toEqual(talkSessionBody());
  });

  it("は OpenAI が断ったら状態コードを添えて 502 を返す", async () => {
    vi.stubGlobal("fetch", vi.fn(async () => new Response("bad shape", { status: 400 })));
    const response = await mintTalkSession({ OPENAI_API_KEY: "sk-test" });
    expect(response.status).toBe(502);
    const body = (await response.json()) as any;
    expect(body.status).toBe(400);
    expect(body.detail).toBe("bad shape");
  });

  it("は API キーを応答に含めない", async () => {
    vi.stubGlobal("fetch", vi.fn(async () => new Response("nope", { status: 401 })));
    const response = await mintTalkSession({ OPENAI_API_KEY: "sk-test" });
    expect(await response.text()).not.toContain("sk-test");
  });

  it("は OpenAI に届かなければ 502 を返す", async () => {
    vi.stubGlobal("fetch", vi.fn(async () => { throw new Error("network down"); }));
    const response = await mintTalkSession({ OPENAI_API_KEY: "sk-test" });
    expect(response.status).toBe(502);
  });
});
