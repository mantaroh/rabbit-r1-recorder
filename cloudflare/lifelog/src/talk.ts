/**
 * 通話: mints a short-lived credential for an open-ended spoken conversation.
 *
 * The third thing on this device that holds a live OpenAI session, after the
 * interpreter and 声かけ, and the plainest of the three. Nobody is being
 * translated and the device is not deciding whether it may speak: a person
 * picked 通話 from the menu, so the only question left is the one this module
 * exists to answer — who holds the API key. Not the device, for the reason
 * interpret.ts gives.
 *
 * The session is described here rather than on the device for the same reason
 * 声かけ does it: whatever is baked into the client secret cannot be changed by
 * the client holding it. The instructions, the model and the ceiling are this
 * account's decisions about its own money.
 *
 * No gate. The 会話モード shelved in BACKLOG.md refuses to open on days that
 * already had conversation in them, and that rule belongs to that feature. This
 * one is the ordinary case: bounded by a ceiling and by silence, not by a
 * judgment about whether the owner has talked enough today.
 */

export interface TalkEnv {
  OPENAI_API_KEY?: string;
}

/** The tier 声かけ runs on. A conversation is long, and this is a third the price. */
export const TALK_MODEL = "gpt-realtime-2.1-mini";

const CLIENT_SECRETS = "https://api.openai.com/v1/realtime/client_secrets";

/**
 * Hard stop on one call. The device enforces it too; this is the source.
 *
 * Fifteen minutes is a size, not a measurement. Long enough that nobody is cut
 * off mid-thought, short enough that a call left running on a desk is a bounded
 * mistake rather than an afternoon of billed audio.
 */
export const TALK_MAX_SECONDS = 15 * 60;

/**
 * How long neither side may say anything before the device hangs up.
 *
 * Sent down rather than fixed on the device so the two bounds are tuned in one
 * place.
 */
export const TALK_IDLE_SECONDS = 60;

/**
 * What the model is told it is.
 *
 * Each line is there because of where the reply ends up: a small speaker on a
 * desk, with nothing to read. Lists, headings and long answers are all things
 * that work on a screen and fall apart when spoken.
 *
 * The line about looking things up is there because it is true. This session
 * has no tools, and a voice that sounds as though it checked something is worse
 * than one that says it cannot.
 */
export const TALK_RULES = [
  "あなたは机の上に置かれた小さな端末の声です。日本語で話します。",
  "相手は端末の持ち主で、あなたと声で会話をしています。画面は見ていません。",
  "返事は話し言葉で、短くしてください。一度に話すのは二、三文までです。",
  "箇条書き、記号、見出し、URL は使わないでください。読み上げても伝わる言い方にしてください。",
  "相づちだけを返さないでください。理由を尋ねてよいし、違う見方を言ってもかまいません。",
  "調べ物はできません。分からないことは、分からないと言ってください。",
  "相手が話している途中だと思ったら、急がずに続きを待ってください。",
].join("\n");

/**
 * The one line of [TALK_RULES] that stops being true once the session can ask
 * Hermes, and what replaces it.
 */
const CANNOT_LOOK_UP = "調べ物はできません。分からないことは、分からないと言ってください。";

/**
 * The name the model calls and the device answers to. One word in two
 * codebases: the device matches on it, so changing it here without changing it
 * there gets a tool that is called and never answered.
 */
export const ASK_HERMES = "ask_hermes";

/**
 * When to ask, said to the model.
 *
 * The tool costs the conversation its whole point for a few seconds — the agent
 * behind it takes four at the least and the microphone is shut while it works —
 * so the default has to be not calling it. Small talk is named because that is
 * what most of a call is, and a model that checks with somebody else before
 * answering "how are you" is a worse thing to talk to than one that cannot
 * look anything up at all.
 *
 * The sentence before calling is there for the person, who otherwise hears the
 * device go quiet and has no way to tell thinking from a dropped call.
 */
export const HERMES_RULES = [
  "あなた自身は調べ物ができません。代わりに、ask_hermes で Hermes に問い合わせることができます。",
  "Hermes は持ち主の予定や記録を知っていて、調べ物や作業ができる別のエージェントです。",
  "持ち主の予定・記録・過去の出来事、最新の情報、調べ物、作業の依頼のときだけ ask_hermes を使ってください。",
  "雑談、相づち、あなたが自分で答えられることには ask_hermes を使わないでください。",
  "ask_hermes を使う前に、「確認しますね」のように短くひとこと言ってください。答えが返るまで数秒かかります。",
  "返ってきた内容は、二、三文の話し言葉にまとめて伝えてください。記号や URL は読み上げないでください。",
  "返ってきた内容に持ち主への質問が含まれていたら、それを尋ね、答えを含めてもう一度 ask_hermes を使ってください。",
  "問い合わせに失敗したら、そのことを短く伝えてください。答えを作らないでください。",
].join("\n");

/**
 * The tool itself. One argument, and it is a sentence: the agent on the other
 * end has not heard the conversation, so whatever it needs has to be in the
 * question.
 */
export const HERMES_TOOL = {
  type: "function",
  name: ASK_HERMES,
  description:
    "持ち主の予定や記録を知っていて、調べ物や作業ができる別のエージェント Hermes に問い合わせる。" +
    "雑談には使わない。",
  parameters: {
    type: "object",
    properties: {
      question: {
        type: "string",
        description:
          "Hermes に渡す質問や依頼。Hermes はこの会話を聞いていないので、" +
          "これだけで意味が通じる完結した文にする。",
      },
    },
    required: ["question"],
  },
} as const;

/**
 * The request that describes the session, as its own function so the shape can
 * be checked without calling anyone.
 *
 * Same audio settings as 声かけ, for the same reasons: the device sits on a
 * desk and hears a room, and it takes turns on the far side's reading of the
 * pauses rather than on a detector of its own.
 *
 * [withHermes] adds the tool and the rules for it. It is asked for rather than
 * always on because a tool is a promise the device has to keep: a session that
 * calls `ask_hermes` on a device that does not know the name waits for an
 * answer that never comes, and goes silent mid-conversation. A device that can
 * answer says so; one that cannot gets the session it always got.
 */
export function talkSessionBody(withHermes = false): Record<string, unknown> {
  const session: Record<string, unknown> = {
    type: "realtime",
    model: TALK_MODEL,
    instructions: withHermes
      ? TALK_RULES.replace(CANNOT_LOOK_UP, HERMES_RULES)
      : TALK_RULES,
    audio: {
      input: {
        noise_reduction: { type: "far_field" },
        transcription: { model: "gpt-realtime-whisper" },
        turn_detection: { type: "server_vad" },
      },
    },
  };
  if (withHermes) {
    session.tools = [HERMES_TOOL];
    session.tool_choice = "auto";
  }
  return { session };
}

/** Whether the device asked for the Hermes tool: `?tools=hermes`, and only that. */
export function wantsHermes(url: URL): boolean {
  return url.searchParams.get("tools") === "hermes";
}

/**
 * What the device is handed: the secret, where to use it, and the two bounds.
 *
 * Nothing else from the upstream body. It carries fields the device has no
 * business holding, and a null secret is an error here rather than something
 * for the device to discover by failing to connect.
 */
export function talkSessionReply(
  upstream: any,
  withHermes = false,
): { ok: true; body: Record<string, unknown> } | { ok: false } {
  const secret = upstream?.value ?? upstream?.client_secret?.value ?? null;
  if (typeof secret !== "string" || secret.length === 0) return { ok: false };
  return {
    ok: true,
    body: {
      ok: true,
      client_secret: secret,
      expires_at: upstream?.expires_at ?? null,
      model: TALK_MODEL,
      url: `wss://api.openai.com/v1/realtime?model=${TALK_MODEL}`,
      max_seconds: TALK_MAX_SECONDS,
      idle_seconds: TALK_IDLE_SECONDS,
      // Said back, so a device can tell a Worker that granted the tool from
      // an older one that ignored the request for it.
      tools: withHermes ? ["hermes"] : [],
    },
  };
}

export async function mintTalkSession(env: TalkEnv, url?: URL): Promise<Response> {
  const withHermes = url ? wantsHermes(url) : false;
  if (!env.OPENAI_API_KEY) {
    return json(
      {
        error: "server missing OPENAI_API_KEY",
        hint: "wrangler secret put OPENAI_API_KEY",
      },
      500,
    );
  }

  let response: Response;
  try {
    response = await fetch(CLIENT_SECRETS, {
      method: "POST",
      headers: {
        authorization: `Bearer ${env.OPENAI_API_KEY}`,
        "content-type": "application/json",
      },
      body: JSON.stringify(talkSessionBody(withHermes)),
    });
  } catch (error) {
    return json({ error: "could not reach OpenAI", detail: String(error).slice(0, 200) }, 502);
  }

  const text = await response.text();
  if (!response.ok) {
    // Passed through rather than flattened, for the reason interpret.ts gives:
    // a 401 means the key and a 400 means this request shape has drifted from
    // the API, and a device told only "failed" cannot tell those apart.
    return json({ error: "OpenAI refused", status: response.status, detail: text.slice(0, 400) }, 502);
  }

  let parsed: unknown;
  try {
    parsed = JSON.parse(text);
  } catch {
    return json({ error: "OpenAI returned unparseable JSON" }, 502);
  }

  const reply = talkSessionReply(parsed, withHermes);
  if (!reply.ok) return json({ error: "OpenAI returned no client secret" }, 502);
  return json(reply.body);
}

function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body, null, 2), {
    status,
    headers: { "content-type": "application/json; charset=utf-8" },
  });
}
