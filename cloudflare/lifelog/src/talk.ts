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
 * The request that describes the session, as its own function so the shape can
 * be checked without calling anyone.
 *
 * Same audio settings as 声かけ, for the same reasons: the device sits on a
 * desk and hears a room, and it takes turns on the far side's reading of the
 * pauses rather than on a detector of its own.
 */
export function talkSessionBody(): Record<string, unknown> {
  return {
    session: {
      type: "realtime",
      model: TALK_MODEL,
      instructions: TALK_RULES,
      audio: {
        input: {
          noise_reduction: { type: "far_field" },
          transcription: { model: "gpt-realtime-whisper" },
          turn_detection: { type: "server_vad" },
        },
      },
    },
  };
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
    },
  };
}

export async function mintTalkSession(env: TalkEnv): Promise<Response> {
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
      body: JSON.stringify(talkSessionBody()),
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

  const reply = talkSessionReply(parsed);
  if (!reply.ok) return json({ error: "OpenAI returned no client secret" }, 502);
  return json(reply.body);
}

function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body, null, 2), {
    status,
    headers: { "content-type": "application/json; charset=utf-8" },
  });
}
