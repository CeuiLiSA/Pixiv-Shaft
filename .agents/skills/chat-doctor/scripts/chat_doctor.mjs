#!/usr/bin/env node
/**
 * Zero-dependency CLI for Pixiv-Shaft `chat-doctor` skill.
 *
 * Fetches inbound 1v1 developer feedback DMs addressed to `meppoi` (UID 31660292)
 * from `shaft-api-v2` (read-only over `ssh shaft-v2` loopback HTTP API), reconciles
 * them against live GitHub issues in `CeuiLiSA/Pixiv-Shaft` using embedded
 * `<!-- chat-doctor:v1 ... -->` markers + semantic overlap hints, and provides
 * hard-guarded, idempotent `create-issue` / `comment-issue` commands that block
 * duplicate submissions and PII/secret leaks.
 *
 * Commands:
 *   scan          Read-only fetch of DMs + GitHub markers + episode triage
 *   check-dedup   Check whether message IDs / fp / thread are already on GitHub
 *   create-issue  Create a GitHub issue with live dedup lock, PII guard & marker
 *   comment-issue Append a comment to an existing issue with live dedup lock & marker
 *   ignore        Record non-feedback noise message IDs in local ignore ledger
 *   unignore      Remove message IDs from local ignore ledger
 *
 * Environment overrides:
 *   SHAFT_V2_SSH_HOST     SSH alias for shaft-api-v2 host (default: shaft-v2)
 *   CHAT_DOCTOR_DEV_UID   Developer Pixiv UID (default: 31660292, meppoi)
 *   CHAT_DOCTOR_REPO      Target GitHub repo (default: CeuiLiSA/Pixiv-Shaft)
 *   CHAT_DOCTOR_STATE_DIR Local state dir for optional noise ignore ledger
 */

import { execFileSync } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

export const DEFAULT_SSH_HOST = process.env.SHAFT_V2_SSH_HOST || "shaft-v2";
export const DEFAULT_DEV_UID = Number(process.env.CHAT_DOCTOR_DEV_UID || 31660292);
export const DEFAULT_REPO = process.env.CHAT_DOCTOR_REPO || "CeuiLiSA/Pixiv-Shaft";
export const DEFAULT_GAP_HOURS = 24;
export const DEFAULT_DEV_REPLY_SPLIT_HOURS = 4;
export const DEFAULT_GH_LIMIT = 200;

const MARKER_RE = /<!--\s*chat-doctor:v1\s+([^>]+?)\s*-->/g;
const HEX12_RE = /^[0-9a-f]{12}$/;
const SSH_HOST_RE = /^[A-Za-z0-9._@:-]+$/;
const REPO_RE = /^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/;

const BOOLEAN_FLAGS = new Set([
  "json",
  "dry-run",
  "include-synced",
  "include-ignored",
  "include-dev-only",
  "no-client-info",
  "allow-similar-title",
  "help",
  "h",
]);

const NOISE_EXACT_SET = new Set([
  "你好", "您好", "在吗", "在不在", "哈喽", "hello", "hi", "hey",
  "谢谢", "感谢", "多谢", "辛苦了", "好的", "好哒", "收到", "明白",
  "嗯", "嗯嗯", "哦", "哦哦", "ok", "okay", "thx", "thanks", "ty",
  "test", "测试", "加油", "太好用了", "很好用", "赞", "厉害",
]);

const STOP_TOKENS = new Set([
  "pixiv", "shaft", "pixiv-shaft", "github", "android", "http", "https", "com",
  "faq", "md", "issue", "issues", "app", "blob", "master", "ceuilisa",
]);

const STOP_BIGRAMS = new Set([
  "这个", "那个", "可以", "不能", "无法", "没有", "不是", "就是", "一下", "一个",
  "还是", "但是", "因为", "所以", "如果", "已经", "现在", "目前", "请问", "希望",
  "建议", "作者", "你好", "您好", "谢谢", "感谢", "功能", "问题", "使用", "时候",
  "怎么", "什么", "为什么", "能否", "能不能", "好像", "感觉", "有点", "比较", "非常",
  "之后", "以后", "之前", "然后", "或者", "另外", "以及", "关于", "对于", "发现",
  "遇到", "出现", "导致", "显示", "点击", "打开", "里面", "页面", "界面", "图片",
  "反馈", "私聊", "开发者", "事项", "确认", "最新", "版本", "重复", "其它", "其他",
  "直接", "支持", "增加", "进行", "通过", "需要", "想要", "知道", "方便", "相关",
  "一些", "具体", "以下", "其中", "一种", "实现", "方式", "普通", "明确", "提示",
  "影响", "基础", "添加", "针对",
]);

// Remote read-only Python fetcher executed via `ssh <host> python3 - <devUid> <includeClientInfo>`.
// Reads secrets strictly in remote process memory; NEVER prints or returns secrets.
const REMOTE_FETCH_PY = `
import base64
import hashlib
import hmac
import json
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

API_BASE = "http://127.0.0.1:8080"
SECRET_PATH = "/etc/shaft-api-v2/events-hmac-secret"
ADMIN_PASS_PATH = "/etc/shaft-api-v2/admin-password"

def read_secret(path):
    with open(path, "r", encoding="utf-8") as f:
        val = f.read().strip()
    if not val:
        raise RuntimeError(f"empty secret file: {path}")
    return val

def http_json(url, headers=None, timeout=15):
    req = urllib.request.Request(url, headers=headers or {})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        raise RuntimeError(f"HTTP {e.code} on {urllib.parse.urlparse(url).path}") from None
    except urllib.error.URLError as e:
        raise RuntimeError(f"URLError on {urllib.parse.urlparse(url).path}: {e.reason}") from None

def sign_headers(secret, uid):
    ts = str(int(time.time() * 1000))
    sig = hmac.new(secret.encode("utf-8"), f"{uid}|{ts}".encode("utf-8"), hashlib.sha256).hexdigest()
    return ts, {"X-Shaft-Sign": sig}

def parse_id_ranges(raw):
    out = set()
    if not raw:
        return out
    for part in raw.split(","):
        tok = part.strip()
        if not tok:
            continue
        if "-" in tok:
            a, b = tok.split("-", 1)
            start, end = int(a), int(b)
            if 0 < start <= end and (end - start) <= 50000:
                out.update(range(start, end + 1))
        else:
            val = int(tok)
            if val > 0:
                out.add(val)
    return out

def main():
    dev_uid = int(sys.argv[1])
    include_client_info = sys.argv[2] == "1"
    skip_msg_ids = parse_id_ranges(sys.argv[3] if len(sys.argv) > 3 else "")

    hmac_secret = read_secret(SECRET_PATH)
    admin_pass = read_secret(ADMIN_PASS_PATH)
    admin_headers = {
        "Authorization": "Basic " + base64.b64encode(f"admin:{admin_pass}".encode("utf-8")).decode("ascii")
    }

    dev_profile = None
    try:
        dev_profile = http_json(f"{API_BASE}/api/v1/chat/profile?uid={dev_uid}")
    except Exception:
        dev_profile = {"uid": dev_uid, "display_name": None}

    # 1. Paginate DM conversation list for dev_uid
    dm_convs = []
    seen_rooms = set()
    cursor = None
    for _ in range(50):
        ts, sig_hdrs = sign_headers(hmac_secret, dev_uid)
        qs = f"uid={dev_uid}&ts={ts}&limit=200"
        if cursor:
            qs += "&cursor=" + urllib.parse.quote(cursor, safe="")
        data = http_json(f"{API_BASE}/api/v1/chat/conversations?{qs}", headers=sig_hdrs)
        for item in data.get("items", []):
            if item.get("kind") != "dm":
                continue
            rid = str(item.get("room_id", ""))
            if not rid or rid in seen_rooms:
                continue
            seen_rooms.add(rid)
            dm_convs.append(item)
        next_cursor = data.get("next_cursor")
        if not next_cursor or next_cursor == cursor:
            break
        cursor = next_cursor

    # 2. Fetch full retained message history per DM room via rate-limit-free admin endpoint
    rooms_out = []
    for conv in dm_convs:
        room_id = str(conv["room_id"])
        peer_uid = conv.get("peer_uid")
        peer_display_name = conv.get("peer_display_name")

        # Opaque, uninvertible cross-machine thread key (never exposes room_id / peer_uid publicly)
        thread_key = hmac.new(
            hmac_secret.encode("utf-8"),
            f"chat-doctor:thread:{room_id}".encode("utf-8"),
            hashlib.sha256,
        ).hexdigest()[:12]

        msg_by_id = {}
        before_id = None
        for _ in range(20):
            qs = f"room={urllib.parse.quote(room_id, safe='')}&limit=500"
            if before_id is not None:
                qs += f"&before={before_id}"
            rdata = http_json(f"{API_BASE}/admin/api/chat/recent?{qs}", headers=admin_headers)
            batch = rdata.get("items", [])
            if not batch:
                break
            for m in batch:
                mid = m.get("id")
                if isinstance(mid, int):
                    msg_by_id[mid] = m
            next_before = rdata.get("next_before")
            if len(batch) < 500 or next_before is None or (before_id is not None and next_before >= before_id):
                break
            before_id = next_before

        msgs_sorted = [msg_by_id[k] for k in sorted(msg_by_id.keys())]
        user_msg_count = sum(1 for m in msgs_sorted if m.get("uid") != dev_uid)
        if not msgs_sorted:
            room_kind = "empty"
        elif user_msg_count == 0:
            room_kind = "dev_only"
        else:
            room_kind = "inbound"

        # Best-effort telemetry lookup: ONLY for rooms that still have unhandled user messages
        # (avoids hitting the 16-27 GB shaft-events.db for already-synced/ignored rooms).
        # ONLY platform / app_version / last_event_ts are kept; client_id and event meta are stripped here.
        has_unhandled_user_msg = any(
            m.get("uid") != dev_uid and m.get("id") not in skip_msg_ids
            for m in msgs_sorted
        )
        client_info = None
        if room_kind == "inbound" and include_client_info and has_unhandled_user_msg and isinstance(peer_uid, int) and peer_uid > 0:
            try:
                bdata = http_json(
                    f"{API_BASE}/admin/api/uid-bindings?uid={peer_uid}&limit=3&sort=recent",
                    headers=admin_headers,
                )
                bindings = bdata.get("items", [])
                for b in bindings:
                    if b.get("event_count") == 0:
                        continue
                    cid = b.get("client_id")
                    if not isinstance(cid, str) or len(cid) != 64:
                        continue
                    edata = http_json(
                        f"{API_BASE}/admin/api/recent?client_id={cid}&limit=1",
                        headers=admin_headers,
                    )
                    evs = edata.get("events", [])
                    if evs:
                        ev = evs[0]
                        client_info = {
                            "platform": ev.get("platform"),
                            "app_version": ev.get("app_version"),
                            "last_event_ts": ev.get("ts"),
                        }
                        break
            except Exception:
                client_info = None

        trimmed_msgs = []
        for m in msgs_sorted:
            trimmed_msgs.append({
                "id": m.get("id"),
                "uid": m.get("uid"),
                "is_dev": m.get("uid") == dev_uid,
                "client_msg_id": m.get("client_msg_id"),
                "text": m.get("text") or "",
                "illust_id": m.get("illust_id"),
                "sticker_id": m.get("sticker_id"),
                "has_attachment": bool(m.get("has_attachment")),
                "ts": m.get("ts"),
                "reply_to_uid": m.get("reply_to_uid"),
                "reply_to_cmid": m.get("reply_to_cmid"),
                "reply_text": m.get("reply_text"),
            })

        rooms_out.append({
            "room_id": room_id,
            "thread_key": thread_key,
            "peer_uid": peer_uid,
            "peer_display_name": peer_display_name,
            "unread_count": conv.get("unread_count", 0),
            "last_read_message_id": conv.get("last_read_message_id", 0),
            "room_kind": room_kind,
            "client_info": client_info,
            "messages": trimmed_msgs,
        })

    print(json.dumps({
        "fetched_at": int(time.time() * 1000),
        "dev_uid": dev_uid,
        "dev_display_name": dev_profile.get("display_name") if isinstance(dev_profile, dict) else None,
        "rooms": rooms_out,
    }, ensure_ascii=False))

if __name__ == "__main__":
    main()
`;

// ──────────────────────────── ARG PARSING ────────────────────────────

export function parseArgs(argv) {
  const args = { _: [], label: [] };
  for (let i = 0; i < argv.length; i++) {
    const token = argv[i];
    if (token === "--") {
      args._.push(...argv.slice(i + 1));
      break;
    }
    if (token === "-h") {
      args.h = true;
      continue;
    }
    if (token.startsWith("--")) {
      const eq = token.indexOf("=");
      let key;
      let val;
      if (eq !== -1) {
        key = token.slice(2, eq);
        val = token.slice(eq + 1);
      } else {
        key = token.slice(2);
        if (BOOLEAN_FLAGS.has(key)) {
          val = true;
        } else {
          const next = argv[i + 1];
          if (next === undefined) {
            throw new Error(`Option --${key} requires a value`);
          }
          val = next;
          i++;
        }
      }
      if (key === "label") {
        if (typeof val === "string") {
          for (const part of val.split(",")) {
            const trimmed = part.trim();
            if (trimmed) args.label.push(trimmed);
          }
        }
      } else {
        args[key] = val;
      }
    } else {
      args._.push(token);
    }
  }
  return args;
}

export function parsePositiveIntOption(raw, fallback, name) {
  if (raw === undefined) return fallback;
  const n = Number(raw);
  if (!Number.isInteger(n) || n <= 0) {
    throw new Error(`Invalid --${name}: expected positive integer, got ${JSON.stringify(raw)}`);
  }
  return n;
}

export function parsePositiveNumberOption(raw, fallback, name) {
  if (raw === undefined) return fallback;
  const n = Number(raw);
  if (!Number.isFinite(n) || n <= 0) {
    throw new Error(`Invalid --${name}: expected positive number, got ${JSON.stringify(raw)}`);
  }
  return n;
}

export function compressMsgIdsToRanges(ids) {
  const sorted = [...new Set(ids)].filter((n) => Number.isInteger(n) && n > 0).sort((a, b) => a - b);
  if (sorted.length === 0) return "";
  const parts = [];
  let start = sorted[0];
  let end = sorted[0];
  for (let i = 1; i < sorted.length; i++) {
    if (sorted[i] === end + 1) {
      end = sorted[i];
    } else {
      parts.push(start === end ? String(start) : `${start}-${end}`);
      start = end = sorted[i];
    }
  }
  parts.push(start === end ? String(start) : `${start}-${end}`);
  return parts.join(",");
}

// ──────────────────────────── PURE HELPERS ───────────────────────────

export function normalizeText(text) {
  return String(text || "")
    .normalize("NFKC")
    .toLowerCase()
    .replace(/\s+/g, " ")
    .trim();
}

export function normalizeTitle(title) {
  return normalizeText(title)
    .replace(/^\[(bug|feat|feature|enhancement|question|反馈)\]\s*/i, "")
    .replace(/[\p{P}\p{S}\s]+/gu, "");
}

export function parseMsgIds(raw) {
  if (Array.isArray(raw)) {
    const out = new Set();
    for (const v of raw) {
      const n = Number(v);
      if (!Number.isInteger(n) || n <= 0) {
        throw new Error(`Invalid message ID: ${v}`);
      }
      out.add(n);
    }
    return [...out].sort((a, b) => a - b);
  }
  const str = String(raw ?? "").trim();
  if (!str) throw new Error("Message IDs cannot be empty");
  const out = new Set();
  for (const part of str.split(",")) {
    const token = part.trim();
    if (!token) continue;
    const rangeMatch = token.match(/^(\d+)-(\d+)$/);
    if (rangeMatch) {
      const start = Number(rangeMatch[1]);
      const end = Number(rangeMatch[2]);
      if (!Number.isInteger(start) || !Number.isInteger(end) || start <= 0 || end < start || end - start > 500) {
        throw new Error(`Invalid message ID range: ${token}`);
      }
      for (let id = start; id <= end; id++) out.add(id);
    } else if (/^\d+$/.test(token)) {
      const id = Number(token);
      if (!Number.isInteger(id) || id <= 0) {
        throw new Error(`Invalid message ID: ${token}`);
      }
      out.add(id);
    } else {
      throw new Error(`Malformed message ID token: ${token}`);
    }
  }
  if (out.size === 0) throw new Error("No valid message IDs provided");
  return [...out].sort((a, b) => a - b);
}

export function computeEpisodeFingerprint(threadKey, messages) {
  const sorted = [...messages].sort((a, b) => a.id - b.id);
  const canonical = sorted
    .map((m) => `${m.client_msg_id || String(m.ts || m.id)}:${normalizeText(m.text)}`)
    .join("\n");
  return crypto
    .createHash("sha256")
    .update(`${threadKey}|${canonical}`)
    .digest("hex")
    .slice(0, 12);
}

export function computeFallbackFingerprint(threadKey, msgIds) {
  const sorted = [...msgIds].sort((a, b) => a - b);
  return crypto
    .createHash("sha256")
    .update(`ids:${threadKey}:${sorted.join(",")}`)
    .digest("hex")
    .slice(0, 12);
}

export function formatMarker({ thread, msgIds, fp }) {
  const sorted = parseMsgIds(msgIds);
  if (!HEX12_RE.test(thread)) throw new Error(`Invalid thread key (expected 12 lowercase hex): ${thread}`);
  const finalFp = fp || computeFallbackFingerprint(thread, sorted);
  if (!HEX12_RE.test(finalFp)) throw new Error(`Invalid fingerprint (expected 12 lowercase hex): ${finalFp}`);
  return `<!-- chat-doctor:v1 thread=${thread} msgs=${sorted.join(",")} fp=${finalFp} -->`;
}

export function parseMarkersFromText(text) {
  const results = [];
  if (typeof text !== "string" || !text.includes("chat-doctor:v1")) return results;
  MARKER_RE.lastIndex = 0;
  let match;
  while ((match = MARKER_RE.exec(text)) !== null) {
    const attrs = {};
    for (const token of match[1].trim().split(/\s+/)) {
      const eq = token.indexOf("=");
      if (eq <= 0) continue;
      attrs[token.slice(0, eq).trim()] = token.slice(eq + 1).trim();
    }
    let msgIds = [];
    if (attrs.msgs) {
      try {
        msgIds = parseMsgIds(attrs.msgs);
      } catch {
        msgIds = [];
      }
    }
    results.push({
      thread: attrs.thread || null,
      msgIds,
      fp: attrs.fp || null,
      raw: match[0],
    });
  }
  return results;
}

export function buildMarkerIndex(issues) {
  const syncedMsgIds = new Map();
  const syncedFingerprints = new Map();
  const threadIssues = new Map();

  function recordMarker(marker, issue, source, sourceUrl) {
    const ref = {
      issueNumber: issue.number,
      issueTitle: issue.title,
      issueState: issue.state,
      issueUrl: issue.url,
      source,
      sourceUrl: sourceUrl || issue.url,
    };
    for (const mid of marker.msgIds) {
      if (!syncedMsgIds.has(mid)) syncedMsgIds.set(mid, ref);
    }
    if (marker.fp && !syncedFingerprints.has(marker.fp)) {
      syncedFingerprints.set(marker.fp, ref);
    }
    if (marker.thread) {
      if (!threadIssues.has(marker.thread)) threadIssues.set(marker.thread, new Map());
      const byNum = threadIssues.get(marker.thread);
      const existing = byNum.get(issue.number);
      if (existing) {
        for (const mid of marker.msgIds) existing.msgIds.add(mid);
      } else {
        byNum.set(issue.number, {
          issueNumber: issue.number,
          issueTitle: issue.title,
          issueState: issue.state,
          issueUrl: issue.url,
          msgIds: new Set(marker.msgIds),
        });
      }
    }
  }

  for (const issue of issues) {
    for (const m of parseMarkersFromText(issue.body || "")) {
      recordMarker(m, issue, "issue_body", issue.url);
    }
    for (const c of issue.comments || []) {
      for (const m of parseMarkersFromText(c.body || "")) {
        recordMarker(m, issue, "comment", c.url || issue.url);
      }
    }
  }

  const threadIssuesObj = new Map();
  for (const [thread, byNum] of threadIssues.entries()) {
    const list = [...byNum.values()]
      .map((entry) => ({
        issueNumber: entry.issueNumber,
        issueTitle: entry.issueTitle,
        issueState: entry.issueState,
        issueUrl: entry.issueUrl,
        msgIds: [...entry.msgIds].sort((a, b) => a - b),
      }))
      .sort((a, b) => b.issueNumber - a.issueNumber);
    threadIssuesObj.set(thread, list);
  }

  return { syncedMsgIds, syncedFingerprints, threadIssues: threadIssuesObj };
}

export function detectNoiseHint(episodeMsgs) {
  if (!episodeMsgs.length) return "empty";
  const hasAttachment = episodeMsgs.some((m) => m.has_attachment);
  const hasIllust = episodeMsgs.some((m) => m.illust_id != null);
  if (hasAttachment || hasIllust) return null;

  const nonStickerTexts = episodeMsgs
    .filter((m) => !m.sticker_id)
    .map((m) => normalizeText(m.text))
    .filter(Boolean);

  if (nonStickerTexts.length === 0) return "sticker_only";

  const combined = nonStickerTexts.join(" ").replace(/[！!。.,，？?~～\s]+/g, "");
  if (!combined) return "punctuation_only";
  if (NOISE_EXACT_SET.has(combined)) return "greeting_or_thanks";
  if (combined.length <= 2 && /^[a-z0-9]+$/i.test(combined)) return "very_short";
  return null;
}

export function stripIssueBoilerplate(body) {
  return String(body || "")
    .replace(MARKER_RE, "")
    .replace(/###\s*Acknowledgements[\s\S]*?(?=\n###\s|$)/gi, "")
    .replace(/https?:\/\/\S+/g, " ")
    .replace(/_No response_/gi, " ");
}

export function extractSemanticTokens(text) {
  const norm = normalizeText(text).replace(/https?:\/\/\S+/g, " ");
  const tokens = new Set();

  // ASCII / alphanumeric words >= 2 chars
  for (const m of norm.matchAll(/[a-z0-9][a-z0-9._-]{1,}/g)) {
    const w = m[0];
    if (/^\d+$/.test(w) && w.length < 4) continue;
    if (STOP_TOKENS.has(w)) continue;
    tokens.add(w);
  }

  // Contiguous CJK runs -> 2-char bigrams
  for (const m of norm.matchAll(/[\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}]{2,}/gu)) {
    const run = m[0];
    for (let i = 0; i < run.length - 1; i++) {
      const bg = run.slice(i, i + 2);
      if (!STOP_BIGRAMS.has(bg)) tokens.add(bg);
    }
  }
  return tokens;
}

export function findSimilarIssues(episodeText, issues, maxResults = 3) {
  const queryTokens = extractSemanticTokens(episodeText);
  if (queryTokens.size === 0) return [];
  const cutoffMs = Date.now() - 45 * 86_400_000;

  const scored = [];
  for (const issue of issues) {
    const updatedMs = Date.parse(issue.updatedAt || issue.createdAt || "") || 0;
    if (issue.state !== "OPEN" && updatedMs < cutoffMs) continue;

    const titleTokens = extractSemanticTokens(issue.title || "");
    const bodyTokens = extractSemanticTokens(stripIssueBoilerplate(issue.body || "").slice(0, 600));

    let titleHits = 0;
    let bodyHits = 0;
    const matched = [];
    for (const tok of queryTokens) {
      if (titleTokens.has(tok)) {
        titleHits++;
        matched.push(tok);
      } else if (bodyTokens.has(tok)) {
        bodyHits++;
        if (matched.length < 6) matched.push(tok);
      }
    }

    const weightedHits = titleHits * 2 + bodyHits;
    if (titleHits < 1 && bodyHits < 3) continue;
    if (weightedHits < 3) continue;

    const denom = Math.max(4, Math.min(queryTokens.size, 18));
    const score = Number((weightedHits / denom).toFixed(2));
    if (score < 0.22) continue;

    scored.push({
      number: issue.number,
      state: issue.state,
      title: issue.title,
      url: issue.url,
      labels: issue.labels || [],
      score,
      matched: matched.slice(0, 5),
    });
  }

  scored.sort((a, b) => {
    if (a.state !== b.state) return a.state === "OPEN" ? -1 : 1;
    if (b.score !== a.score) return b.score - a.score;
    return b.number - a.number;
  });
  return scored.slice(0, maxResults);
}

export function splitRoomIntoEpisodes(room, {
  syncedMsgIds,
  syncedFingerprints,
  threadIssues,
  ignoredMsgIds,
  gapHours = DEFAULT_GAP_HOURS,
  devReplySplitHours = DEFAULT_DEV_REPLY_SPLIT_HOURS,
}) {
  const allMsgs = [...(room.messages || [])].sort((a, b) => a.id - b.id);
  const userMsgs = allMsgs.filter((m) => !m.is_dev);
  const devMsgs = allMsgs.filter((m) => m.is_dev);

  const synced = [];
  const ignored = [];
  const pending = [];

  for (const m of userMsgs) {
    if (syncedMsgIds.has(m.id)) {
      synced.push({ msg: m, match: syncedMsgIds.get(m.id) });
    } else if (ignoredMsgIds.has(m.id)) {
      ignored.push(m);
    } else {
      pending.push(m);
    }
  }

  if (pending.length === 0) {
    return {
      synced,
      ignored,
      episodes: [],
    };
  }

  const gapMs = gapHours * 3600_000;
  const devSplitMs = devReplySplitHours * 3600_000;

  const groups = [];
  let cur = [pending[0]];
  for (let i = 1; i < pending.length; i++) {
    const prev = pending[i - 1];
    const curr = pending[i];
    const dt = (curr.ts || 0) - (prev.ts || 0);

    const hasSyncedBetween = synced.some((s) => s.msg.id > prev.id && s.msg.id < curr.id);
    const devBetween = devMsgs.filter((d) => d.id > prev.id && d.id < curr.id);
    const lastDevBetween = devBetween.length ? devBetween[devBetween.length - 1] : null;
    const longGapAfterDev = lastDevBetween != null && ((curr.ts || 0) - (lastDevBetween.ts || 0) > devSplitMs);

    if (dt > gapMs || hasSyncedBetween || longGapAfterDev) {
      groups.push(cur);
      cur = [curr];
    } else {
      cur.push(curr);
    }
  }
  groups.push(cur);

  const existingForThread = threadIssues.get(room.thread_key) || [];

  const episodes = groups.map((epMsgs, idx) => {
    const firstId = epMsgs[0].id;
    const lastId = epMsgs[epMsgs.length - 1].id;
    const nextGroupFirstId = idx + 1 < groups.length ? groups[idx + 1][0].id : Infinity;
    const nextSynced = synced.find((s) => s.msg.id > lastId);
    const upperBoundId = Math.min(nextGroupFirstId, nextSynced ? nextSynced.msg.id : Infinity);

    const fp = computeEpisodeFingerprint(room.thread_key, epMsgs);
    const fpMatch = syncedFingerprints.get(fp) || null;

    // Context DEV messages interleaved within or following this episode (before next episode or synced turn)
    const devContext = devMsgs.filter((d) => d.id > firstId && d.id < upperBoundId);

    // Prior context if this thread already has synced messages before firstId
    const priorContext = allMsgs
      .filter((m) => m.id < firstId)
      .slice(-3);

    let status;
    if (fpMatch) {
      status = "ALREADY_SYNCED_FP";
    } else if (existingForThread.length > 0) {
      status = "FOLLOWUP_ON_EXISTING";
    } else {
      status = "NEW_CANDIDATE";
    }

    return {
      thread_key: room.thread_key,
      status,
      fp,
      fp_match: fpMatch,
      existing_issues: existingForThread,
      msg_ids: epMsgs.map((m) => m.id),
      first_ts: epMsgs[0].ts,
      last_ts: epMsgs[epMsgs.length - 1].ts,
      attachment_count: epMsgs.filter((m) => m.has_attachment).length,
      illust_ids: [...new Set(epMsgs.map((m) => m.illust_id).filter((v) => v != null))],
      noise_hint: detectNoiseHint(epMsgs),
      messages: epMsgs,
      dev_context: devContext,
      prior_context: priorContext,
    };
  });

  return { synced, ignored, episodes };
}

export function scanPiiAndSecrets(title, body) {
  const combined = `${title || ""}\n${body || ""}`;
  const findings = [];

  if (/匿名_\d+/.test(combined)) {
    findings.push("Detected raw anonymous chat display name (`匿名_<uid>`), which leaks reporter Pixiv UID");
  }
  if (/(?<![0-9a-fA-F])[0-9a-f]{64}(?![0-9a-fA-F])/.test(combined)) {
    findings.push("Detected 64-char hex string (possible `client_id` or HMAC secret)");
  }
  if (/\b(gh[opsu]_[A-Za-z0-9_]{20,}|github_pat_[A-Za-z0-9_]{20,}|sk-[A-Za-z0-9]{20,})\b/.test(combined)) {
    findings.push("Detected credential / API token pattern");
  }
  if (/\bBearer\s+[A-Za-z0-9._~+/=-]{20,}/i.test(combined)) {
    findings.push("Detected Bearer authorization token");
  }
  if (/\b(?:PHPSESSID|FANBOXSESSID|refresh_token|access_token)\s*[:=]\s*["']?[^\s"'`]{8,}/i.test(combined)) {
    findings.push("Detected Pixiv/Fanbox session cookie or OAuth token");
  }
  if (/-----BEGIN [A-Z ]*PRIVATE KEY-----/.test(combined)) {
    findings.push("Detected PEM private key block");
  }
  if (/\b(?:room_id|peer_uid)\s*[:=]\s*\d{5,}\b/i.test(combined)) {
    findings.push("Detected raw `room_id` or `peer_uid` (must not be published to public GitHub)");
  }
  return findings;
}

export function injectCanonicalMarker(body, marker) {
  const cleaned = String(body || "")
    .replace(MARKER_RE, "")
    .replace(/\s+$/, "");
  return `${cleaned}\n\n${marker}\n`;
}

function formatCst(tsMs) {
  if (!tsMs) return "unknown";
  const d = new Date(tsMs);
  return new Intl.DateTimeFormat("sv-SE", {
    timeZone: "Asia/Shanghai",
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    hour12: false,
  }).format(d);
}

// ──────────────────────────── LOCAL IGNORE LEDGER ────────────────────

function getIgnoreLedgerPath() {
  const baseDir = process.env.CHAT_DOCTOR_STATE_DIR
    || path.join(os.homedir(), ".local", "state", "pixiv-shaft");
  return path.join(baseDir, "chat-doctor-ignored.json");
}

function loadIgnoreLedger() {
  const p = getIgnoreLedgerPath();
  if (!fs.existsSync(p)) return { version: 1, ignored: {} };
  try {
    const raw = JSON.parse(fs.readFileSync(p, "utf8"));
    if (raw && typeof raw === "object" && raw.ignored && typeof raw.ignored === "object") {
      return raw;
    }
  } catch {
    // Corrupted local ledger should not break read-only scans
  }
  return { version: 1, ignored: {} };
}

function saveIgnoreLedger(ledger) {
  const p = getIgnoreLedgerPath();
  fs.mkdirSync(path.dirname(p), { recursive: true });
  fs.writeFileSync(p, JSON.stringify(ledger, null, 2) + "\n", "utf8");
}

// ──────────────────────────── EXTERNAL I/O ───────────────────────────

function fetchDmsFromShaftV2({ sshHost, devUid, includeClientInfo, skipMsgIds = [] }) {
  if (!SSH_HOST_RE.test(sshHost)) {
    throw new Error(`Invalid SSH host: ${sshHost}`);
  }
  if (!Number.isInteger(devUid) || devUid <= 0) {
    throw new Error(`Invalid dev UID: ${devUid}`);
  }

  const skipRanges = compressMsgIdsToRanges(skipMsgIds);
  const sshArgs = [
    "-o", "BatchMode=yes",
    "-o", "ConnectTimeout=10",
    sshHost,
    "python3", "-", String(devUid), includeClientInfo ? "1" : "0",
  ];
  if (skipRanges && skipRanges.length <= 32768) {
    sshArgs.push(skipRanges);
  }

  let stdout;
  try {
    stdout = execFileSync(
      "ssh",
      sshArgs,
      {
        input: REMOTE_FETCH_PY,
        encoding: "utf8",
        maxBuffer: 25 * 1024 * 1024,
        stdio: ["pipe", "pipe", "pipe"],
      },
    );
  } catch (err) {
    const stderr = (err.stderr || "").toString().trim();
    throw new Error(`Failed to fetch DMs via ssh ${sshHost}: ${stderr || err.message}`);
  }

  try {
    return JSON.parse(stdout);
  } catch (err) {
    throw new Error(`Invalid JSON returned from ssh ${sshHost}: ${err.message}`);
  }
}

function runGhGraphql(query, variables) {
  const args = ["api", "graphql", "-f", `query=${query}`];
  for (const [k, v] of Object.entries(variables)) {
    if (v === undefined || v === null) continue;
    if (typeof v === "number") {
      args.push("-F", `${k}=${v}`);
    } else {
      args.push("-f", `${k}=${v}`);
    }
  }
  let stdout;
  try {
    stdout = execFileSync("gh", args, {
      encoding: "utf8",
      maxBuffer: 30 * 1024 * 1024,
      stdio: ["pipe", "pipe", "pipe"],
    });
  } catch (err) {
    const stderr = (err.stderr || "").toString().trim();
    throw new Error(`gh api graphql failed: ${stderr || err.message}`);
  }
  const parsed = JSON.parse(stdout);
  if (parsed.errors && parsed.errors.length) {
    throw new Error(`GitHub GraphQL error: ${parsed.errors.map((e) => e.message).join("; ")}`);
  }
  return parsed.data;
}

function normalizeGraphqlIssue(node) {
  return {
    number: node.number,
    title: node.title || "",
    state: node.state,
    url: node.url,
    createdAt: node.createdAt,
    updatedAt: node.updatedAt,
    author: node.author?.login || null,
    labels: (node.labels?.nodes || []).map((l) => l.name),
    body: node.body || "",
    comments: (node.comments?.nodes || []).map((c) => ({
      url: c.url,
      body: c.body || "",
      createdAt: c.createdAt,
      author: c.author?.login || null,
    })),
  };
}

function fetchGithubState(repo, recentLimit = DEFAULT_GH_LIMIT) {
  if (!REPO_RE.test(repo)) throw new Error(`Invalid repo format (expected owner/name): ${repo}`);
  const [owner, name] = repo.split("/");

  const issueFields = `
    number
    title
    state
    url
    createdAt
    updatedAt
    author { login }
    labels(first: 20) { nodes { name } }
    body
    comments(last: 100) {
      nodes {
        url
        body
        createdAt
        author { login }
      }
    }
  `;

  const byNumber = new Map();
  const validLabels = new Set();

  // 1. Labels + first page of openIssues + first page of recentIssues
  const initialQuery = `
    query($owner: String!, $name: String!, $recentFirst: Int!) {
      repository(owner: $owner, name: $name) {
        labels(first: 100) { nodes { name } }
        openIssues: issues(first: 100, states: [OPEN], orderBy: {field: UPDATED_AT, direction: DESC}) {
          pageInfo { hasNextPage endCursor }
          nodes { ${issueFields} }
        }
        recentIssues: issues(first: $recentFirst, orderBy: {field: UPDATED_AT, direction: DESC}) {
          pageInfo { hasNextPage endCursor }
          nodes { ${issueFields} }
        }
      }
    }
  `;

  const firstBatchSize = Math.min(100, Math.max(10, recentLimit));
  const data = runGhGraphql(initialQuery, { owner, name, recentFirst: firstBatchSize });
  const repoNode = data.repository;
  if (!repoNode) throw new Error(`Repository not found or inaccessible: ${repo}`);

  for (const l of repoNode.labels?.nodes || []) validLabels.add(l.name);
  for (const n of repoNode.openIssues?.nodes || []) byNumber.set(n.number, normalizeGraphqlIssue(n));
  for (const n of repoNode.recentIssues?.nodes || []) byNumber.set(n.number, normalizeGraphqlIssue(n));

  // 2. Paginate remaining open issues (if > 100, cap at 300)
  let openPage = repoNode.openIssues?.pageInfo;
  let openFetched = (repoNode.openIssues?.nodes || []).length;
  const openPageQuery = `
    query($owner: String!, $name: String!, $after: String!) {
      repository(owner: $owner, name: $name) {
        issues(first: 100, after: $after, states: [OPEN], orderBy: {field: UPDATED_AT, direction: DESC}) {
          pageInfo { hasNextPage endCursor }
          nodes { ${issueFields} }
        }
      }
    }
  `;
  while (openPage?.hasNextPage && openPage.endCursor && openFetched < 300) {
    const next = runGhGraphql(openPageQuery, { owner, name, after: openPage.endCursor });
    const nodes = next.repository?.issues?.nodes || [];
    for (const n of nodes) byNumber.set(n.number, normalizeGraphqlIssue(n));
    openFetched += nodes.length;
    openPage = next.repository?.issues?.pageInfo;
    if (nodes.length === 0) break;
  }

  // 3. Paginate recentIssues up to recentLimit
  let recentPage = repoNode.recentIssues?.pageInfo;
  let recentFetched = (repoNode.recentIssues?.nodes || []).length;
  const recentPageQuery = `
    query($owner: String!, $name: String!, $first: Int!, $after: String!) {
      repository(owner: $owner, name: $name) {
        issues(first: $first, after: $after, orderBy: {field: UPDATED_AT, direction: DESC}) {
          pageInfo { hasNextPage endCursor }
          nodes { ${issueFields} }
        }
      }
    }
  `;
  while (recentPage?.hasNextPage && recentPage.endCursor && recentFetched < recentLimit) {
    const take = Math.min(100, recentLimit - recentFetched);
    const next = runGhGraphql(recentPageQuery, { owner, name, first: take, after: recentPage.endCursor });
    const nodes = next.repository?.issues?.nodes || [];
    for (const n of nodes) byNumber.set(n.number, normalizeGraphqlIssue(n));
    recentFetched += nodes.length;
    recentPage = next.repository?.issues?.pageInfo;
    if (nodes.length === 0) break;
  }

  // 4. Belt-and-suspenders historical search for older closed chat-doctor issues
  try {
    const searchQuery = `
      query($q: String!) {
        search(query: $q, type: ISSUE, first: 100) {
          nodes {
            ... on Issue { ${issueFields} }
          }
        }
      }
    `;
    const sdata = runGhGraphql(searchQuery, {
      q: `repo:${owner}/${name} is:issue "chat-doctor:v1"`,
    });
    for (const n of sdata.search?.nodes || []) {
      if (n && typeof n.number === "number" && !byNumber.has(n.number)) {
        byNumber.set(n.number, normalizeGraphqlIssue(n));
      }
    }
  } catch {
    // Live openIssues + recentIssues already succeeded; ignore transient search errors.
  }

  const issues = [...byNumber.values()].sort(
    (a, b) => (Date.parse(b.updatedAt || "") || 0) - (Date.parse(a.updatedAt || "") || 0),
  );
  const markerIndex = buildMarkerIndex(issues);

  return {
    repo,
    validLabels,
    issues,
    openIssues: issues.filter((i) => i.state === "OPEN"),
    ...markerIndex,
  };
}

// ──────────────────────────── COMMANDS ───────────────────────────────

function cmdScan(args) {
  const sshHost = String(args["ssh-host"] || DEFAULT_SSH_HOST);
  const devUid = parsePositiveIntOption(args["dev-uid"], DEFAULT_DEV_UID, "dev-uid");
  const repo = String(args.repo || DEFAULT_REPO);
  const gapHours = parsePositiveNumberOption(args["gap-hours"], DEFAULT_GAP_HOURS, "gap-hours");
  const ghLimit = parsePositiveIntOption(args["gh-limit"], DEFAULT_GH_LIMIT, "gh-limit");
  const sinceDays = args["since-days"] !== undefined
    ? parsePositiveNumberOption(args["since-days"], null, "since-days")
    : null;
  const includeSynced = Boolean(args["include-synced"]);
  const includeIgnored = Boolean(args["include-ignored"]);
  const includeDevOnly = Boolean(args["include-dev-only"]);
  const includeClientInfo = !args["no-client-info"];
  const asJson = Boolean(args.json);

  // Fetch GitHub markers + local ignore ledger first so remote shaft-v2 fetch
  // can skip shaft-events.db telemetry queries for rooms that have no unhandled messages.
  const ghState = fetchGithubState(repo, ghLimit);
  const ledger = loadIgnoreLedger();
  const ignoredMsgIds = new Set(Object.keys(ledger.ignored || {}).map(Number).filter(Number.isInteger));
  const skipMsgIdsForClientInfo = includeIgnored
    ? [...ghState.syncedMsgIds.keys()]
    : [...ghState.syncedMsgIds.keys(), ...ignoredMsgIds];

  const dmData = fetchDmsFromShaftV2({
    sshHost,
    devUid,
    includeClientInfo,
    skipMsgIds: skipMsgIdsForClientInfo,
  });

  const cutoffMs = sinceDays !== null ? Date.now() - sinceDays * 86_400_000 : null;

  const summary = {
    total_dm_rooms: dmData.rooms.length,
    inbound_rooms: 0,
    dev_only_rooms: 0,
    empty_rooms: 0,
    pending_episodes: 0,
    followup_episodes: 0,
    outside_window_episodes: 0,
    already_synced_rooms: 0,
    ignored_only_rooms: 0,
    open_github_issues: ghState.openIssues.length,
    scanned_github_issues: ghState.issues.length,
    synced_markers_on_github: ghState.syncedMsgIds.size,
  };

  const candidates = [];
  const syncedRooms = [];
  const skippedRooms = [];

  for (const room of dmData.rooms) {
    if (room.room_kind === "empty") {
      summary.empty_rooms++;
      continue;
    }
    if (room.room_kind === "dev_only") {
      summary.dev_only_rooms++;
      if (includeDevOnly) {
        skippedRooms.push({
          reason: "dev_only",
          thread_key: room.thread_key,
          peer_uid: room.peer_uid,
          peer_display_name: room.peer_display_name,
          msg_count: room.messages.length,
        });
      }
      continue;
    }
    summary.inbound_rooms++;

    const split = splitRoomIntoEpisodes(room, {
      syncedMsgIds: ghState.syncedMsgIds,
      syncedFingerprints: ghState.syncedFingerprints,
      threadIssues: ghState.threadIssues,
      ignoredMsgIds: includeIgnored ? new Set() : ignoredMsgIds,
      gapHours,
    });

    const fpSyncedEpisodes = split.episodes.filter((ep) => ep.status === "ALREADY_SYNCED_FP");
    const unsyncedEpisodes = split.episodes.filter((ep) => ep.status !== "ALREADY_SYNCED_FP");
    const activeEpisodes = unsyncedEpisodes.filter((ep) => {
      if (cutoffMs !== null && (ep.last_ts || 0) < cutoffMs) {
        summary.outside_window_episodes++;
        return false;
      }
      return true;
    });

    if (activeEpisodes.length === 0) {
      if (unsyncedEpisodes.length > 0) {
        skippedRooms.push({
          reason: "outside_since_days_window",
          thread_key: room.thread_key,
          peer_uid: room.peer_uid,
          episode_count: unsyncedEpisodes.length,
        });
      } else if (split.synced.length > 0 || fpSyncedEpisodes.length > 0) {
        summary.already_synced_rooms++;
        const linked = new Map();
        for (const s of split.synced) linked.set(s.match.issueNumber, s.match);
        for (const e of fpSyncedEpisodes) {
          if (e.fp_match) linked.set(e.fp_match.issueNumber, e.fp_match);
        }
        const fpMsgCount = fpSyncedEpisodes.reduce((acc, e) => acc + e.msg_ids.length, 0);
        syncedRooms.push({
          thread_key: room.thread_key,
          peer_uid: room.peer_uid,
          synced_msg_count: split.synced.length + fpMsgCount,
          linked_issues: [...linked.values()],
        });
      } else if (split.ignored.length > 0) {
        summary.ignored_only_rooms++;
        skippedRooms.push({
          reason: "ignored_locally",
          thread_key: room.thread_key,
          peer_uid: room.peer_uid,
          ignored_msg_ids: split.ignored.map((m) => m.id),
        });
      }
      continue;
    }

    for (const ep of activeEpisodes) {
      const combinedText = ep.messages.map((m) => m.text).join("\n");
      const similar = findSimilarIssues(combinedText, ghState.issues, 3);
      if (ep.status === "FOLLOWUP_ON_EXISTING") summary.followup_episodes++;
      else summary.pending_episodes++;

      candidates.push({
        thread_key: room.thread_key,
        peer_uid: room.peer_uid,
        peer_display_name: room.peer_display_name,
        client_info: room.client_info,
        status: ep.status,
        fp: ep.fp,
        msg_ids: ep.msg_ids,
        first_ts: ep.first_ts,
        last_ts: ep.last_ts,
        attachment_count: ep.attachment_count,
        illust_ids: ep.illust_ids,
        noise_hint: ep.noise_hint,
        existing_issues: ep.existing_issues,
        similar_github_issues: similar,
        messages: ep.messages,
        dev_context: ep.dev_context,
        prior_context: ep.prior_context,
      });
    }
  }

  // Sort candidates newest-first
  candidates.sort((a, b) => (b.last_ts || 0) - (a.last_ts || 0));

  const payload = {
    fetched_at: dmData.fetched_at,
    ssh_host: sshHost,
    dev_uid: devUid,
    dev_display_name: dmData.dev_display_name,
    repo,
    valid_labels: [...ghState.validLabels],
    summary,
    candidates,
    open_github_issues: ghState.openIssues.map((i) => ({
      number: i.number,
      title: i.title,
      labels: i.labels,
      url: i.url,
      updatedAt: i.updatedAt,
    })),
    ...(includeSynced ? { synced_rooms: syncedRooms } : {}),
    ...(skippedRooms.length ? { skipped_rooms: skippedRooms } : {}),
  };

  if (asJson) {
    console.log(JSON.stringify(payload, null, 2));
    return;
  }

  const devName = dmData.dev_display_name && !dmData.dev_display_name.startsWith("匿名_")
    ? dmData.dev_display_name
    : (devUid === DEFAULT_DEV_UID ? "meppoi" : dmData.dev_display_name || "unknown");
  console.log(`chat-doctor scan @ ${formatCst(dmData.fetched_at)} (Asia/Shanghai)`);
  console.log(`Source : ssh ${sshHost} | dev_uid=${devUid} (${devName})`);
  console.log(`Target : ${repo} | labels=[${[...ghState.validLabels].join(", ")}]`);
  const extraSummary = [];
  if (summary.ignored_only_rooms > 0) extraSummary.push(`ignored_rooms=${summary.ignored_only_rooms}`);
  if (summary.outside_window_episodes > 0) extraSummary.push(`outside_window=${summary.outside_window_episodes}`);
  const extraSummaryStr = extraSummary.length ? ` | ${extraSummary.join(" | ")}` : "";
  console.log(
    `Summary: dm_rooms=${summary.total_dm_rooms} (inbound=${summary.inbound_rooms}, dev_only=${summary.dev_only_rooms}, empty=${summary.empty_rooms}) | `
    + `candidates=${summary.pending_episodes} new + ${summary.followup_episodes} followup | `
    + `already_synced_rooms=${summary.already_synced_rooms}${extraSummaryStr} | gh_scanned=${summary.scanned_github_issues} (open=${summary.open_github_issues})`,
  );

  if (ghState.openIssues.length > 0) {
    console.log("\n── Current OPEN GitHub Issues (for semantic dedup) ──");
    for (const i of ghState.openIssues) {
      const lbl = i.labels.length ? ` [${i.labels.join(",")}]` : "";
      console.log(`  #${i.number}${lbl} ${i.title}`);
    }
  }

  if (candidates.length === 0) {
    console.log("\n✓ No unsynced inbound feedback episodes found.");
  } else {
    console.log(`\n── Pending Feedback Episodes (${candidates.length}) ──`);
    candidates.forEach((c, idx) => {
      const ci = c.client_info
        ? `${c.client_info.platform || "?"} / Shaft ${c.client_info.app_version || "?"}`
        : "unknown";
      const flags = [];
      if (c.attachment_count > 0) flags.push(`attachments=${c.attachment_count}`);
      if (c.illust_ids.length > 0) flags.push(`illusts=${c.illust_ids.join(",")}`);
      if (c.noise_hint) flags.push(`noise_hint=${c.noise_hint}`);
      const flagStr = flags.length ? ` | ${flags.join(" | ")}` : "";

      console.log(`\n[${idx + 1}] ${c.status} | thread=${c.thread_key} | msgs=${c.msg_ids.join(",")} | fp=${c.fp}`);
      console.log(`    Window  : ${formatCst(c.first_ts)} ~ ${formatCst(c.last_ts)} | Client: ${ci}${flagStr}`);
      console.log(`    LocalRef: peer_uid=${c.peer_uid} (DO NOT publish peer_uid / 匿名_<uid> to GitHub)`);

      if (c.existing_issues.length > 0) {
        console.log("    Existing issues on THIS DM thread:");
        for (const ex of c.existing_issues) {
          console.log(`      -> #${ex.issueNumber} (${ex.issueState}) ${ex.issueTitle} | ${ex.issueUrl}`);
        }
      }
      if (c.similar_github_issues.length > 0) {
        console.log("    Possible semantic duplicates on GitHub:");
        for (const sim of c.similar_github_issues) {
          console.log(`      ~> #${sim.number} (${sim.state}, score=${sim.score}, hits=${sim.matched.join("/")}) ${sim.title}`);
        }
      }

      if (c.status === "FOLLOWUP_ON_EXISTING" && c.prior_context.length > 0) {
        console.log("    Prior context (before these new messages):");
        for (const p of c.prior_context) {
          const role = p.is_dev ? "DEV" : "USR";
          console.log(`      #${p.id} [${formatCst(p.ts)}] ${role}: ${JSON.stringify(p.text)}`);
        }
      }
      console.log("    Messages:");
      for (const m of c.messages) {
        const extra = [];
        if (m.has_attachment) extra.push(`[IMG ref=${m.client_msg_id || "none"}]`);
        if (m.sticker_id) extra.push(`[STICKER:${m.sticker_id}]`);
        if (m.illust_id) extra.push(`[ILLUST:${m.illust_id}]`);
        if (m.reply_text) extra.push(`[REPLY:"${m.reply_text.slice(0, 30)}"]`);
        const suffix = extra.length ? ` ${extra.join(" ")}` : "";
        console.log(`      #${m.id} [${formatCst(m.ts)}] USR: ${JSON.stringify(m.text)}${suffix}`);
      }
      if (c.dev_context.length > 0) {
        console.log("    Developer replies in/after episode:");
        for (const d of c.dev_context) {
          console.log(`      #${d.id} [${formatCst(d.ts)}] DEV: ${JSON.stringify(d.text)}`);
        }
      }
    });
  }

  if (includeSynced && syncedRooms.length > 0) {
    console.log(`\n── Already Synced Rooms (${syncedRooms.length}) ──`);
    for (const sr of syncedRooms) {
      const links = sr.linked_issues.map((l) => `#${l.issueNumber}(${l.issueState})`).join(", ");
      console.log(`  thread=${sr.thread_key} | synced_msgs=${sr.synced_msg_count} -> ${links}`);
    }
  }
}

function cmdCheckDedup(args) {
  const repo = String(args.repo || DEFAULT_REPO);
  const ghLimit = parsePositiveIntOption(args["gh-limit"], DEFAULT_GH_LIMIT, "gh-limit");
  const msgIds = args.msgs ? parseMsgIds(args.msgs) : [];
  const fp = args.fp ? String(args.fp).trim() : null;
  const thread = args.thread ? String(args.thread).trim() : null;
  const asJson = Boolean(args.json);

  if (msgIds.length === 0 && !fp && !thread) {
    throw new Error("check-dedup requires at least one of --msgs, --fp, or --thread");
  }
  if (fp && !HEX12_RE.test(fp)) throw new Error(`Invalid --fp (expected 12 lowercase hex): ${fp}`);
  if (thread && !HEX12_RE.test(thread)) throw new Error(`Invalid --thread (expected 12 lowercase hex): ${thread}`);

  const ghState = fetchGithubState(repo, ghLimit);
  const duplicateMsgs = [];
  for (const id of msgIds) {
    if (ghState.syncedMsgIds.has(id)) {
      duplicateMsgs.push({ msg_id: id, ...ghState.syncedMsgIds.get(id) });
    }
  }
  const fpMatch = fp ? (ghState.syncedFingerprints.get(fp) || null) : null;
  const threadMatches = thread ? (ghState.threadIssues.get(thread) || []) : [];

  const blocked = duplicateMsgs.length > 0 || fpMatch !== null;
  const result = {
    repo,
    blocked,
    duplicate_msgs: duplicateMsgs,
    fp_match: fpMatch,
    thread_issues: threadMatches,
  };

  if (asJson) {
    console.log(JSON.stringify(result, null, 2));
  } else if (blocked) {
    console.log("DUPLICATE DETECTED:");
    for (const d of duplicateMsgs) {
      console.log(`  msg #${d.msg_id} already linked to #${d.issueNumber} (${d.issueState}) ${d.sourceUrl}`);
    }
    if (fpMatch) {
      console.log(`  fp=${fp} already linked to #${fpMatch.issueNumber} (${fpMatch.issueState}) ${fpMatch.sourceUrl}`);
    }
  } else {
    console.log("OK: No exact duplicate marker found on GitHub.");
    if (threadMatches.length > 0) {
      console.log("Note: Existing issues found on this DM thread:");
      for (const t of threadMatches) {
        console.log(`  #${t.issueNumber} (${t.issueState}) ${t.issueTitle} | ${t.issueUrl}`);
      }
    }
  }

  if (blocked) process.exit(2);
}

function readBodyInput(args) {
  if (args["body-file"]) {
    const filePath = String(args["body-file"]);
    if (!fs.existsSync(filePath)) throw new Error(`Body file not found: ${filePath}`);
    return fs.readFileSync(filePath, "utf8");
  }
  if (typeof args.body === "string") {
    return args.body;
  }
  throw new Error("Provide either --body-file <path> or --body <text>");
}

function runPrePublishChecks({ ghState, msgIds, thread, fp, title, body, labels, isCreate, allowSimilarTitle }) {
  // 1. Exact message ID dedup lock
  const dupMsgs = [];
  for (const id of msgIds) {
    if (ghState.syncedMsgIds.has(id)) {
      dupMsgs.push({ id, match: ghState.syncedMsgIds.get(id) });
    }
  }
  if (dupMsgs.length > 0) {
    const details = dupMsgs
      .map((d) => `msg #${d.id} -> #${d.match.issueNumber} (${d.match.sourceUrl})`)
      .join("; ");
    return { ok: false, exitCode: 2, reason: `DUPLICATE BLOCKED: message ID(s) already synced on GitHub: ${details}` };
  }

  // 2. Content fingerprint dedup lock
  if (ghState.syncedFingerprints.has(fp)) {
    const m = ghState.syncedFingerprints.get(fp);
    return {
      ok: false,
      exitCode: 2,
      reason: `DUPLICATE BLOCKED: fingerprint fp=${fp} already synced in #${m.issueNumber} (${m.sourceUrl})`,
    };
  }

  // 3. Exact normalized title duplicate guard against OPEN issues
  if (isCreate && !allowSimilarTitle) {
    const normNew = normalizeTitle(title);
    if (normNew.length >= 4) {
      const sameTitle = ghState.openIssues.find((i) => normalizeTitle(i.title) === normNew);
      if (sameTitle) {
        return {
          ok: false,
          exitCode: 2,
          reason: `DUPLICATE BLOCKED: an OPEN issue already has an identical normalized title: #${sameTitle.number} "${sameTitle.title}" (${sameTitle.url}). Pass --allow-similar-title only if truly distinct.`,
        };
      }
    }
  }

  // 4. Label validation against live repo labels
  if (isCreate && labels.length > 0) {
    const invalid = labels.filter((l) => !ghState.validLabels.has(l));
    if (invalid.length > 0) {
      return {
        ok: false,
        exitCode: 1,
        reason: `Invalid label(s): [${invalid.join(", ")}]. Valid repo labels: [${[...ghState.validLabels].join(", ")}]`,
      };
    }
  }

  // 5. PII & secret leak guard
  const piiFindings = scanPiiAndSecrets(title, body);
  if (piiFindings.length > 0) {
    return {
      ok: false,
      exitCode: 3,
      reason: `PRIVACY/SECRET GUARD BLOCKED:\n  - ${piiFindings.join("\n  - ")}`,
    };
  }

  return { ok: true };
}

function cmdCreateIssue(args) {
  const repo = String(args.repo || DEFAULT_REPO);
  const ghLimit = parsePositiveIntOption(args["gh-limit"], DEFAULT_GH_LIMIT, "gh-limit");
  const title = typeof args.title === "string" ? args.title.trim() : "";
  const thread = typeof args.thread === "string" ? args.thread.trim() : "";
  const labels = args.label || [];
  const dryRun = Boolean(args["dry-run"]);
  const allowSimilarTitle = Boolean(args["allow-similar-title"]);

  if (!title) throw new Error("create-issue requires --title <string>");
  if (!HEX12_RE.test(thread)) throw new Error("create-issue requires --thread <12-char lowercase hex from scan>");
  if (!args.msgs) throw new Error("create-issue requires --msgs <id1,id2,...>");

  const msgIds = parseMsgIds(args.msgs);
  const fp = typeof args.fp === "string" && args.fp.trim()
    ? args.fp.trim()
    : computeFallbackFingerprint(thread, msgIds);
  if (!HEX12_RE.test(fp)) throw new Error(`Invalid --fp (expected 12 lowercase hex): ${fp}`);

  const rawBody = readBodyInput(args);
  if (!rawBody.trim()) throw new Error("Issue body cannot be empty");

  const marker = formatMarker({ thread, msgIds, fp });
  const finalBody = injectCanonicalMarker(rawBody, marker);

  const ghState = fetchGithubState(repo, ghLimit);
  const check = runPrePublishChecks({
    ghState,
    msgIds,
    thread,
    fp,
    title,
    body: finalBody,
    labels,
    isCreate: true,
    allowSimilarTitle,
  });
  if (!check.ok) {
    console.error(check.reason);
    process.exit(check.exitCode);
  }

  if (dryRun) {
    console.log("DRY-RUN PASS (live dedup lock + label check + privacy guard all passed)");
    console.log(`Repo   : ${repo}`);
    console.log(`Title  : ${title}`);
    console.log(`Labels : ${labels.length ? labels.join(", ") : "(none)"}`);
    console.log(`Marker : ${marker}`);
    console.log("\n── Rendered Body ──");
    console.log(finalBody);
    return;
  }

  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "chat-doctor-"));
  const bodyPath = path.join(tmpDir, "issue-body.md");
  try {
    fs.writeFileSync(bodyPath, finalBody, "utf8");
    const ghArgs = [
      "issue", "create",
      `--repo=${repo}`,
      `--title=${title}`,
      `--body-file=${bodyPath}`,
    ];
    for (const l of labels) ghArgs.push(`--label=${l}`);
    const createdUrl = execFileSync("gh", ghArgs, {
      encoding: "utf8",
      stdio: ["pipe", "pipe", "pipe"],
    }).trim();
    console.log(createdUrl);
  } catch (err) {
    const stderr = (err.stderr || "").toString().trim();
    throw new Error(`gh issue create failed: ${stderr || err.message}`);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
}

function cmdCommentIssue(args) {
  const repo = String(args.repo || DEFAULT_REPO);
  const ghLimit = parsePositiveIntOption(args["gh-limit"], DEFAULT_GH_LIMIT, "gh-limit");
  const issueNum = Number(args.issue);
  const thread = typeof args.thread === "string" ? args.thread.trim() : "";
  const dryRun = Boolean(args["dry-run"]);

  if (!Number.isInteger(issueNum) || issueNum <= 0) {
    throw new Error("comment-issue requires --issue <positive integer>");
  }
  if (!HEX12_RE.test(thread)) throw new Error("comment-issue requires --thread <12-char lowercase hex from scan>");
  if (!args.msgs) throw new Error("comment-issue requires --msgs <id1,id2,...>");

  const msgIds = parseMsgIds(args.msgs);
  const fp = typeof args.fp === "string" && args.fp.trim()
    ? args.fp.trim()
    : computeFallbackFingerprint(thread, msgIds);
  if (!HEX12_RE.test(fp)) throw new Error(`Invalid --fp (expected 12 lowercase hex): ${fp}`);

  const rawBody = readBodyInput(args);
  if (!rawBody.trim()) throw new Error("Comment body cannot be empty");

  const marker = formatMarker({ thread, msgIds, fp });
  const finalBody = injectCanonicalMarker(rawBody, marker);

  let ghState = fetchGithubState(repo, ghLimit);
  // Verify target issue exists and ensure ALL of its own body/comments markers are indexed
  // (covers older closed issues outside recentIssues AND threads with >=100 comments).
  let targetIssue = ghState.issues.find((i) => i.number === issueNum);
  const needsFullTargetFetch = !targetIssue || (targetIssue.comments || []).length >= 100;
  if (needsFullTargetFetch) {
    try {
      const viewed = JSON.parse(execFileSync(
        "gh",
        ["issue", "view", String(issueNum), `--repo=${repo}`, "--json", "number,title,state,url,body,comments"],
        { encoding: "utf8", stdio: ["pipe", "pipe", "pipe"], maxBuffer: 20 * 1024 * 1024 },
      ));
      const fullTarget = {
        number: viewed.number,
        title: viewed.title || "",
        state: viewed.state,
        url: viewed.url,
        body: viewed.body || "",
        comments: (viewed.comments || []).map((c) => ({
          url: c.url || viewed.url,
          body: c.body || "",
          createdAt: c.createdAt,
          author: c.author?.login || null,
        })),
      };
      targetIssue = fullTarget;
      const mergedIssues = [
        ...ghState.issues.filter((i) => i.number !== issueNum),
        fullTarget,
      ];
      ghState = {
        ...ghState,
        issues: mergedIssues,
        ...buildMarkerIndex(mergedIssues),
      };
    } catch (err) {
      const stderr = (err.stderr || "").toString().trim();
      if (!targetIssue) {
        throw new Error(`Target issue #${issueNum} not found in ${repo}: ${stderr || err.message}`);
      }
      throw new Error(`Failed to fetch complete comments for #${issueNum} before dedup check: ${stderr || err.message}`);
    }
  }

  const check = runPrePublishChecks({
    ghState,
    msgIds,
    thread,
    fp,
    title: "",
    body: finalBody,
    labels: [],
    isCreate: false,
    allowSimilarTitle: true,
  });
  if (!check.ok) {
    console.error(check.reason);
    process.exit(check.exitCode);
  }

  if (dryRun) {
    console.log("DRY-RUN PASS (live dedup lock + target issue check + privacy guard all passed)");
    console.log(`Repo   : ${repo}`);
    console.log(`Target : #${targetIssue.number} (${targetIssue.state}) ${targetIssue.title} | ${targetIssue.url}`);
    console.log(`Marker : ${marker}`);
    console.log("\n── Rendered Comment ──");
    console.log(finalBody);
    return;
  }

  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "chat-doctor-"));
  const bodyPath = path.join(tmpDir, "comment-body.md");
  try {
    fs.writeFileSync(bodyPath, finalBody, "utf8");
    const commentUrl = execFileSync(
      "gh",
      ["issue", "comment", String(issueNum), `--repo=${repo}`, `--body-file=${bodyPath}`],
      { encoding: "utf8", stdio: ["pipe", "pipe", "pipe"] },
    ).trim();
    console.log(commentUrl);
  } catch (err) {
    const stderr = (err.stderr || "").toString().trim();
    throw new Error(`gh issue comment failed: ${stderr || err.message}`);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
}

function cmdIgnore(args) {
  if (!args.msgs) throw new Error("ignore requires --msgs <id1,id2,...>");
  const msgIds = parseMsgIds(args.msgs);
  const reason = typeof args.reason === "string" && args.reason.trim()
    ? args.reason.trim()
    : "non-feedback noise";
  const thread = typeof args.thread === "string" ? args.thread.trim() : null;
  if (thread && !HEX12_RE.test(thread)) {
    throw new Error(`Invalid --thread (expected 12 lowercase hex): ${thread}`);
  }

  const ledger = loadIgnoreLedger();
  const now = new Date().toISOString();
  for (const id of msgIds) {
    ledger.ignored[String(id)] = { reason, thread, ignored_at: now };
  }
  saveIgnoreLedger(ledger);
  console.log(`Ignored ${msgIds.length} message(s) [${msgIds.join(",")}] in ${getIgnoreLedgerPath()}`);
}

function cmdUnignore(args) {
  if (!args.msgs) throw new Error("unignore requires --msgs <id1,id2,...>");
  const msgIds = parseMsgIds(args.msgs);
  const ledger = loadIgnoreLedger();
  let removed = 0;
  for (const id of msgIds) {
    if (Object.hasOwn(ledger.ignored, String(id))) {
      delete ledger.ignored[String(id)];
      removed++;
    }
  }
  saveIgnoreLedger(ledger);
  console.log(`Removed ${removed} message(s) from ${getIgnoreLedgerPath()}`);
}

function printHelp() {
  console.log(`chat_doctor.mjs — Pixiv-Shaft developer DM feedback -> GitHub issue bridge

Usage:
  node .agents/skills/chat-doctor/scripts/chat_doctor.mjs <command> [options]

Commands:
  scan           Fetch inbound DMs to meppoi from shaft-v2 and reconcile with GitHub issues
                 Options: --ssh-host <host> --dev-uid <uid> --repo <owner/name>
                          --since-days <n> --gap-hours <n> --gh-limit <n>
                          --include-synced --include-ignored --include-dev-only
                          --no-client-info --json

  check-dedup    Check live GitHub markers for duplicates
                 Options: --msgs <ids> [--fp <12hex>] [--thread <12hex>] [--repo <owner/name>] [--json]

  create-issue   Create a GitHub issue with live dedup lock, label check, PII guard & marker
                 Options: --title <title> (--body-file <path> | --body <text>)
                          --thread <12hex> --msgs <ids> [--fp <12hex>]
                          [--label <name>]... [--dry-run] [--allow-similar-title] [--repo <owner/name>]

  comment-issue  Append a guarded comment with marker to an existing GitHub issue
                 Options: --issue <number> (--body-file <path> | --body <text>)
                          --thread <12hex> --msgs <ids> [--fp <12hex>]
                          [--dry-run] [--repo <owner/name>]

  ignore         Mark pure non-feedback noise message IDs in local ignore ledger
                 Options: --msgs <ids> [--reason <text>] [--thread <12hex>]

  unignore       Remove message IDs from local ignore ledger
                 Options: --msgs <ids>
`);
}

function main() {
  const args = parseArgs(process.argv.slice(2));
  const cmd = args._[0] || "scan";
  if (args.help || args.h || cmd === "help") {
    printHelp();
    return;
  }
  switch (cmd) {
    case "scan":
      cmdScan(args);
      break;
    case "check-dedup":
      cmdCheckDedup(args);
      break;
    case "create-issue":
      cmdCreateIssue(args);
      break;
    case "comment-issue":
      cmdCommentIssue(args);
      break;
    case "ignore":
      cmdIgnore(args);
      break;
    case "unignore":
      cmdUnignore(args);
      break;
    default:
      throw new Error(`Unknown command: ${cmd}. Run with --help for usage.`);
  }
}

function isExecutedDirectly() {
  if (!process.argv[1]) return false;
  try {
    return fs.realpathSync(process.argv[1]) === fs.realpathSync(fileURLToPath(import.meta.url));
  } catch {
    return false;
  }
}

if (isExecutedDirectly()) {
  try {
    main();
  } catch (err) {
    console.error(`Error: ${err.message}`);
    process.exit(1);
  }
}
