#!/usr/bin/env node
/**
 * Zero-dependency Firebase Crashlytics fetcher for Pixiv-Shaft.
 *
 * Uses Node.js built-in crypto + fetch with a Google Service Account JSON to
 * query the Firebase Crashlytics v1alpha REST API for the latest release
 * version (auto-detected from app/build.gradle by default).
 *
 * Usage:
 *   node .agents/skills/crashdoctor/scripts/fetch_crashlytics.mjs versions [--filter 4.9.11]
 *   node .agents/skills/crashdoctor/scripts/fetch_crashlytics.mjs issues [--version "4.9.11 (43800)"] [--type ALL|FATAL|ANR|NON_FATAL]
 *   node .agents/skills/crashdoctor/scripts/fetch_crashlytics.mjs report [--version "4.9.11 (43800)"] [--events 2] [--type ALL]
 *
 * Options:
 *   --key <path>       Path to Firebase service account JSON (overrides $CRASHDOCTOR_SA_KEY and $HOME/keys/pixiv-shaft/*.json)
 *   --package <pkg>    Android package name in app/src/release/google-services.json (default: ceui.pixiv.pshaft)
 *   --version <ver>    Target version displayName e.g. "4.9.11 (43800)" (default: auto-detected from app/build.gradle)
 *   --type <type>      Issue errorType filter: ALL | FATAL | ANR | NON_FATAL (default: ALL)
 *   --events <n>       Sample events to fetch per issue in report mode (default: 2, max: 5)
 *   --filter <prefix>  Version prefix filter for `versions` command
 *   --json             Output structured JSON instead of human-readable text
 */

import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

const DEFAULT_PACKAGE = "ceui.pixiv.pshaft";
const CRASHLYTICS_API = "https://firebasecrashlytics.googleapis.com/v1alpha";

function parseArgs(argv) {
  const args = { _: [] };
  for (let i = 0; i < argv.length; i++) {
    const token = argv[i];
    if (token.startsWith("--")) {
      const key = token.slice(2);
      const next = argv[i + 1];
      if (next === undefined || next.startsWith("--")) {
        args[key] = true;
      } else {
        args[key] = next;
        i++;
      }
    } else {
      args._.push(token);
    }
  }
  return args;
}

function findRepoRoot(startDir = process.cwd()) {
  let dir = path.resolve(startDir);
  while (true) {
    if (
      fs.existsSync(path.join(dir, "app/build.gradle")) &&
      fs.existsSync(path.join(dir, "app/src/release/google-services.json"))
    ) {
      return dir;
    }
    const parent = path.dirname(dir);
    if (parent === dir) {
      throw new Error(
        "Cannot locate Pixiv-Shaft repo root (expected app/build.gradle and app/src/release/google-services.json)."
      );
    }
    dir = parent;
  }
}

function readLatestVersionFromGradle(repoRoot) {
  const gradlePath = path.join(repoRoot, "app/build.gradle");
  const content = fs.readFileSync(gradlePath, "utf8");
  const codeMatch = content.match(/\bversionCode\s+(\d+)/);
  const nameMatch = content.match(/\bversionName\s+["']([^"']+)["']/);
  if (!codeMatch || !nameMatch) {
    throw new Error(`Failed to parse versionCode/versionName from ${gradlePath}`);
  }
  const versionName = nameMatch[1];
  const versionCode = codeMatch[1];
  return {
    versionName,
    versionCode,
    displayName: `${versionName} (${versionCode})`,
  };
}

function readFirebaseConfig(repoRoot, packageName) {
  const gsPath = path.join(repoRoot, "app/src/release/google-services.json");
  const gs = JSON.parse(fs.readFileSync(gsPath, "utf8"));
  const projectId = gs?.project_info?.project_id;
  const projectNumber = gs?.project_info?.project_number;
  const clients = gs?.client || [];
  const client = clients.find(
    (c) => c?.client_info?.android_client_info?.package_name === packageName
  );
  const appId = client?.client_info?.mobilesdk_app_id;
  if (!projectId || !projectNumber || !appId) {
    throw new Error(
      `Package "${packageName}" not found in ${gsPath}. Available: ${clients
        .map((c) => c?.client_info?.android_client_info?.package_name)
        .filter(Boolean)
        .join(", ")}`
    );
  }
  return { projectId, projectNumber, appId, packageName };
}

function resolveServiceAccountKey(explicitPath, projectId) {
  if (explicitPath) {
    if (!fs.existsSync(explicitPath)) {
      throw new Error(`Service account key not found: ${explicitPath}`);
    }
    return explicitPath;
  }
  if (process.env.CRASHDOCTOR_SA_KEY) {
    if (!fs.existsSync(process.env.CRASHDOCTOR_SA_KEY)) {
      throw new Error(`$CRASHDOCTOR_SA_KEY not found: ${process.env.CRASHDOCTOR_SA_KEY}`);
    }
    return process.env.CRASHDOCTOR_SA_KEY;
  }

  const keysDir = path.join(os.homedir(), "keys", projectId);
  if (!fs.existsSync(keysDir)) {
    throw new Error(
      `No service account key specified and default directory does not exist: ${keysDir}. Pass --key <path> or set CRASHDOCTOR_SA_KEY.`
    );
  }

  const candidates = [];
  for (const entry of fs.readdirSync(keysDir)) {
    if (!entry.endsWith(".json")) continue;
    const fullPath = path.join(keysDir, entry);
    try {
      const data = JSON.parse(fs.readFileSync(fullPath, "utf8"));
      if (data.type === "service_account" && data.project_id === projectId && data.private_key) {
        const email = String(data.client_email || "");
        const score = email.startsWith("firebase@")
          ? 2
          : email.includes("firebase") || email.includes("crashlytics")
            ? 1
            : 0;
        candidates.push({ fullPath, email, score });
      }
    } catch {
      // Ignore unreadable or non-service-account JSON files.
    }
  }

  candidates.sort((a, b) => b.score - a.score || a.fullPath.localeCompare(b.fullPath));
  if (candidates.length === 0) {
    throw new Error(
      `No matching service account JSON for project "${projectId}" found in ${keysDir}.`
    );
  }
  return candidates[0].fullPath;
}

async function getAccessToken(keyPath) {
  const key = JSON.parse(fs.readFileSync(keyPath, "utf8"));
  const now = Math.floor(Date.now() / 1000);
  const tokenUri = key.token_uri || "https://oauth2.googleapis.com/token";
  const header = Buffer.from(JSON.stringify({ alg: "RS256", typ: "JWT" })).toString("base64url");
  const claim = Buffer.from(
    JSON.stringify({
      iss: key.client_email,
      scope: "https://www.googleapis.com/auth/cloud-platform",
      aud: tokenUri,
      exp: now + 3600,
      iat: now,
    })
  ).toString("base64url");

  const signer = crypto.createSign("RSA-SHA256");
  signer.update(`${header}.${claim}`);
  const signature = signer.sign(key.private_key, "base64url");
  const assertion = `${header}.${claim}.${signature}`;

  const res = await fetchWithRetry(tokenUri, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({
      grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer",
      assertion,
    }),
  });
  const data = await res.json();
  if (!data.access_token) {
    throw new Error(`OAuth token exchange failed: ${JSON.stringify(data)}`);
  }
  return { accessToken: data.access_token, clientEmail: key.client_email };
}

async function fetchWithRetry(url, options = {}, attempts = 3) {
  let lastErr;
  for (let i = 0; i < attempts; i++) {
    try {
      const res = await fetch(url, options);
      if (res.status >= 500 && i < attempts - 1) {
        await new Promise((r) => setTimeout(r, 400 * (i + 1)));
        continue;
      }
      return res;
    } catch (err) {
      lastErr = err;
      if (i < attempts - 1) {
        await new Promise((r) => setTimeout(r, 500 * (i + 1)));
      }
    }
  }
  throw lastErr;
}

async function fetchJson(url, headers) {
  const res = await fetchWithRetry(url, { headers });
  const text = await res.text();
  if (!res.ok) {
    throw new Error(`HTTP ${res.status} for ${url}: ${text.slice(0, 400)}`);
  }
  return JSON.parse(text);
}

function fmtFrame(f) {
  const sym = f.symbol || f.file || "?";
  const loc = f.file ? `(${f.file}:${f.line ?? "?"})` : "";
  const blame = f.blamed ? " <-- BLAMED" : "";
  return `    at ${sym} ${loc}${blame}`;
}

function isInterestingAnrThread(thread) {
  const name = String(thread.name || "");
  if (thread.crashed || thread.blamed || name.toLowerCase() === "main") {
    return true;
  }
  const frames = thread.frames || [];
  const joined = frames.map((f) => f.symbol || "").join("\n");
  if (joined.includes("ProcessLock.lock")) {
    return false;
  }
  return (
    joined.includes("sqlite") ||
    joined.includes("SQLite") ||
    joined.includes("Migration") ||
    joined.includes("DbTiming") ||
    joined.includes("AppDatabase") ||
    joined.includes("ceui.")
  );
}

async function main() {
  const args = parseArgs(process.argv.slice(2));
  const command = args._[0] || "report";
  if (!["versions", "issues", "report"].includes(command)) {
    console.error(`Unknown command: ${command}. Expected: versions | issues | report`);
    process.exit(2);
  }

  const repoRoot = findRepoRoot();
  const gradleVersion = readLatestVersionFromGradle(repoRoot);
  const pkg = typeof args.package === "string" ? args.package : DEFAULT_PACKAGE;
  const fb = readFirebaseConfig(repoRoot, pkg);
  const keyPath = resolveServiceAccountKey(
    typeof args.key === "string" ? args.key : null,
    fb.projectId
  );
  const { accessToken, clientEmail } = await getAccessToken(keyPath);
  const headers = { Authorization: `Bearer ${accessToken}` };
  const baseUrl = `${CRASHLYTICS_API}/projects/${fb.projectNumber}/apps/${fb.appId}`;

  if (command === "versions") {
    const data = await fetchJson(`${baseUrl}/reports/topVersions?pageSize=200`, headers);
    let groups = data.groups || [];
    if (typeof args.filter === "string") {
      groups = groups.filter((g) =>
        String(g.version?.displayName || "").includes(args.filter)
      );
    }
    if (args.json) {
      console.log(JSON.stringify({ gradleVersion, app: fb, versions: groups }, null, 2));
      return;
    }
    console.log(`App: ${fb.packageName} (${fb.appId}) | Account: ${clientEmail}`);
    console.log(`Gradle latest: ${gradleVersion.displayName}`);
    for (const g of groups.slice(0, 30)) {
      const v = g.version || {};
      const m = g.metrics?.[0] || {};
      const marker = v.displayName === gradleVersion.displayName ? " <-- LATEST" : "";
      console.log(
        `- ${v.displayName}: events=${m.eventsCount ?? 0} users=${m.impactedUsersCount ?? 0}/${m.totalUsersCount ?? 0} crashFreeUsers=${m.crashFreeUsersPercentage?.toFixed?.(2) ?? "?"}%${marker}`
      );
    }
    return;
  }

  const targetVersion =
    typeof args.version === "string" ? args.version : gradleVersion.displayName;
  const errorType = typeof args.type === "string" ? args.type.toUpperCase() : "ALL";
  const eventsLimit = Math.min(Math.max(Number(args.events || 2), 1), 5);

  const issueParams = new URLSearchParams({
    pageSize: "100",
    "filter.version.displayNames": targetVersion,
  });
  if (errorType !== "ALL") {
    issueParams.set("filter.issue.errorTypes", errorType);
  }
  const issuesData = await fetchJson(`${baseUrl}/reports/topIssues?${issueParams}`, headers);
  const groups = issuesData.groups || [];

  if (command === "issues") {
    if (args.json) {
      console.log(
        JSON.stringify({ targetVersion, errorType, app: fb, issues: groups }, null, 2)
      );
      return;
    }
    console.log(`App: ${fb.packageName} | Target Version: ${targetVersion} | Type: ${errorType}`);
    console.log(`Total issues: ${groups.length}`);
    for (const g of groups) {
      const i = g.issue || {};
      const m = g.metrics?.[0] || {};
      const signals = (i.signals || []).map((s) => s.signal).join(",");
      console.log(
        `- [${i.errorType}/${i.state}] id=${i.id} events=${m.eventsCount ?? 0} users=${m.impactedUsersCount ?? 0}${signals ? ` signals=${signals}` : ""}`
      );
      console.log(`  title: ${i.title}`);
      console.log(`  subtitle: ${i.subtitle}`);
    }
    return;
  }

  // Full triage report mode
  const detailed = [];
  for (const g of groups) {
    const i = g.issue || {};
    const m = g.metrics?.[0] || {};
    const [meta, evData] = await Promise.all([
      fetchJson(`${baseUrl}/issues/${i.id}`, headers),
      fetchJson(
        `${baseUrl}/events?${new URLSearchParams({
          pageSize: String(eventsLimit),
          "filter.issue.id": i.id,
          "filter.version.displayNames": targetVersion,
        })}`,
        headers
      ),
    ]);
    detailed.push({
      issue: i,
      meta,
      metrics: m,
      events: evData.events || [],
    });
  }

  if (args.json) {
    console.log(
      JSON.stringify({ targetVersion, errorType, app: fb, issues: detailed }, null, 2)
    );
    return;
  }

  const totalEvents = detailed.reduce(
    (sum, item) => sum + Number(item.metrics?.eventsCount || 0),
    0
  );
  console.log(`============================================================`);
  console.log(`App: ${fb.packageName} (${fb.appId})`);
  console.log(`Target Version: ${targetVersion} (Gradle latest: ${gradleVersion.displayName})`);
  console.log(`Filter: ${errorType} | Issues: ${detailed.length} | Events: ${totalEvents}`);
  console.log(`============================================================`);

  for (const item of detailed) {
    const { issue: i, meta, metrics: m, events } = item;
    console.log(`\n------------------------------------------------------------`);
    console.log(
      `[${i.errorType}/${i.state}] ID=${i.id} events=${m.eventsCount ?? 0} users=${m.impactedUsersCount ?? 0}`
    );
    console.log(`FirstSeen: ${meta.firstSeenVersion ?? "?"} | LastSeen: ${meta.lastSeenVersion ?? "?"}`);
    console.log(`Title: ${i.title}`);
    console.log(`Subtitle: ${i.subtitle}`);
    if (i.signals?.length) {
      console.log(`Signals: ${i.signals.map((s) => `${s.signal}(${s.description})`).join("; ")}`);
    }
    if (i.uri) {
      console.log(`URI: ${i.uri}`);
    }

    for (let idx = 0; idx < events.length; idx++) {
      const ev = events[idx];
      console.log(`  --- Event #${idx + 1} (${ev.eventTime}) ---`);
      console.log(
        `  Device: ${ev.device?.displayName || ev.device?.model || "?"} (${ev.device?.architecture || "?"}) | OS: ${ev.operatingSystem?.displayVersion || "?"} | CustomKeys: ${JSON.stringify(ev.customKeys || {})}`
      );
      if (ev.exceptions?.length) {
        for (const ex of ev.exceptions) {
          console.log(
            `  Exception: ${ex.type}: ${ex.exceptionMessage || ""}${ex.nested ? " [nested]" : ""}`
          );
          for (const f of (ex.frames || []).slice(0, 45)) {
            console.log(fmtFrame(f));
          }
        }
      }
      if (ev.threads?.length) {
        const picked =
          i.errorType === "ANR"
            ? ev.threads.filter(isInterestingAnrThread).slice(0, 5)
            : ev.threads
                .filter((t) => t.crashed || t.blamed || String(t.name).toLowerCase() === "main")
                .slice(0, 3);
        for (const t of picked) {
          console.log(
            `  Thread "${t.name}" crashed=${Boolean(t.crashed)} blamed=${Boolean(t.blamed)}:`
          );
          for (const f of (t.frames || []).slice(0, 45)) {
            console.log(fmtFrame(f));
          }
        }
      }
      if (ev.logs?.length) {
        console.log(`  Logs (last 8):`);
        for (const l of ev.logs.slice(-8)) {
          console.log(`    [${l.logTime}] ${l.message}`);
        }
      }
    }
  }
}

main().catch((err) => {
  console.error(`[crashdoctor] ${err.message || err}`);
  process.exit(1);
});
