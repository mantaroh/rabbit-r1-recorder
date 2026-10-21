/**
 * One page of a day, newest first.
 *
 * A day used to come back whole. With the PC recording both screens every
 * minute on top of the R1, that is thousands of pictures, and the page drew
 * every one of them. Now the day is laid out in full from the cheap columns --
 * ids, times, where a picture came from -- and only the page being shown is
 * filled in with captions, transcripts and OCR.
 *
 * The layout has to be done in full, not with LIMIT/OFFSET, because an entry
 * is not a row: a PC capture is two rows and a glasses import is hundreds, and
 * a page boundary must never cut one in half.
 */
import { groupPhotos, type PhotoGroup, type PhotoRow } from "./day-group";

export const PAGE_SIZES = [20, 50, 100];
export const DEFAULT_PAGE_SIZE = 50;

export interface SegmentHead {
  segment_id: string;
  started_at: string;
  status: string;
  voiced_ratio: number | null;
  transcript: string | null;
  /** 0 or 1: whether the transcript is one of Whisper's stock phrases. */
  stock_phrase: number | null;
  device_id?: string | null;
}

/**
 * 議事録で発言者を分けるためのラベル。PC の会議録音は自分（マイク）と
 * 相手（出力音）の2本が同じ時刻で並ぶ。R1 にはラベルを付けない。
 */
export function deviceLabel(deviceId: string | null | undefined): string | null {
  const match = /^pc-[A-Za-z0-9]+-(mic|out)$/.exec(deviceId ?? "");
  if (!match) return null;
  return match[1] === "mic" ? "PC · 自分" : "PC · 相手";
}

/** 同じ時刻の2本は自分→相手。並びの向きに関係なくこの順に置く。 */
function speakerRank(entry: EntryHead): number {
  return entry.kind === "audio" && entry.segment.device_id?.endsWith("-out") ? 1 : 0;
}

export type EntryHead =
  | { kind: "audio"; at: string; segment: SegmentHead }
  | { kind: "photo"; at: string; group: PhotoGroup };

/**
 * What the day view shows as a segment's words.
 *
 * A stock phrase is Whisper talking to itself; the recording stays, the text
 * does not get shown.
 */
export function segmentText(row: SegmentHead): string {
  return row.stock_phrase ? "" : String(row.transcript ?? "").trim();
}

/**
 * Every entry of the day, newest first.
 *
 * Silent segments are left out unless `quiet` is set. The page used to hide
 * them after the fact, which is fine for a whole day and wrong for a page of
 * one: fifty entries with forty hidden would show ten.
 *
 * `audioOnly` is the audio tab: no photos, and oldest first, because it is
 * read as a conversation and played through from one segment to the next.
 * Leaving the photos out here rather than on the page is the same reasoning
 * as for silent segments.
 */
export function dayEntries(segments: SegmentHead[], photos: PhotoRow[], quiet: boolean, audioOnly = false): EntryHead[] {
  const entries: EntryHead[] = [];
  for (const segment of segments) {
    if (!quiet && !segmentText(segment)) continue;
    entries.push({ kind: "audio", at: segment.started_at, segment });
  }
  if (!audioOnly) {
    for (const group of groupPhotos(photos)) {
      entries.push({ kind: "photo", at: group.at, group });
    }
  }
  // Parsed, not compared as text: the R1 stamps +09:00 and the PC stamps Z,
  // and the PC's milliseconds are what order two captures in one second.
  // Array.prototype.sort is stable, so equal instants keep their input order.
  const order = audioOnly ? 1 : -1;
  entries.sort((a, b) => order * (Date.parse(a.at) - Date.parse(b.at)) || speakerRank(a) - speakerRank(b));
  return entries;
}

export function perPageOf(raw: number | null): number {
  return raw !== null && PAGE_SIZES.includes(raw) ? raw : DEFAULT_PAGE_SIZE;
}

/** A page past the end comes back empty with the totals, so the caller can step back. */
export function pageOf<T>(items: T[], rawPage: number, perPage: number) {
  const page = Number.isFinite(rawPage) && rawPage >= 1 ? Math.trunc(rawPage) : 1;
  const start = (page - 1) * perPage;
  return {
    page,
    perPage,
    totalEntries: items.length,
    totalPages: Math.ceil(items.length / perPage),
    items: items.slice(start, start + perPage),
  };
}
