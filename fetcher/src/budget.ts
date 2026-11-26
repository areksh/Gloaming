/**
 * How long any request may take, so that a run always ends on its own.
 *
 * The systemd unit stops a run after 180 seconds (`TimeoutStartSec=180` in
 * `fetcher/README.md`), and Node's own fetch waits up to five minutes for
 * response headers. A run killed from outside records nothing, and the one
 * thing that must never go unrecorded is a request to CelesTrak: on the
 * breaker's two-day retry, a run killed mid-request used to leave no
 * `attempted_at`, so the next run two hours later asked again.
 *
 * So every request has a limit of its own, and every request also has to be
 * finished by a deadline for the whole run. How they add up:
 *
 * - Upstream requests (CelesTrak, the MPC, COBS) get 30 seconds each, and all
 *   of them must be done within 90 seconds of the run starting. A healthy
 *   CelesTrak answers in about two seconds, and Cloudflare's failed attempts
 *   gave up after 24, so 30 lets a large supplemental document through on a
 *   slow link while still calling a stall a stall. Comets run after the
 *   satellites and get whatever of the 90 seconds is left; a comet run cut
 *   short fails, is recorded, and is tried again two hours later.
 * - R2 and ntfy requests get 10 seconds each - for R2 that covers the client's
 *   own retries, which share one signal - and must be done within 150 seconds
 *   of the start.
 *
 * So after the upstream deadline at least 60 seconds remain to record what
 * happened, and every request is over by 150 seconds, leaving 30 seconds of
 * the 180 for Node to start and exit. A request cut off by either limit fails
 * exactly as one that never connected: no response arrived. So does one the
 * upstream deadline has already passed, which is never started at all.
 *
 * The deadlines are set once, by the entry point, when the run starts. Until
 * then they are unbounded, so a test that never sets them has only the
 * per-request limits.
 */

export const UPSTREAM_TIMEOUT_MILLIS = 30_000;
export const R2_TIMEOUT_MILLIS = 10_000;
export const NTFY_TIMEOUT_MILLIS = 10_000;

/** From the start of the run until every upstream request must be finished. */
export const UPSTREAM_BUDGET_MILLIS = 90_000;
/** From the start of the run until every request of any kind must be finished. */
export const RUN_BUDGET_MILLIS = 150_000;

let upstreamBy = Number.POSITIVE_INFINITY;
let runBy = Number.POSITIVE_INFINITY;

/** Starts the run's clock. Called once, by the entry point. */
export function startRunBudget(startedAt: number = Date.now()): void {
  upstreamBy = startedAt + UPSTREAM_BUDGET_MILLIS;
  runBy = startedAt + RUN_BUDGET_MILLIS;
}

/** Lifts both deadlines again, for tests that set them. */
export function clearRunBudget(): void {
  upstreamBy = Number.POSITIVE_INFINITY;
  runBy = Number.POSITIVE_INFINITY;
}

/**
 * How much of the run's time is left for requests of any kind. Infinite until
 * the entry point starts the clock.
 */
export const runMillisLeft = (): number => runBy - Date.now();

/**
 * How much of the run's time is left for upstream requests. A request is not
 * started without some: its signal would abort it at once, but only after a
 * connection had been opened to a host that was never going to be heard.
 */
export const upstreamMillisLeft = (): number => Math.min(upstreamBy, runBy) - Date.now();

function within(limit: number, deadline: number): AbortSignal {
  return AbortSignal.timeout(Math.max(0, Math.min(limit, deadline - Date.now())));
}

/** The signal for one request to CelesTrak, the MPC or COBS. */
export const upstreamSignal = (): AbortSignal =>
  within(UPSTREAM_TIMEOUT_MILLIS, Math.min(upstreamBy, runBy));

/** The signal for one R2 operation, retries included. */
export const r2Signal = (): AbortSignal => within(R2_TIMEOUT_MILLIS, runBy);

/** The signal for one push to ntfy. */
export const ntfySignal = (): AbortSignal => within(NTFY_TIMEOUT_MILLIS, runBy);
