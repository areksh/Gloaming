/**
 * The refresh pipelines, one per cron schedule.
 *
 * Both end by recomposing `status.json` from stored partials. Neither writes
 * the document directly: the two crons run on different cadences, so a direct
 * write would republish a stale copy of the other source's fields.
 *
 * The network boundary is injected rather than reached for globally, so the
 * pipelines can be exercised end-to-end against a real R2 binding without any
 * outbound traffic.
 */

import {
  buildManifest,
  importSigningKey,
  importVerifyingKey,
  serialiseManifest,
  signManifest,
  verifiesManifest,
  type Manifest,
} from "./manifest";
import { fetchOrExplain } from "./network";
import { packOvalGrid } from "./oval";
import { parseAuroraWatchStatus } from "./sources/aurorawatch";
import { parseKp, parseOvation, parseSolarWindMagField, parseSolarWindSpeed } from "./sources/swpc";
import {
  composeStatus,
  maxProbability,
  SPACE_PARTIAL_EXPIRES_MILLIS,
  type SpacePartial,
  type UkPartial,
} from "./status";
import { CACHE_CONTROL, gzip, publish } from "./storage";

export interface Deps {
  fetch: typeof fetch;
  now: () => Date;
}

const SPACE_PARTIAL_KEY = "internal/space.json";
const UK_PARTIAL_KEY = "internal/uk.json";
const STATUS_KEY = "v1/status.json";
const OVAL_KEY = "v1/oval.bin";
const MANIFEST_KEY = "v1/index.json";
const MANIFEST_SIG_KEY = "v1/index.json.sig";

/**
 * How long one upstream request may take before it counts as no answer.
 *
 * Nothing else bounds it: the runtime will wait far longer for a stalled
 * connection, and an invocation held open by one is an invocation that records
 * nothing until it ends. SWPC and AuroraWatch answer in well under a second;
 * the OVATION grid is the largest at about 900 KB. Twenty-five seconds is
 * generous for all of them, and an invocation's worst case - the grid, then
 * the three supporting readings together, then a few pushes at ntfy's own ten
 * seconds - stays around a minute and a half.
 */
const UPSTREAM_TIMEOUT_MILLIS = 25_000;

/**
 * Fetches an upstream, naming the app in the User-Agent as AuroraWatch's terms
 * require, and refusing anything that is not a 200.
 *
 * A non-200 must not be smoothed over: a partial or error body that still
 * parsed would publish a grid of zeros, which reads as "no aurora anywhere"
 * and silently suppresses every alert.
 *
 * A connection that fails outright says even less on its own. The runtime
 * reports it as `Network connection lost.`, which names neither the upstream
 * nor the reason, and that string is what a cron failure used to leave in
 * `health.json` for a human to work from.
 */
async function fetchOk(deps: Deps, url: string, userAgent: string): Promise<Response> {
  const response = await fetchOrExplain(deps.fetch, url, {
    headers: { "User-Agent": userAgent },
    signal: AbortSignal.timeout(UPSTREAM_TIMEOUT_MILLIS),
  });
  if (!response.ok) {
    throw new Error(`Upstream ${url} returned ${response.status}`);
  }
  return response;
}

async function readPartial<T>(bucket: R2Bucket, key: string): Promise<T | null> {
  const stored = await bucket.get(key);
  if (stored === null) {
    return null;
  }
  return JSON.parse(await stored.text()) as T;
}

/** Recomposes and republishes `status.json` from whichever partials exist and are recent. */
async function republishStatus(env: Env, now: Date): Promise<void> {
  const [space, uk] = await Promise.all([
    readPartial<SpacePartial>(env.DATA, SPACE_PARTIAL_KEY),
    readPartial<UkPartial>(env.DATA, UK_PARTIAL_KEY),
  ]);

  const status = composeStatus({ space, uk, now: now.toISOString() });

  await publish(env.DATA, STATUS_KEY, JSON.stringify(status), {
    cacheControl: CACHE_CONTROL["status.json"],
    contentType: "application/json",
  });
}

async function publishSignature(env: Env, signature: Uint8Array): Promise<void> {
  await publish(env.DATA, MANIFEST_SIG_KEY, signature, {
    cacheControl: CACHE_CONTROL["index.json"],
    contentType: "application/octet-stream",
  });
}

/**
 * Publishes `index.json` and its detached signature, but only when the contents
 * have actually changed - and repairs the signature when it no longer matches
 * the body beside it.
 *
 * Called on every cron rather than on deploy, so a manifest that is deleted or
 * never written comes back within one cycle without anyone intervening.
 * Rewriting it unchanged would reset the object's cache age for no reason.
 *
 * **Both crons run this, in the same minute**, every fifteen minutes. After a
 * deploy that changes the contents both can republish, and their PUTs can
 * interleave so that one run's body sits beside the other's signature. Two
 * things make that harmless. The stamp is taken from [now] floored to the
 * minute, and the crons pass their shared scheduled time, so two writers that
 * race produce byte-identical bodies - and Ed25519 is deterministic, so
 * identical signatures too. And the no-change path checks the stored signature
 * against the stored body rather than trusting it, re-signing when they
 * disagree, so a mismatch from any cause lasts one cycle rather than for good.
 * Without that check it lasted for good, `health.json` said ok, and no install
 * could verify the manifest at all.
 */
export async function ensureManifest(env: Env, now: () => Date = () => new Date()): Promise<void> {
  const build = (issuedAt: number) =>
    buildManifest({
      minSupportedVersion: env.MIN_SUPPORTED_VERSION,
      issuedAt,
      message: env.MANIFEST_MESSAGE === "" ? null : env.MANIFEST_MESSAGE,
      baseUrl: env.PUBLIC_BASE_URL,
      weatherUrl: env.OPEN_METEO_URL,
    });

  // The stamp is excluded from the comparison, or every run would look like a
  // change and republish - which is the churn this check exists to avoid.
  //
  // A manifest published before stamps existed has none, and must be treated as
  // changed so it acquires one. Comparing against it directly does not work:
  // rebuilding with an undefined stamp drops the key entirely on the way
  // through JSON.stringify, so the result comes out byte-identical to the
  // unstamped document and the guard would never arm itself.
  const current = await env.DATA.get(MANIFEST_KEY);
  // The stored bytes as they are, because those are what the signature beside
  // them covers; the text is only for reading the stamp and comparing.
  const publishedBytes = current === null ? null : new Uint8Array(await current.arrayBuffer());
  const publishedBody = publishedBytes === null ? null : new TextDecoder().decode(publishedBytes);
  const published = publishedBody === null ? null : (JSON.parse(publishedBody) as Manifest);
  const publishedAt = typeof published?.issued_at === "number" ? published.issued_at : null;

  // What the installed apps verify with. Every signature this writes is checked
  // against it first: the signing key is a secret nobody can read back, used a
  // few times a year, and nothing but this says it is still the right one.
  const trusted = await importVerifyingKey(env.MANIFEST_PUBLIC_KEY);

  /** Signs [body], and refuses to hand back a signature the app would reject. */
  const sign = async (body: string | Uint8Array): Promise<Uint8Array> => {
    const signature = await signManifest(await importSigningKey(env.MANIFEST_SIGNING_KEY), body);
    if (!(await verifiesManifest(trusted, body, signature))) {
      throw new Error(
        "MANIFEST_SIGNING_KEY is not the key the app trusts (MANIFEST_PUBLIC_KEY): " +
          "a manifest signed with it would be rejected by every install, so nothing was written",
      );
    }
    return signature;
  };

  if (
    publishedBytes !== null &&
    publishedBody !== null &&
    publishedAt !== null &&
    serialiseManifest(build(publishedAt)) === publishedBody
  ) {
    // Unchanged, so the body stays exactly as it is, and so does a signature
    // the app accepts. That is asked of the public key and of nothing else:
    // comparing against a fresh signature from the secret would overwrite a
    // good one whenever the secret was wrong, and report success.
    const stored = await env.DATA.get(MANIFEST_SIG_KEY);
    const storedSignature = stored === null ? null : new Uint8Array(await stored.arrayBuffer());
    if (storedSignature !== null && (await verifiesManifest(trusted, publishedBytes, storedSignature))) {
      return;
    }
    await publishSignature(env, await sign(publishedBytes));
    return;
  }

  // To the minute, so two crons that both reach here in the same scheduled
  // minute stamp the same second. Never below what is published: the app
  // refuses anything older than the copy it holds, and treats an equal stamp
  // as the same manifest, so a change always moves the stamp forward - even a
  // second change within one minute, or one after a clock that ran ahead.
  //
  // From the clock when the time handed in is not one. The crons always pass
  // their scheduled time; a manual trigger or a test may pass nothing usable,
  // and a stamp that is not a number is one the app cannot read at all.
  const given = now().getTime();
  const millis = Number.isFinite(given) && given > 0 ? given : Date.now();
  const minute = Math.floor(millis / 60_000) * 60;
  const issuedAt = publishedAt === null ? minute : Math.max(minute, publishedAt + 1);
  const body = serialiseManifest(build(issuedAt));
  const signature = await sign(body);

  // Signature first: a manifest briefly present without its signature would be
  // rejected by every app that fetched in between, whereas a stale signature
  // simply fails closed against the old body.
  await publishSignature(env, signature);
  await publish(env.DATA, MANIFEST_KEY, body, {
    cacheControl: CACHE_CONTROL["index.json"],
    contentType: "application/json",
  });
}

/**
 * How long SWPC may serve one grid - the same observation and forecast times -
 * before the source counts as failing.
 *
 * The grid normally moves every few minutes. The same hour after which
 * `status.json` stops repeating the space-weather fields, so the maintainer is
 * told at the moment installs stop being told anything about it - although
 * installs go on deciding from the frozen `oval.bin` they hold, which nothing
 * on this side can withdraw.
 */
const GRID_FROZEN_AFTER_MILLIS = SPACE_PARTIAL_EXPIRES_MILLIS;

/** SWPC: the OVATION grid plus the Kp and solar wind readings. */
export async function refreshSpaceWeather(env: Env, deps: Deps): Promise<void> {
  const agent = env.USER_AGENT;

  const gridResponse = await fetchOk(deps, env.SWPC_OVATION_URL, agent);
  const grid = parseOvation(await gridResponse.json());

  // When this grid was first seen. A 200 whose grid never moves passes every
  // other check, and installed apps decide from the grid itself, so this is
  // the only thing that can tell a human SWPC has stood still.
  // A partial that cannot be read counts as none, as it did before this read
  // existed: the write below replaces it, where throwing here never would.
  const previous = await readPartial<SpacePartial>(env.DATA, SPACE_PARTIAL_KEY).catch(
    () => null,
  );
  const now = deps.now();
  // Standing still means both of the grid's times have, since it is not known
  // that SWPC never holds the observation time while the forecast moves. A
  // time the feed did not send parses to an empty string, which always equals
  // itself, so it is no evidence of anything: the clock starts again, and a
  // grid is never called frozen on the strength of a field it lacks.
  const stoodStill =
    previous !== null &&
    grid.observationTime !== "" &&
    grid.forecastTime !== "" &&
    previous.observationTime === grid.observationTime &&
    previous.forecastTime === grid.forecastTime;
  const observationSince = stoodStill
    ? (previous.observationSince ?? previous.updated)
    : now.toISOString();
  const still = now.getTime() - Date.parse(observationSince);
  if (still > GRID_FROZEN_AFTER_MILLIS) {
    // Thrown before anything is written, so the partial keeps the moment the
    // grid stopped and the next run fails the same way until it moves.
    throw new Error(
      `SWPC's aurora grid is frozen: it has served the observation of ` +
        `${grid.observationTime}, forecast for ${grid.forecastTime}, since ${observationSince}`,
    );
  }

  const packed = packOvalGrid(grid);

  // Opaque gzip bytes: the client inflates them. See gzip() for why no
  // Content-Encoding is declared.
  const written = await publish(env.DATA, OVAL_KEY, await gzip(packed), {
    cacheControl: CACHE_CONTROL["oval.bin"],
    contentType: "application/octet-stream",
  });

  // Supporting readings must not fail the run: the grid alone is enough to
  // answer "is there aurora here", and a missing Kp only costs a display field.
  const [kp, magField, windSpeed] = await Promise.all([
    fetchOk(deps, env.SWPC_KP_URL, agent)
      .then(async (r) => parseKp(await r.json()))
      .catch(() => null),
    fetchOk(deps, env.SWPC_SOLAR_WIND_MAG_URL, agent)
      .then(async (r) => parseSolarWindMagField(await r.json()))
      .catch(() => null),
    fetchOk(deps, env.SWPC_SOLAR_WIND_SPEED_URL, agent)
      .then(async (r) => parseSolarWindSpeed(await r.json()))
      .catch(() => null),
  ]);

  const partial: SpacePartial = {
    updated: deps.now().toISOString(),
    observationTime: grid.observationTime,
    observationSince,
    forecastTime: grid.forecastTime,
    ovalEtag: written.httpEtag,
    maxProbability: maxProbability(packed),
    kp,
    solarWind:
      magField === null
        ? null
        : { bz: magField.bz, bt: magField.bt, speed: windSpeed?.speed ?? null, time: magField.time },
  };

  await env.DATA.put(SPACE_PARTIAL_KEY, JSON.stringify(partial));
  await republishStatus(env, deps.now());
}

/** AuroraWatch UK: the UK-only enhancement layer over the OVATION foundation. */
export async function refreshUk(env: Env, deps: Deps): Promise<void> {
  const response = await fetchOk(deps, env.AURORAWATCH_STATUS_URL, env.USER_AGENT);
  const status = parseAuroraWatchStatus(await response.text());

  const partial: UkPartial = {
    updated: status.updated,
    status: status.status,
    siteId: status.siteId,
    fetched: deps.now().toISOString(),
  };

  await env.DATA.put(UK_PARTIAL_KEY, JSON.stringify(partial));
  await republishStatus(env, deps.now());
}

