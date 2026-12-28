import { afterEach, describe, expect, it, vi } from "vitest";
import {
  ASK_HERMES,
  HERMES_TOOL,
  mintTalkSession,
  talkSessionBody,
  talkSessionReply,
  wantsHermes,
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
        tools: [],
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

describe("Hermes への問い合わせ", () => {
  it("は頼まれなければ道具を付けない", () => {
    const body = talkSessionBody() as any;
    expect(body.session.tools).toBeUndefined();
    expect(body.session.tool_choice).toBeUndefined();
    expect(body.session.instructions).toContain("調べ物はできません");
    expect(body.session.instructions).not.toContain(ASK_HERMES);
  });

  it("は頼まれたら道具を 1 つ付け、呼ぶかどうかはモデルに任せる", () => {
    const body = talkSessionBody(true) as any;
    expect(body.session.tools).toEqual([HERMES_TOOL]);
    expect(body.session.tool_choice).toBe("auto");
    expect(HERMES_TOOL.name).toBe("ask_hermes");
    expect(HERMES_TOOL.parameters.required).toEqual(["question"]);
  });

  it("は道具つきの指示文で、調べられないという行を問い合わせの決まりに差し替える", () => {
    const text = (talkSessionBody(true) as any).session.instructions as string;
    expect(text).not.toContain("調べ物はできません。分からないことは");
    expect(text).toContain("雑談、相づち、あなたが自分で答えられることには ask_hermes を使わないでください");
    expect(text).toContain("短くひとこと言ってください");
    // 読み上げ向けの決まりは、道具つきでも残る。
    expect(text).toContain("返事は話し言葉で、短くしてください");
  });

  it("は道具つきでも音声の設定を変えない", () => {
    expect((talkSessionBody(true) as any).session.audio).toEqual((talkSessionBody() as any).session.audio);
  });

  it("は tools=hermes のときだけ道具を付ける", () => {
    expect(wantsHermes(new URL("https://x/v1/talk/session?tools=hermes"))).toBe(true);
    expect(wantsHermes(new URL("https://x/v1/talk/session"))).toBe(false);
    expect(wantsHermes(new URL("https://x/v1/talk/session?tools=other"))).toBe(false);
    expect(wantsHermes(new URL("https://x/v1/talk/session?tools=hermes,other"))).toBe(false);
  });

  it("は付けた道具を応答で知らせる", () => {
    const withTool = talkSessionReply({ value: "ek_abc" }, true);
    const without = talkSessionReply({ value: "ek_abc" });
    expect(withTool.ok && withTool.body.tools).toEqual(["hermes"]);
    expect(without.ok && without.body.tools).toEqual([]);
  });

  it("は tools=hermes で呼ばれたら、道具つきのセッションを OpenAI に頼む", async () => {
    const fetchMock = vi.fn(async () => new Response(JSON.stringify({ value: "ek_abc" })));
    vi.stubGlobal("fetch", fetchMock);

    const response = await mintTalkSession(
      { OPENAI_API_KEY: "sk-test" },
      new URL("https://lifelog.example/v1/talk/session?tools=hermes"),
    );
    expect(((await response.json()) as any).tools).toEqual(["hermes"]);
    const [, init] = fetchMock.mock.calls[0] as unknown as [string, RequestInit];
    expect(JSON.parse(init.body as string)).toEqual(JSON.parse(JSON.stringify(talkSessionBody(true))));
  });

  it("は引数なしで呼ばれたら、これまでと同じセッションを頼む", async () => {
    const fetchMock = vi.fn(async () => new Response(JSON.stringify({ value: "ek_abc" })));
    vi.stubGlobal("fetch", fetchMock);

    const response = await mintTalkSession(
      { OPENAI_API_KEY: "sk-test" },
      new URL("https://lifelog.example/v1/talk/session"),
    );
    expect(((await response.json()) as any).tools).toEqual([]);
    const [, init] = fetchMock.mock.calls[0] as unknown as [string, RequestInit];
    expect(JSON.parse(init.body as string)).toEqual(talkSessionBody());
  });
});
