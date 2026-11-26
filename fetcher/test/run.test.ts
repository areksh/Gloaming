import { afterEach, beforeEach, describe, expect, it } from "vitest";
import { breakerKey, readBreaker } from "../src/breaker";
import { clearRunBudget, startRunBudget, UPSTREAM_BUDGET_MILLIS } from "../src/budget";
import type { SourceHealth } from "../src/health";
import { CELESTRAK_SOURCE, run } from "../src/run";
import type { ObjectStore, PutOptions } from "../src/store";

/**
 * The run, against an in-memory bucket.
 *
 * This is the same contract the Worker's pipeline had, verified again because
 * the storage underneath it changed from a binding to signed HTTP. The parser
 * itself is shared source and is tested once, in the Worker's suite.
 */
class MemoryStore implements ObjectStore {
  readonly objects = new Map<string, { body: string; options: PutOptions }>();

  async get(key: string): Promise<string | null> {
    return this.objects.get(key)?.body ?? null;
  }

  async put(key: string, body: string, options: PutOptions = {}): Promise<void> {
    this.objects.set(key, { body, options });
  }

  async delete(key: string): Promise<void> {
    this.objects.delete(key);
  }
}

const HEADER =
  "OBJECT_NAME,OBJECT_ID,EPOCH,MEAN_MOTION,ECCENTRICITY,INCLINATION,RA_OF_ASC_NODE," +
  "ARG_OF_PERICENTER,MEAN_ANOMALY,EPHEMERIS_TYPE,CLASSIFICATION_TYPE,NORAD_CAT_ID," +
  "ELEMENT_SET_NO,REV_AT_EPOCH,BSTAR,MEAN_MOTION_DOT,MEAN_MOTION_DDOT";

const row = (name: string, catalogue: number) =>
  `${name},1998-067A,2026-08-22T01:10:41.579040,15.49562116,.00076901,51.6330,334.1166,` +
  `71.1509,289.0313,0,U,${catalogue},999,58196,.16914294E-3,.9068E-4,0`;

const config = {
  stationsUrl: "https://celestrak.org/NORAD/elements/gp.php?GROUP=stations&FORMAT=CSV",
  visualUrl: "https://celestrak.org/NORAD/elements/gp.php?GROUP=visual&FORMAT=CSV",
  starlinkUrl:
    "https://celestrak.org/NORAD/elements/supplemental/sup-gp.php?FILE=starlink&FORMAT=csv",
  userAgent: "Gloaming/0.1 (+https://github.com/areksh/Gloaming)",
};

const now = () => new Date("2026-08-22T18:00:00Z");

/** Answers CelesTrak with `status`, and records everything asked for. */
function network(status: number, bodies?: Record<string, string>) {
  const requests: { url: string; redirect?: RequestInit["redirect"]; agent?: string }[] = [];
  const pushes: { url: string; title: string; body: string }[] = [];

  const fetcher = (async (url: RequestInfo | URL, init?: RequestInit) => {
    const target = String(url);
    if (target.includes("ntfy")) {
      pushes.push({
        url: target,
        title: new Headers(init?.headers).get("Title") ?? "",
        body: String(init?.body ?? ""),
      });
      return new Response("ok");
    }
    requests.push({
      url: target,
      redirect: init?.redirect,
      agent: new Headers(init?.headers).get("User-Agent") ?? undefined,
    });
    const group = target.includes("supplemental")
      ? "starlink"
      : target.includes("stations")
        ? "stations"
        : "visual";
    return new Response(bodies?.[group] ?? "", { status });
  }) as unknown as typeof fetch;

  return {
    requests,
    pushes,
    alerting: { baseUrl: "https://ntfy.example", topic: "secret-topic", fetch: fetcher },
  };
}

type Group = "stations" | "visual" | "starlink";

/**
 * Answers each CelesTrak group with a status of its own, which [network]
 * cannot: one status for every URL never exercises a run whose first two
 * requests succeed and whose third is refused.
 */
function perGroup(statuses: Record<Group, number>, bodies: Partial<Record<Group, string>>) {
  const requests: string[] = [];
  const pushes: { title: string; body: string }[] = [];

  const fetcher = (async (url: RequestInfo | URL, init?: RequestInit) => {
    const target = String(url);
    if (target.includes("ntfy")) {
      pushes.push({
        title: new Headers(init?.headers).get("Title") ?? "",
        body: String(init?.body ?? ""),
      });
      return new Response("ok");
    }
    requests.push(target);
    const group: Group = target.includes("supplemental")
      ? "starlink"
      : target.includes("stations")
        ? "stations"
        : "visual";
    return new Response(bodies[group] ?? "", { status: statuses[group] });
  }) as unknown as typeof fetch;

  return {
    requests,
    pushes,
    alerting: { baseUrl: "https://ntfy.example", topic: "secret-topic", fetch: fetcher },
  };
}

/** One Starlink of a launch: low, and at a stated place along the orbit. */
const starlinkRow = (catalogue: number, launch: string, meanAnomaly: number, meanMotion = 15.9) =>
  `STARLINK-${catalogue},${launch},2026-08-22T01:10:41.579040,${meanMotion},.00010000,53.0000,` +
  `120.0000,90.0000,${meanAnomaly.toFixed(4)},0,U,${catalogue},999,58196,.16914294E-3,.9068E-4,0`;

/** Eight satellites of one launch, bunched along nine degrees of the orbit. */
const train = Array.from({ length: 8 }, (_, i) =>
  starlinkRow(101000 + i, `2026-123${String.fromCharCode(65 + i)}`, 100 + i * 1.3),
).join("\n");

const groups = {
  stations: `${HEADER}\n${row("ISS (ZARYA)", 25544)}\n`,
  visual: `${HEADER}\n${row("ISS (ZARYA)", 25544)}\n${row("COSMOS 1220", 12345)}\n`,
  starlink: `${HEADER}\n${train}\n`,
};

const health = async (store: MemoryStore): Promise<SourceHealth> =>
  JSON.parse((await store.get(`internal/health/${CELESTRAK_SOURCE}.json`))!) as SourceHealth;

describe("run", () => {
  let store: MemoryStore;

  beforeEach(() => {
    store = new MemoryStore();
  });

  it("publishes both groups as one deduplicated document", async () => {
    const net = network(200, groups);

    const result = await run(store, net.alerting, config, now);

    expect(result).toEqual({ published: true, satellites: 4, trains: 1 });
    const published = JSON.parse(store.objects.get("v1/sats.json")!.body);
    // The two groups, plus the two ends of the train and nothing between them.
    expect(published.satellites.map((s: { catalogue: number }) => s.catalogue)).toEqual([
      12345, 25544, 101000, 101007,
    ]);
    expect(published.updated).toBe("2026-08-22T18:00:00.000Z");
  });

  /**
   * The Worker is never in the read path, so the CDN only caches what was set
   * at PUT time. Losing this header would put every device's poll back on R2.
   */
  it("sets the published caching contract at PUT time", async () => {
    const net = network(200, groups);

    await run(store, net.alerting, config, now);

    expect(store.objects.get("v1/sats.json")!.options).toEqual({
      contentType: "application/json",
      cacheControl: "public, max-age=1800",
    });
  });

  it("names the app in the User-Agent and does not follow redirects", async () => {
    const net = network(200, groups);

    await run(store, net.alerting, config, now);

    expect(net.requests).toHaveLength(3);
    expect(net.requests.every((r) => r.agent === config.userAgent)).toBe(true);
    expect(net.requests.every((r) => r.redirect === "manual")).toBe(true);
  });

  it("records a success where the Worker composes health from", async () => {
    const net = network(200, groups);

    await run(store, net.alerting, config, now);

    const recorded = await health(store);
    expect(recorded.state).toBe("ok");
    expect(recorded.last_success).toBe("2026-08-22T18:00:00.000Z");
    expect(recorded.consecutive_failures).toBe(0);
  });

  /**
   * The policy's one hard requirement. Requesting the second group in parallel
   * would put a request on the wire that the first response had already
   * forbidden.
   */
  it("does not fetch the second group once the first trips the breaker", async () => {
    const net = network(522);

    const result = await run(store, net.alerting, config, now);

    expect(result.published).toBe(false);
    expect(result.error).toContain("522");
    expect(net.requests).toHaveLength(1);
    expect((await readBreaker(store, CELESTRAK_SOURCE))?.status).toBe(522);
  });

  it("makes no request at all while the breaker is tripped", async () => {
    await store.put(
      breakerKey(CELESTRAK_SOURCE),
      JSON.stringify({
        source: CELESTRAK_SOURCE,
        status: 403,
        url: config.stationsUrl,
        note: "the data has not updated since the last successful download",
        tripped_at: "2026-08-22T12:00:00.000Z",
      }),
    );
    const net = network(200, groups);

    const result = await run(store, net.alerting, config, now);

    expect(result.published).toBe(false);
    expect(net.requests).toHaveLength(0);
    expect(net.pushes).toHaveLength(1); // the source failing, not a second trip
  });

  // Elements stay usable for days, so a tripped breaker degrades pass
  // prediction rather than breaking it.
  it("leaves the last good document in place when a run fails", async () => {
    await run(store, network(200, groups).alerting, config, now);
    const before = store.objects.get("v1/sats.json")!.body;

    await run(store, network(500).alerting, config, now);

    expect(store.objects.get("v1/sats.json")!.body).toBe(before);
  });

  /**
   * Two pushes at the moment of a trip, saying different things: what CelesTrak
   * returned, and that the source has gone down. Nothing after that, however
   * long it stays down.
   */
  it("alerts on the edge into failure and not again", async () => {
    const first = network(500);
    await run(store, first.alerting, config, now);
    expect(first.pushes.map((p) => p.title)).toEqual([
      "Gloaming: celestrak breaker tripped",
      "Gloaming: celestrak is failing",
    ]);

    const second = network(500);
    await run(store, second.alerting, config, now);

    expect(second.pushes).toHaveLength(0);
    expect((await health(store)).consecutive_failures).toBe(2);
  });

  /**
   * A trip clears itself two days on if nobody has cleared it by hand. One
   * request is let through; a 200 clears the flag, and anything else trips it
   * afresh for another two days. Elements stay usable for days, so two days is
   * the gap a human gets to look before another request leaves.
   */
  describe("two days after a trip", () => {
    const at = (iso: string) => () => new Date(iso);
    const trippedAt = at("2026-08-20T18:00:00.000Z"); // exactly two days before now()

    /** CelesTrak not answering at all, the way Node reports it. ntfy still works. */
    function unreachable() {
      const requests: string[] = [];
      const pushes: { title: string; body: string }[] = [];
      const fetcher = (async (url: RequestInfo | URL, init?: RequestInit) => {
        const target = String(url);
        if (target.includes("ntfy")) {
          pushes.push({
            title: new Headers(init?.headers).get("Title") ?? "",
            body: String(init?.body ?? ""),
          });
          return new Response("ok");
        }
        requests.push(target);
        throw new TypeError("fetch failed", {
          cause: Object.assign(new Error("connect ETIMEDOUT 104.168.149.178:443"), {
            code: "ETIMEDOUT",
          }),
        });
      }) as unknown as typeof fetch;
      return {
        requests,
        pushes,
        alerting: { baseUrl: "https://ntfy.example", topic: "secret-topic", fetch: fetcher },
      };
    }

    it("still refuses a moment before two days have passed", async () => {
      await run(store, network(503).alerting, config, at("2026-08-20T18:00:00.001Z"));
      const net = network(200, groups);

      const result = await run(store, net.alerting, config, now);

      expect(result.published).toBe(false);
      expect(net.requests).toHaveLength(0);
    });

    it("tries again, and clears itself on a 200", async () => {
      await run(store, network(503).alerting, config, trippedAt);
      const net = network(200, groups);

      const result = await run(store, net.alerting, config, now);

      expect(result.published).toBe(true);
      expect(net.requests).toHaveLength(3);
      expect(await readBreaker(store, CELESTRAK_SOURCE)).toBeNull();
    });

    /**
     * Three pushes, each saying something different: that a request is going
     * out unapproved, what it got, and that the source is publishing again.
     */
    it("says it is trying again, and that it cleared itself", async () => {
      await run(store, network(503).alerting, config, trippedAt);
      const net = network(200, groups);

      await run(store, net.alerting, config, now);

      expect(net.pushes.map((p) => p.title)).toEqual([
        "Gloaming: celestrak breaker trying again",
        "Gloaming: celestrak breaker cleared itself",
        "Gloaming: celestrak recovered",
      ]);
      expect(net.pushes[0]!.body).toContain("HTTP 503");
      expect(net.pushes[0]!.body).toContain(config.stationsUrl);
    });

    it("trips for another two days when the retry is refused", async () => {
      await run(store, network(503).alerting, config, trippedAt);

      const retry = network(404, groups);
      await run(store, retry.alerting, config, now);

      expect(retry.requests).toHaveLength(1);
      expect(await readBreaker(store, CELESTRAK_SOURCE)).toMatchObject({
        status: 404,
        tripped_at: "2026-08-22T18:00:00.000Z",
      });

      const tooSoon = network(200, groups);
      await run(store, tooSoon.alerting, config, at("2026-08-24T17:59:59.999Z"));
      expect(tooSoon.requests).toHaveLength(0);

      const nextRetry = network(200, groups);
      await run(store, nextRetry.alerting, config, at("2026-08-24T18:00:00.000Z"));
      expect(nextRetry.requests).toHaveLength(3);
    });

    /**
     * One push per refused retry: what came back this time, and when the next
     * attempt is. The source is already failing, so that alert stays quiet.
     */
    it("says the retry was refused, and when the next one is", async () => {
      await run(store, network(503).alerting, config, trippedAt);

      const retry = network(404, groups);
      await run(store, retry.alerting, config, now);

      expect(retry.pushes.map((p) => p.title)).toEqual([
        "Gloaming: celestrak breaker trying again",
        "Gloaming: celestrak breaker tripped again",
      ]);
      expect(retry.pushes[1]!.body).toContain("HTTP 404");
      expect(retry.pushes[1]!.body).toContain("2026-08-24T18:00:00.000Z");
    });

    /**
     * An attempt that gets no answer is still a failed attempt, so it waits
     * another two days like a refused one. Retrying on every run instead would
     * mean two pushes every two hours for as long as CelesTrak is unreachable.
     * The trip itself stands: no response arrived to replace it.
     */
    it("waits another two days when the retry gets no answer", async () => {
      await run(store, network(503).alerting, config, trippedAt);

      const retry = unreachable();
      await run(store, retry.alerting, config, now);

      expect(retry.requests).toHaveLength(1);
      expect(await readBreaker(store, CELESTRAK_SOURCE)).toMatchObject({
        status: 503,
        tripped_at: "2026-08-20T18:00:00.000Z",
        attempted_at: "2026-08-22T18:00:00.000Z",
      });

      const tooSoon = network(200, groups);
      await run(store, tooSoon.alerting, config, at("2026-08-24T17:59:59.999Z"));
      expect(tooSoon.requests).toHaveLength(0);

      const nextRetry = network(200, groups);
      await run(store, nextRetry.alerting, config, at("2026-08-24T18:00:00.000Z"));
      expect(nextRetry.requests).toHaveLength(3);
    });

    it("says the retry got no answer, why, and when the next one is", async () => {
      await run(store, network(503).alerting, config, trippedAt);

      const retry = unreachable();
      await run(store, retry.alerting, config, now);

      expect(retry.pushes.map((p) => p.title)).toEqual([
        "Gloaming: celestrak breaker trying again",
        "Gloaming: celestrak breaker got no answer",
      ]);
      expect(retry.pushes[1]!.body).toContain("ETIMEDOUT");
      expect(retry.pushes[1]!.body).toContain("2026-08-24T18:00:00.000Z");
    });
  });

  /**
   * A manual reset is a `wrangler` delete the fetcher never sees happen, so it
   * is noticed by the next run: the flag has gone but the fetcher's own record
   * of the trip has not.
   */
  describe("a manual reset", () => {
    const resetByHand = () => store.objects.delete(breakerKey(CELESTRAK_SOURCE));

    it("is announced by the next run", async () => {
      await run(store, network(503).alerting, config, now);
      resetByHand();
      const net = network(200, groups);

      await run(store, net.alerting, config, now);

      expect(net.pushes.map((p) => p.title)).toEqual([
        "Gloaming: celestrak breaker cleared by hand",
        "Gloaming: celestrak recovered",
      ]);
      expect(net.pushes[0]!.body).toContain("HTTP 503");
    });

    it("is announced once", async () => {
      await run(store, network(503).alerting, config, now);
      resetByHand();
      await run(store, network(200, groups).alerting, config, now);

      const net = network(200, groups);
      await run(store, net.alerting, config, now);

      expect(net.pushes).toHaveLength(0);
    });

    // The two days are the fetcher's doing; a flag it deleted itself was not
    // cleared by hand.
    it("is not claimed for a breaker that cleared itself", async () => {
      await run(store, network(503).alerting, config, () => new Date("2026-08-20T18:00:00Z"));
      await run(store, network(200, groups).alerting, config, now);

      const net = network(200, groups);
      await run(store, net.alerting, config, now);

      expect(net.pushes).toHaveLength(0);
    });

    it("is not claimed when the breaker was never tripped", async () => {
      const net = network(200, groups);

      await run(store, net.alerting, config, now);

      expect(net.pushes).toHaveLength(0);
    });
  });

  /**
   * The failing alert used to go once, on the edge into failure, with ntfy's
   * answer never read - so a 429 at that moment lost it for good. It is now
   * owed until ntfy accepts it.
   */
  describe("a failing alert ntfy did not accept", () => {
    /** CelesTrak answering 503, and ntfy refusing the first failing alert. */
    function refusingOnce() {
      const offered: { title: string; accepted: boolean }[] = [];
      let refused = false;
      const fetcher = (async (url: RequestInfo | URL, init?: RequestInit) => {
        if (!String(url).includes("ntfy")) return new Response("", { status: 503 });
        const title = new Headers(init?.headers).get("Title") ?? "";
        const accepted = !title.endsWith("is failing") || refused;
        if (title.endsWith("is failing")) refused = true;
        offered.push({ title, accepted });
        return accepted ? new Response("ok") : new Response("rate limited", { status: 429 });
      }) as unknown as typeof fetch;
      return {
        offered,
        alerting: { baseUrl: "https://ntfy.example", topic: "secret-topic", fetch: fetcher },
      };
    }

    it("is sent again on the next run, and only until it is accepted", async () => {
      const net = refusingOnce();

      for (let i = 0; i < 3; i += 1) {
        await run(store, net.alerting, config, now);
      }

      expect(net.offered.filter((o) => o.title.endsWith("is failing"))).toEqual([
        { title: "Gloaming: celestrak is failing", accepted: false },
        { title: "Gloaming: celestrak is failing", accepted: true },
      ]);
    });

    it("says it recovered only once ntfy has taken the recovery", async () => {
      await run(store, network(500).alerting, config, now);
      store.objects.delete(breakerKey(CELESTRAK_SOURCE)); // the manual reset

      const refusing = network(200, groups);
      const refused = (async (url: RequestInfo | URL, init?: RequestInit) =>
        String(url).includes("ntfy")
          ? new Response("rate limited", { status: 429 })
          : refusing.alerting.fetch(url, init)) as unknown as typeof fetch;
      await run(store, { ...refusing.alerting, fetch: refused }, config, now);

      const next = network(200, groups);
      await run(store, next.alerting, config, now);

      expect(next.pushes.map((p) => p.title)).toEqual(["Gloaming: celestrak recovered"]);
    });
  });

  /**
   * The systemd unit kills a run after 180 seconds, and Node waits five
   * minutes for response headers. A slow CelesTrak on the two-day retry used
   * to get the run killed before the attempt was written down, so the next run
   * two hours later sent another request - two in two days' allowance of one.
   */
  describe("a request that does not finish", () => {
    it("records the retry attempt before the request goes out", async () => {
      await run(store, network(503).alerting, config, () => new Date("2026-08-20T18:00:00Z"));
      const hanging = (async (url: RequestInfo | URL) =>
        String(url).includes("ntfy")
          ? new Response("ok")
          : new Promise<Response>(() => {})) as unknown as typeof fetch;

      void run(store, { ...network(200).alerting, fetch: hanging }, config, now);
      await new Promise((resolve) => setTimeout(resolve, 20));

      expect(await readBreaker(store, CELESTRAK_SOURCE)).toMatchObject({
        tripped_at: "2026-08-20T18:00:00.000Z",
        attempted_at: "2026-08-22T18:00:00.000Z",
      });
    });

    afterEach(() => clearRunBudget());

    /** CelesTrak never answering, giving up only when the request is aborted. */
    const silent = (async (url: RequestInfo | URL, init?: RequestInit) => {
      if (String(url).includes("ntfy")) return new Response("ok");
      return new Promise<Response>((_, reject) => {
        init?.signal?.addEventListener("abort", () => reject(init.signal!.reason));
      });
    }) as unknown as typeof fetch;

    /** A run whose upstream allowance has 30 milliseconds left. */
    const almostOutOfTime = () => startRunBudget(Date.now() - UPSTREAM_BUDGET_MILLIS + 30);

    // ADR-0015 and architecture Sec. 3: no response is not the signal the
    // policy is about, so a closed breaker stays closed.
    it("treats running out of time as no answer, leaving a closed breaker closed", async () => {
      almostOutOfTime();

      const result = await run(store, { ...network(200).alerting, fetch: silent }, config, now);

      expect(result.error).toContain(`could not reach ${config.stationsUrl}`);
      expect(await readBreaker(store, CELESTRAK_SOURCE)).toBeNull();
      expect((await health(store)).state).toBe("failing");
    });

    it("holds a tripped breaker two more days when the retry runs out of time", async () => {
      await run(store, network(503).alerting, config, () => new Date("2026-08-20T18:00:00Z"));
      almostOutOfTime();
      const pushes: string[] = [];
      const fetcher = (async (url: RequestInfo | URL, init?: RequestInit) => {
        if (String(url).includes("ntfy")) pushes.push(new Headers(init?.headers).get("Title") ?? "");
        return silent(url, init);
      }) as unknown as typeof fetch;

      await run(store, { ...network(200).alerting, fetch: fetcher }, config, now);

      expect(await readBreaker(store, CELESTRAK_SOURCE)).toMatchObject({
        tripped_at: "2026-08-20T18:00:00.000Z",
        attempted_at: "2026-08-22T18:00:00.000Z",
      });
      expect(pushes).toEqual([
        "Gloaming: celestrak breaker trying again",
        "Gloaming: celestrak breaker got no answer",
      ]);
    });

    /** A run whose upstream allowance is already spent. */
    const outOfTime = () => startRunBudget(Date.now() - UPSTREAM_BUDGET_MILLIS - 1);

    // A request with no time left is opened to celestrak.org and aborted at
    // once: a connection to them that was never going to be answered.
    it("starts no request with no time left, leaving a closed breaker closed", async () => {
      outOfTime();
      const net = network(200, groups);

      const result = await run(store, net.alerting, config, now);

      expect(net.requests).toEqual([]);
      expect(result.error).toContain(`did not ask ${config.stationsUrl}: no time left in the run`);
      expect(await readBreaker(store, CELESTRAK_SOURCE)).toBeNull();
      expect((await health(store)).state).toBe("failing");
    });

    // Checked before the attempt is written: a run out of time must not spend
    // the two-day retry without sending it.
    it("keeps the two-day retry for a run with time to send it", async () => {
      await run(store, network(503).alerting, config, () => new Date("2026-08-20T18:00:00Z"));
      outOfTime();
      const net = network(200, groups);

      const result = await run(store, net.alerting, config, now);

      expect(net.requests).toEqual([]);
      expect(result.error).toContain("no time left in the run");
      expect(await readBreaker(store, CELESTRAK_SOURCE)).toEqual(
        expect.not.objectContaining({ attempted_at: expect.anything() }),
      );
      expect(net.pushes.map((push) => push.title)).not.toContain(
        "Gloaming: celestrak breaker trying again",
      );

      clearRunBudget();
      const later = network(200, groups);
      await run(store, later.alerting, config, now);
      expect(later.requests).toHaveLength(3);
    });

    it("puts a time limit on every request", async () => {
      const unlimited: string[] = [];
      const fetcher = (async (url: RequestInfo | URL, init?: RequestInit) => {
        if (!(init?.signal instanceof AbortSignal)) unlimited.push(String(url));
        return String(url).includes("ntfy") ? new Response("ok") : new Response("", { status: 503 });
      }) as unknown as typeof fetch;

      await run(store, { ...network(200).alerting, fetch: fetcher }, config, now);

      expect(unlimited).toEqual([]);
    });
  });

  /**
   * A trip that is never stored is no trip: the next run finds no flag and
   * asks CelesTrak again, which is the one thing the breaker exists to stop.
   * Every R2 operation now has ten seconds, so one slow write was enough.
   */
  describe("a trip that cannot be written", () => {
    /** The bucket, refusing the writes of the breaker flag that [refuse] picks, counted from 1. */
    class RefusingStore extends MemoryStore {
      flagWrites = 0;

      constructor(public refuse: (write: number) => boolean) {
        super();
      }

      override async put(key: string, body: string, options: PutOptions = {}): Promise<void> {
        if (key === breakerKey(CELESTRAK_SOURCE)) {
          this.flagWrites += 1;
          if (this.refuse(this.flagWrites)) {
            throw new Error(`R2 PUT ${key} could not be sent: The operation was aborted due to timeout`);
          }
        }
        await super.put(key, body, options);
      }
    }

    it("is written again at once, and the trip is stored", async () => {
      const refusing = new RefusingStore((write) => write === 1);
      const net = network(503);

      const result = await run(refusing, net.alerting, config, now);

      expect(await readBreaker(refusing, CELESTRAK_SOURCE)).toMatchObject({
        status: 503,
        tripped_at: "2026-08-22T18:00:00.000Z",
      });
      expect(result.error).toContain("celestrak breaker tripped");
      expect(net.pushes.map((push) => push.title)).toContain("Gloaming: celestrak breaker tripped");
    });

    it("fails the run saying the next run will ask again, and pushes that", async () => {
      const refusing = new RefusingStore(() => true);
      const net = network(503);

      const result = await run(refusing, net.alerting, config, now);

      expect(refusing.flagWrites).toBe(3);
      expect(await readBreaker(refusing, CELESTRAK_SOURCE)).toBeNull();
      expect(result.published).toBe(false);
      expect(result.error).toContain("celestrak breaker could not be recorded");
      expect(result.error).toContain("HTTP 503");
      expect(result.error).toContain("the next run will ask celestrak.org again");
      expect(result.error).toContain("The operation was aborted due to timeout");
      const push = net.pushes.find(
        (p) => p.title === "Gloaming: celestrak breaker could not be recorded",
      );
      expect(push?.body).toContain("the next run will ask celestrak.org again");
      expect(net.requests).toHaveLength(1);
    });

    // On the two-day retry the attempt is written before the request goes
    // out, so the stored flag already holds for two more days: what is lost
    // is only what came back this time, and the message must not say more.
    it("says the earlier trip stands when a refused retry cannot be written", async () => {
      const refusing = new RefusingStore(() => false);
      await run(refusing, network(503).alerting, config, () => new Date("2026-08-20T18:00:00Z"));
      refusing.flagWrites = 0;
      // The first write is the attempt, before the request; every one after is refused.
      refusing.refuse = (write) => write > 1;
      const net = network(404);

      const result = await run(refusing, net.alerting, config, now);

      expect(net.requests).toHaveLength(1);
      expect(result.error).toContain("celestrak breaker could not be recorded");
      expect(result.error).toContain("HTTP 404");
      expect(result.error).not.toContain("will ask celestrak.org again");
      expect(result.error).toContain("2026-08-24T18:00:00.000Z");
      expect(await readBreaker(refusing, CELESTRAK_SOURCE)).toMatchObject({
        status: 503,
        attempted_at: "2026-08-22T18:00:00.000Z",
      });
    });
  });

  it("says in the trip alert when the breaker will clear itself", async () => {
    const net = network(503);

    await run(store, net.alerting, config, now);

    expect(net.pushes[0]!.body).toContain("2026-08-24T18:00:00.000Z");
  });

  it("says so when a failing source starts publishing again", async () => {
    await run(store, network(500).alerting, config, now);
    store.objects.delete(breakerKey(CELESTRAK_SOURCE)); // the manual reset

    const net = network(200, groups);
    await run(store, net.alerting, config, now);

    expect(net.pushes.map((p) => p.title)).toContain("Gloaming: celestrak recovered");
    expect((await health(store)).state).toBe("ok");
  });

  /**
   * The last point at which a nested reason can reach a human. An error that
   * carries its detail in `cause` - which is how Node reports every network
   * fault, and how anything wrapping one passes it on - would otherwise be
   * recorded as whatever bare sentence sat on top of it.
   */
  it("records the reason under an error, not just the top of it", async () => {
    const broken: ObjectStore = {
      get: async () => null,
      put: async () => {
        throw new Error("R2 PUT failed", { cause: new Error("the signing key was rejected") });
      },
      delete: async () => {},
    };
    const net = network(200, groups);

    const result = await run(broken, net.alerting, config, now);

    expect(result.error).toContain("the signing key was rejected");
  });

  /**
   * A run can fail *because* R2 is unreachable, in which case writing the
   * health record fails too. The original problem is the one a human needs to
   * read; losing it behind a complaint about bookkeeping would send them
   * looking in the wrong place.
   */
  it("still reports the original failure when it cannot record it", async () => {
    const broken: ObjectStore = {
      get: async () => {
        throw new Error("R2 GET returned 400");
      },
      put: async () => {
        throw new Error("R2 PUT returned 400");
      },
      delete: async () => {
        throw new Error("R2 DELETE returned 400");
      },
    };
    const net = network(200, groups);

    const result = await run(broken, net.alerting, config, now);

    expect(result.published).toBe(false);
    expect(result.error).toContain("R2 GET returned 400");
    expect(result.error).toContain("could not be written either");
    // And it got nowhere near CelesTrak. The breaker flag is read before
    // anything leaves for them, so a run that cannot reach R2 - or cannot even
    // sign the request - has spent none of the two-hourly allowance and can be
    // retried straight away. That property is the difference between "fix it
    // and run again" and "fix it and wait two hours".
    expect(net.requests).toHaveLength(0);
  });

  /**
   * A refused connection is not a response, so it is not the signal the policy
   * is about. A transient network fault must not need a human before elements
   * can refresh again.
   *
   * The failure is thrown in the shape Node really throws it: the reason is
   * nested in `cause` and the message on top is the same `fetch failed` for
   * every network fault there is. Reported as it arrives it says nothing - not
   * which host, not what happened - and on the night CelesTrak went down that
   * was the whole of the health record.
   */
  it("says which URL could not be reached and why", async () => {
    const fetcher = (async (url: RequestInfo | URL) => {
      if (String(url).includes("ntfy")) return new Response("ok");
      throw new TypeError("fetch failed", {
        cause: Object.assign(new Error("connect ECONNREFUSED 104.168.149.178:443"), {
          code: "ECONNREFUSED",
        }),
      });
    }) as unknown as typeof fetch;

    const result = await run(
      store,
      { baseUrl: "https://ntfy.example", topic: "t", fetch: fetcher },
      config,
      now,
    );

    expect(result.error).toBe(
      `could not reach ${config.stationsUrl}: connect ECONNREFUSED 104.168.149.178:443`,
    );
    expect(await readBreaker(store, CELESTRAK_SOURCE)).toBeNull();
    expect((await health(store)).state).toBe("failing");
    // And the maintainer is told the same thing, rather than "fetch failed".
    expect((await health(store)).last_error).toContain("ECONNREFUSED");
  });

  /**
   * The supplemental list is asked for last, so a breaker already tripped by
   * one of the core groups stops it before it goes on the wire.
   */
  it("does not reach the supplemental list once the breaker has tripped", async () => {
    const net = network(404, groups);

    await run(store, net.alerting, config, now);

    expect(net.requests.some((r) => r.url.includes("supplemental"))).toBe(false);
  });

  /**
   * Trains are an addition; the elements the app needs to work are not. A
   * supplemental document whose format has moved should cost this cycle its
   * trains and nothing else - throwing would take the station down with it.
   */
  it("still publishes the elements when the supplemental list cannot be read", async () => {
    const net = network(200, { ...groups, starlink: "nothing like a CSV" });

    const result = await run(store, net.alerting, config, now);

    expect(result).toEqual({ published: true, satellites: 2, trains: 0 });
    expect((await health(store)).state).toBe("ok");
  });

  /**
   * The reason detection happens here at all. The Starlink group runs to
   * thousands of objects, and publishing it whole would put megabytes on every
   * device on every fetch; only the two ends of each train are needed to say
   * when the front rises and the back is clear.
   */
  it("publishes the two ends of a train and nothing in between", async () => {
    const net = network(200, groups);

    await run(store, net.alerting, config, now);

    const published = JSON.parse(store.objects.get("v1/sats.json")!.body);
    expect(published.trains).toEqual([
      { launch: "2026-123", members: 8, lead: 101007, tail: 101000 },
    ]);
    // The six between the ends are not published, and neither is the rest of
    // the group. Well inside a few kilobytes for the whole document.
    expect(store.objects.get("v1/sats.json")!.body.length).toBeLessThan(4096);
  });

  /**
   * CelesTrak answers 403 to a second download of a list that has not changed
   * since the first, and any refusal trips the breaker for two days. The
   * Starlink list changes on a schedule of its own, so asking for it on every
   * two-hourly run met that refusal again and again. CelesTrak publishes a
   * directory saying when each supplemental file last changed, for exactly
   * this, so the list is asked for only when the directory says it has.
   */
  describe("asking the directory before the supplemental list", () => {
    const DIRECTORY_URL = "https://celestrak.org/NORAD/elements/supplemental/jsonDir.php";
    const asking = { ...config, supplementalDirectoryUrl: DIRECTORY_URL };
    const directory = (mtime: string) =>
      JSON.stringify([
        { FILE_NAME: "oneweb.csv", FILE_SIZE: 103272, FILE_MTIME: "2026 Aug 22 19:59:00 UTC" },
        { FILE_NAME: "starlink.csv", FILE_SIZE: 1810519, FILE_MTIME: mtime },
      ]);

    /** As [perGroup], with the directory answered separately from the list. */
    function withDirectory(answer: { status?: number; body: string }, starlinkStatus = 200) {
      const requests: string[] = [];
      const pushes: { title: string; body: string }[] = [];
      const fetcher = (async (url: RequestInfo | URL, init?: RequestInit) => {
        const target = String(url);
        if (target.includes("ntfy")) {
          pushes.push({
            title: new Headers(init?.headers).get("Title") ?? "",
            body: String(init?.body ?? ""),
          });
          return new Response("ok");
        }
        requests.push(target);
        if (target === DIRECTORY_URL) {
          return new Response(answer.body, { status: answer.status ?? 200 });
        }
        if (target.includes("supplemental")) {
          return new Response(groups.starlink, { status: starlinkStatus });
        }
        return new Response(target.includes("stations") ? groups.stations : groups.visual);
      }) as unknown as typeof fetch;
      return {
        requests,
        pushes,
        alerting: { baseUrl: "https://ntfy.example", topic: "secret-topic", fetch: fetcher },
      };
    }

    const published = () =>
      JSON.parse(store.objects.get("v1/sats.json")!.body) as {
        updated: string;
        trains_read: string | null;
        trains: unknown[];
      };
    const later = () => new Date("2026-08-22T20:00:00Z");

    /** The list was read at 18:00; everything below happens at 20:00. */
    const readAtSix = () => run(store, network(200, groups).alerting, config, now);

    it("does not ask for the list when the directory says it has not changed", async () => {
      await readAtSix();
      const before = published();
      const net = withDirectory({ body: directory("2026 Aug 22 17:40:00 UTC") });

      const result = await run(store, net.alerting, asking, later);

      expect(net.requests).toEqual([config.stationsUrl, config.visualUrl, DIRECTORY_URL]);
      expect(result).toMatchObject({ published: true, trains: 1 });
      expect(result.error).toBeUndefined();
      const after = published();
      expect(after.updated).toBe("2026-08-22T20:00:00.000Z");
      expect(after.trains).toEqual(before.trains);
      // Still the time the list was really read, so the carry limit runs from then.
      expect(after.trains_read).toBe("2026-08-22T18:00:00.000Z");
      expect(await readBreaker(store, CELESTRAK_SOURCE)).toBeNull();
      expect((await health(store)).state).toBe("ok");
      expect(net.pushes).toEqual([]);
    });

    it("asks for the list when the directory says it has changed since", async () => {
      await readAtSix();
      const net = withDirectory({ body: directory("2026 Aug 22 19:30:00 UTC") });

      await run(store, net.alerting, asking, later);

      expect(net.requests).toEqual([
        config.stationsUrl,
        config.visualUrl,
        DIRECTORY_URL,
        config.starlinkUrl,
      ]);
      expect(published().trains_read).toBe("2026-08-22T20:00:00.000Z");
    });

    /**
     * A change stamped within minutes of the last read may be the very copy
     * that read took: the two clocks are not the same clock, and the file can
     * change between the directory being read and the list arriving. Asking
     * again on the strength of it is how to earn the 403, so it waits for the
     * next change.
     */
    it("does not ask for a change stamped around the time it last read the list", async () => {
      await readAtSix();
      const net = withDirectory({ body: directory("2026 Aug 22 18:03:00 UTC") });

      await run(store, net.alerting, asking, later);

      expect(net.requests).not.toContain(config.starlinkUrl);
      expect(published().trains_read).toBe("2026-08-22T18:00:00.000Z");
    });

    it("asks without the directory when it has never read the list", async () => {
      const net = withDirectory({ body: directory("2026 Aug 22 17:40:00 UTC") });

      await run(store, net.alerting, asking, later);

      expect(net.requests).toEqual([config.stationsUrl, config.visualUrl, config.starlinkUrl]);
      expect(published().trains).toHaveLength(1);
    });

    /**
     * Unable to tell is not a reason to ask. The list is left alone, the
     * stations go out with the trains already held, and the run is recorded
     * as failed so that somebody looks: but nothing was refused, so the
     * breaker stays closed and the next run asks the directory again.
     */
    it("does not ask on a guess when the directory cannot be read", async () => {
      await readAtSix();
      for (const body of ["<html>busy</html>", "[]", directory("yesterday")]) {
        const net = withDirectory({ body });

        const result = await run(store, net.alerting, asking, later);

        expect(net.requests).toEqual([config.stationsUrl, config.visualUrl, DIRECTORY_URL]);
        expect(result.published).toBe(true);
        expect(result.error).toContain("directory");
        expect(published().trains).toHaveLength(1);
        expect(await readBreaker(store, CELESTRAK_SOURCE)).toBeNull();
        expect((await health(store)).state).toBe("failing");
      }
    });

    it("treats a refused directory as any other refusal, with the stations still published", async () => {
      await readAtSix();
      const net = withDirectory({ status: 503, body: "" });

      const result = await run(store, net.alerting, asking, later);

      expect(net.requests).toEqual([config.stationsUrl, config.visualUrl, DIRECTORY_URL]);
      expect(result.published).toBe(true);
      expect(result.error).toContain("HTTP 503");
      expect(await readBreaker(store, CELESTRAK_SOURCE)).toMatchObject({
        status: 503,
        url: DIRECTORY_URL,
      });
      expect(published().updated).toBe("2026-08-22T20:00:00.000Z");
    });

    /**
     * Not knowing when the list was last read is not the same as never having
     * read it. A read of the published document that fails - R2 slow, or the
     * document damaged - used to be taken for "never", and the list was then
     * asked for with no directory consulted: the blind request this whole
     * arrangement exists to prevent, and a 403 with two days behind it.
     * Nothing is asked of CelesTrak at all, and what is published is left be.
     */
    it("asks nothing of CelesTrak when the published document cannot be read", async () => {
      await readAtSix();
      const before = store.objects.get("v1/sats.json")!.body;
      const flaky = Object.create(store) as MemoryStore;
      flaky.get = async (key: string) => {
        if (key === "v1/sats.json") throw new Error("R2 GET v1/sats.json could not be sent: timeout");
        return store.get(key);
      };
      const net = withDirectory({ body: directory("2026 Aug 22 17:40:00 UTC") });

      const result = await run(flaky, net.alerting, asking, later);

      expect(net.requests).toEqual([]);
      expect(result.published).toBe(false);
      expect(result.error).toContain("could not be read");
      expect(store.objects.get("v1/sats.json")!.body).toBe(before);
      expect(await readBreaker(store, CELESTRAK_SOURCE)).toBeNull();
    });

    /**
     * A damaged document is different: there is nothing in it to protect, and
     * a fetcher that would not replace it could never mend it. It is replaced,
     * with the list counted as read at this moment, so that the next request
     * for it waits for the directory to show a change after now. The one thing
     * it must not do is conclude the list was never read, and ask.
     */
    it("replaces a damaged document without asking for the list on a guess", async () => {
      for (const body of ["null", "[]", "42", "{not json"]) {
        store.objects.set("v1/sats.json", { body, options: {} });
        const net = withDirectory({ body: directory("2026 Aug 22 17:40:00 UTC") });

        const result = await run(store, net.alerting, asking, later);

        expect(net.requests).toEqual([config.stationsUrl, config.visualUrl, DIRECTORY_URL]);
        expect(result).toMatchObject({ published: true, trains: 0 });
        expect(published().trains_read).toBe("2026-08-22T20:00:00.000Z");
      }

      // And the run after it asks only once the directory shows a later change.
      const next = () => new Date("2026-08-22T22:00:00Z");
      const unchanged = withDirectory({ body: directory("2026 Aug 22 19:50:00 UTC") });
      await run(store, unchanged.alerting, asking, next);
      expect(unchanged.requests).not.toContain(config.starlinkUrl);

      const changed = withDirectory({ body: directory("2026 Aug 22 21:30:00 UTC") });
      await run(store, changed.alerting, asking, next);
      expect(changed.requests).toContain(config.starlinkUrl);
    });

    /**
     * A document that is there, and whole, but says nothing usable about when
     * the list was read. It was still published by a run of this fetcher, and
     * a `trains_read` of null is written by exactly the run whose request for
     * the list was refused - which is proof the list had been downloaded from
     * this address. None of these is "never read", and none may ask blind.
     */
    it("does not ask blind when a document is there with no usable stamp", async () => {
      const stampless = [
        { satellites: [], trains: [] },
        { updated: 5, satellites: [], trains: [] },
        { trains_read: "garbage", satellites: [], trains: [] },
        { trains_read: null, updated: "2026-08-22T18:00:00.000Z", satellites: [], trains: [] },
        {},
      ];
      for (const document of stampless) {
        store.objects.set("v1/sats.json", { body: JSON.stringify(document), options: {} });
        const net = withDirectory({ body: directory("2026 Aug 22 17:40:00 UTC") });

        const result = await run(store, net.alerting, asking, later);

        expect(net.requests, JSON.stringify(document)).toEqual([
          config.stationsUrl,
          config.visualUrl,
          DIRECTORY_URL,
        ]);
        expect(result.published).toBe(true);
        expect(typeof published().trains_read).toBe("string");
      }
    });

    /** With only `updated` to go by, that is when the list counts as read. */
    it("measures from when the document was published where that is all it says", async () => {
      const document = { trains_read: null, updated: "2026-08-22T18:00:00.000Z", satellites: [], trains: [] };
      store.objects.set("v1/sats.json", { body: JSON.stringify(document), options: {} });
      const net = withDirectory({ body: directory("2026 Aug 22 19:30:00 UTC") });

      await run(store, net.alerting, asking, later);

      expect(net.requests).toContain(config.starlinkUrl);
    });

    /**
     * The list is 1.8 megabytes and asked for last. Started with seconds left
     * it is cut off part way, quite possibly after CelesTrak has counted it as
     * downloaded: the fetcher then has no trains and no record of having read
     * it, asks again next run, and is refused.
     */
    it("does not start on the list without time to finish it", async () => {
      await readAtSix();
      startRunBudget(Date.now() - UPSTREAM_BUDGET_MILLIS + 5_000);
      try {
        const net = withDirectory({ body: directory("2026 Aug 22 19:30:00 UTC") });

        const result = await run(store, net.alerting, asking, later);

        expect(net.requests).toEqual([config.stationsUrl, config.visualUrl, DIRECTORY_URL]);
        expect(result.published).toBe(true);
        expect(result.error).toContain("too little time left");
        expect(await readBreaker(store, CELESTRAK_SOURCE)).toBeNull();
        expect(published().trains_read).toBe("2026-08-22T18:00:00.000Z");
      } finally {
        clearRunBudget();
      }
    });

    it("drops trains the list has not refreshed for longer than they keep", async () => {
      await readAtSix();
      const muchLater = () => new Date("2026-08-23T07:00:00Z");
      const net = withDirectory({ body: directory("2026 Aug 22 17:40:00 UTC") });

      const result = await run(store, net.alerting, asking, muchLater);

      expect(net.requests).not.toContain(config.starlinkUrl);
      expect(result).toMatchObject({ published: true, trains: 0 });
      expect(result.error).toBeUndefined();
    });
  });

  /**
   * The supplemental list is asked for last, so by the time it is refused the
   * two documents the app actually needs are already in hand. CelesTrak
   * answers 403 when nothing has changed since the last download, which is
   * exactly what a list refreshed on its own schedule will often say.
   */
  describe("when the supplemental list is refused", () => {
    const fresh = {
      stations: `${HEADER}\n${row("ISS FRESH", 25544)}\n`,
      visual: `${HEADER}\n${row("HST FRESH", 20580)}\n`,
    };
    const refused = { stations: 200, visual: 200, starlink: 403 } as const;

    const published = () =>
      JSON.parse(store.objects.get("v1/sats.json")!.body) as {
        updated: string;
        trains_read: string | null;
        satellites: { catalogue: number; name: string }[];
        trains: unknown[];
      };

    it("publishes the fresh groups with the trains it already had", async () => {
      await run(store, network(200, groups).alerting, config, now);
      const before = published();
      const later = () => new Date("2026-08-22T20:00:00Z");
      const net = perGroup(refused, fresh);

      const result = await run(store, net.alerting, config, later);

      const after = published();
      expect(after.updated).toBe("2026-08-22T20:00:00.000Z");
      expect(after.satellites.find((s) => s.catalogue === 25544)?.name).toBe("ISS FRESH");
      expect(after.satellites.find((s) => s.catalogue === 20580)?.name).toBe("HST FRESH");
      expect(after.trains).toEqual(before.trains);
      // The two ends, exactly as they were published before.
      for (const end of [101000, 101007]) {
        expect(after.satellites.find((s) => s.catalogue === end)).toEqual(
          before.satellites.find((s) => s.catalogue === end),
        );
      }
      expect(result).toMatchObject({ published: true, satellites: 4, trains: 1 });
    });

    it("still trips the breaker, records the failure and says so", async () => {
      await run(store, network(200, groups).alerting, config, now);
      const net = perGroup(refused, fresh);

      const result = await run(store, net.alerting, config, now);

      expect(result.error).toContain("HTTP 403");
      expect(await readBreaker(store, CELESTRAK_SOURCE)).toMatchObject({
        status: 403,
        url: config.starlinkUrl,
      });
      const recorded = await health(store);
      expect(recorded.state).toBe("failing");
      expect(recorded.last_error).toContain("HTTP 403");
      expect(net.pushes.map((p) => p.title)).toEqual([
        "Gloaming: celestrak breaker tripped",
        "Gloaming: celestrak is failing",
      ]);
      // And nothing extra went to CelesTrak to get there.
      expect(net.requests).toHaveLength(3);
    });

    it("publishes no trains when there is no previous document", async () => {
      const net = perGroup(refused, fresh);

      const result = await run(store, net.alerting, config, now);

      expect(result).toMatchObject({ published: true, satellites: 2, trains: 0 });
      expect(published().trains).toEqual([]);
    });

    it("publishes no trains when the previous document cannot be read", async () => {
      await store.put("v1/sats.json", "not json at all");
      const net = perGroup(refused, fresh);

      const result = await run(store, net.alerting, config, now);

      expect(result).toMatchObject({ published: true, satellites: 2, trains: 0 });
    });

    /**
     * Train elements go stale within hours, and a carried train keeps the
     * stamp of the run that actually read it, so it cannot be carried for
     * ever on the back of fresh station elements.
     */
    it("carries trains read less than twelve hours ago", async () => {
      await run(store, network(200, groups).alerting, config, now);

      await run(
        store,
        perGroup(refused, fresh).alerting,
        config,
        () => new Date("2026-08-23T05:59:59.999Z"),
      );

      expect(published().trains).toHaveLength(1);
      expect(published().trains_read).toBe("2026-08-22T18:00:00.000Z");
    });

    it("drops trains read twelve hours ago or more", async () => {
      await run(store, network(200, groups).alerting, config, now);

      const result = await run(
        store,
        perGroup(refused, fresh).alerting,
        config,
        () => new Date("2026-08-23T06:00:00.000Z"),
      );

      expect(published().trains).toEqual([]);
      expect(published().satellites.map((s) => s.catalogue)).toEqual([20580, 25544]);
      expect(result).toMatchObject({ published: true, trains: 0 });
    });

    /** Today's documents have no stamp; their trains were read when they were published. */
    it("counts a document without a trains stamp as read when it was published", async () => {
      await run(store, network(200, groups).alerting, config, now);
      const { trains_read: _stamp, ...unstamped } = published();
      await store.put("v1/sats.json", JSON.stringify(unstamped));

      await run(
        store,
        perGroup(refused, fresh).alerting,
        config,
        () => new Date("2026-08-23T05:00:00Z"),
      );
      expect(published().trains).toHaveLength(1);
      expect(published().trains_read).toBe("2026-08-22T18:00:00.000Z");

      await run(
        store,
        perGroup(refused, fresh).alerting,
        config,
        () => new Date("2026-08-25T06:00:00Z"),
      );
      expect(published().trains).toEqual([]);
    });
  });

  it("stamps the trains with the run that read them", async () => {
    await run(store, network(200, groups).alerting, config, now);

    const document = JSON.parse(store.objects.get("v1/sats.json")!.body);
    expect(document.trains_read).toBe("2026-08-22T18:00:00.000Z");
  });
});
