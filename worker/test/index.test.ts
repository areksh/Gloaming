import { env } from "cloudflare:workers";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { Health } from "../src/health";
import { AURORAWATCH_CRON, SWPC_CRON } from "../src/crons";
import worker from "../src/index";
import wranglerConfig from "../wrangler.jsonc?raw";
import appEndpoints from "../../app/src/main/java/sh/arek/gloaming/data/GloamingEndpoints.kt?raw";
import { toPem } from "../src/manifest";

/**
 * The scheduled handler, as the runtime actually calls it.
 *
 * The pipelines are covered in their own file; what is only reachable from here
 * is the failure wiring - whether a source that breaks is recorded and pushed
 * to a human, and whether one broken thing takes the others down with it. That
 * is exactly the class of bug `health.json` exists to catch, so it must not be
 * possible for the catcher itself to fail silently.
 */
describe("scheduled", () => {
  const SWPC_CRON = "*/5 * * * *";

  function controller(cron: string): ScheduledController {
    return { cron, scheduledTime: Date.now(), noRetry: () => {} } as ScheduledController;
  }

  const context = {
    waitUntil: () => {},
    passThroughOnException: () => {},
  } as unknown as ExecutionContext;

  /**
   * Upstreams pointed at a dead local port, and no ntfy topic: this exercises
   * the failure wiring, and it must not depend on - or reach - a network.
   */
  const offline = {
    SWPC_OVATION_URL: "http://127.0.0.1:1/ovation",
    SWPC_KP_URL: "http://127.0.0.1:1/kp",
    SWPC_SOLAR_WIND_MAG_URL: "http://127.0.0.1:1/mag",
    SWPC_SOLAR_WIND_SPEED_URL: "http://127.0.0.1:1/speed",
    AURORAWATCH_STATUS_URL: "http://127.0.0.1:1/status.xml",
    NTFY_TOPIC: "",
  };

  async function readHealthDocument(e: Env): Promise<Health> {
    const stored = await e.DATA.get("v1/health.json");
    if (stored === null) {
      throw new Error("health.json was not published");
    }
    return JSON.parse(await stored.text()) as Health;
  }

  /**
   * Signing is the one step that runs before any source and outside all of
   * them, so a bad key used to abort the whole invocation before anything was
   * recorded - the single failure most likely to go unnoticed, because the
   * channel built to report it never ran.
   */
  it("records a manifest signing failure instead of failing silently", async () => {
    const broken = { ...env, ...offline, MANIFEST_SIGNING_KEY: "not a pem" } as unknown as Env;

    await expect(worker.scheduled(controller(SWPC_CRON), broken, context)).rejects.toThrow();

    const health = await readHealthDocument(broken);
    expect(health.sources.manifest?.state).toBe("failing");
    expect(health.sources.manifest?.last_error).toContain("PKCS8");
  });

  /**
   * The failure a scheduled job actually hits: nothing answers. There is no
   * status code and no body to fall back on, so unless the reason underneath
   * is read out, `health.json` and the maintainer's phone get the runtime's
   * generic wrapper and nothing else - not even which upstream it was.
   */
  it("records which upstream could not be reached, and why", async () => {
    const broken = { ...env, ...offline } as unknown as Env;

    await expect(worker.scheduled(controller(SWPC_CRON), broken, context)).rejects.toThrow();

    const recorded = (await readHealthDocument(broken)).sources.swpc?.last_error ?? "";
    expect(recorded).toContain("http://127.0.0.1:1/ovation");
    expect(recorded.length).toBeGreaterThan("fetch failed".length);
  });

  /**
   * One broken thing must not take the others with it. The grid is what
   * answers "is there aurora here"; a manifest that cannot be signed is
   * survivable for a cycle, because the app keeps polling the endpoints it
   * already has.
   */
  /**
   * Both crons fire in the same minute and both may republish a changed
   * manifest. Stamping from each invocation's own clock let their bodies
   * differ by a second; the scheduled time is the one thing they share.
   */
  it("stamps the manifest from the scheduled time, not the clock", async () => {
    const pair = (await crypto.subtle.generateKey({ name: "Ed25519" }, true, [
      "sign",
      "verify",
    ])) as CryptoKeyPair;
    const pkcs8 = new Uint8Array(
      (await crypto.subtle.exportKey("pkcs8", pair.privateKey)) as ArrayBuffer,
    );
    const raw = new Uint8Array((await crypto.subtle.exportKey("raw", pair.publicKey)) as ArrayBuffer);
    const keyed = {
      ...env,
      ...offline,
      MANIFEST_SIGNING_KEY: toPem(pkcs8),
      MANIFEST_PUBLIC_KEY: [...raw].map((byte) => byte.toString(16).padStart(2, "0")).join(""),
    } as unknown as Env;
    await keyed.DATA.delete(["v1/index.json", "v1/index.json.sig"]);
    const scheduledTime = Date.parse("2026-08-22T09:15:00Z");

    await expect(
      worker.scheduled(
        { cron: SWPC_CRON, scheduledTime, noRetry: () => {} } as ScheduledController,
        keyed,
        context,
      ),
    ).rejects.toThrow();

    const manifest = JSON.parse(await (await keyed.DATA.get("v1/index.json"))!.text());
    expect(manifest.issued_at).toBe(scheduledTime / 1000);
  });

  it("still refreshes the data when the manifest cannot be signed", async () => {
    const broken = { ...env, ...offline, MANIFEST_SIGNING_KEY: "not a pem" } as unknown as Env;

    await expect(worker.scheduled(controller(SWPC_CRON), broken, context)).rejects.toThrow();

    const health = await readHealthDocument(broken);
    expect(health.sources.swpc).toBeDefined();
  });
});

/**
 * Each cron drives one source, and the mapping lives in a switch that the
 * configuration cannot see. A schedule added to `wrangler.jsonc` without a
 * branch here would fire on time and do nothing at all - worse, it would throw
 * before any source ran and leave no trace in `health.json`.
 */
describe("cron routing", () => {
  const context = {
    waitUntil: () => {},
    passThroughOnException: () => {},
  } as unknown as ExecutionContext;

  /**
   * JSON with comments, made plain JSON. Comments are dropped only outside
   * strings, because the configuration's URLs contain `//`.
   */
  function stripComments(jsonc: string): string {
    let out = "";
    let inString = false;
    for (let i = 0; i < jsonc.length; i += 1) {
      const c = jsonc[i]!;
      if (inString) {
        out += c;
        if (c === "\\") {
          out += jsonc[i + 1] ?? "";
          i += 1;
        } else if (c === '"') {
          inString = false;
        }
      } else if (c === '"') {
        inString = true;
        out += c;
      } else if (c === "/" && jsonc[i + 1] === "/") {
        while (i < jsonc.length && jsonc[i] !== "\n") i += 1;
        out += "\n";
      } else if (c === "/" && jsonc[i + 1] === "*") {
        i = jsonc.indexOf("*/", i + 2) + 1;
      } else {
        out += c;
      }
    }
    return out;
  }

  /**
   * The handler looks the schedule up before doing anything, so the two lists
   * must agree to the byte. A difference fires on time and does nothing, which
   * is how issue 10 looked from outside.
   */
  it("handles exactly the schedules wrangler.jsonc registers", () => {
    const config = JSON.parse(stripComments(wranglerConfig)) as {
      triggers: { crons: string[] };
    };

    expect([...config.triggers.crons].sort()).toEqual([AURORAWATCH_CRON, SWPC_CRON].sort());
  });

  /**
   * The key the Worker checks its signatures against has to be the key the
   * app checks them against, or the check is of nothing. The app's is a
   * constant in the APK's source; this reads it from there.
   */
  it("checks signatures against the key compiled into the app", () => {
    const config = JSON.parse(stripComments(wranglerConfig)) as {
      vars: { MANIFEST_PUBLIC_KEY?: string };
    };
    const inTheApp = /MANIFEST_PUBLIC_KEY: ByteArray =\s*"([0-9a-f]{64})"/.exec(appEndpoints)?.[1];

    expect(inTheApp).toBeDefined();
    expect(config.vars.MANIFEST_PUBLIC_KEY).toBe(inTheApp);
  });

  it("refuses a schedule it has no handler for", async () => {
    const controller = {
      cron: "* * * * *",
      scheduledTime: Date.now(),
      noRetry: () => {},
    } as ScheduledController;

    await expect(worker.scheduled(controller, env, context)).rejects.toThrow(/No handler/);
  });

  /**
   * The throw used to come before anything was recorded, so a schedule the
   * handler did not know looked exactly like a schedule that never fired:
   * nothing in `health.json`, nothing on the maintainer's phone.
   */
  it("records and reports a schedule it has no handler for", async () => {
    await env.DATA.delete(["internal/health/schedule.json", "internal/alerted/schedule.json"]);
    const titles: string[] = [];
    vi.spyOn(globalThis, "fetch").mockImplementation(async (_input, init) => {
      titles.push(new Headers(init?.headers).get("Title") ?? "");
      return new Response("ok");
    });
    const alerting = {
      ...env,
      NTFY_BASE_URL: "https://ntfy.example",
      NTFY_TOPIC: "topic",
    } as unknown as Env;

    await expect(
      worker.scheduled(
        { cron: "*/7 * * * *", scheduledTime: Date.now(), noRetry: () => {} } as ScheduledController,
        alerting,
        context,
      ),
    ).rejects.toThrow(/No handler/);
    vi.restoreAllMocks();

    const stored = await env.DATA.get("v1/health.json");
    const health = JSON.parse(await stored!.text()) as Health;
    expect(health.sources.schedule?.state).toBe("failing");
    expect(health.sources.schedule?.last_error).toContain("*/7 * * * *");
    expect(titles).toContain("Gloaming: schedule is failing");
  });

  /**
   * A recognised cron does not clear it at once: the likeliest drift is one
   * trigger without a handler while the others go on firing, and clearing on
   * each of theirs would push "failing" and "recovered" in turn for ever.
   */
  it("calls the schedule fixed a day after the last unrecognised one", async () => {
    await env.DATA.delete(["internal/health/schedule.json", "internal/alerted/schedule.json"]);
    const quiet = { ...env, NTFY_TOPIC: "", SWPC_OVATION_URL: "http://127.0.0.1:1/o" } as unknown as Env;
    const at = (cron: string, offsetMillis: number) =>
      ({ cron, scheduledTime: Date.now() + offsetMillis, noRetry: () => {} }) as ScheduledController;
    const state = async () =>
      (JSON.parse(await (await env.DATA.get("internal/health/schedule.json"))!.text()) as {
        state: string;
      }).state;

    await worker.scheduled(at("*/7 * * * *", 0), quiet, context).catch(() => {});
    await worker.scheduled(at(SWPC_CRON, 60 * 60 * 1000), quiet, context).catch(() => {});
    expect(await state()).toBe("failing");

    await worker.scheduled(at(SWPC_CRON, 25 * 60 * 60 * 1000), quiet, context).catch(() => {});
    expect(await state()).toBe("ok");
  });
});

/**
 * The bucket itself failing. ntfy does not depend on R2, so a Worker that
 * cannot record anything can still say so - but recording ran outside every
 * guard, so the first failed read threw out of the invocation before any push
 * was made, and the one channel left was never used.
 */
describe("when the health record cannot be written", () => {
  const AURORAWATCH_CRON = "*/3 * * * *";
  const SWPC_CRON = "*/5 * * * *";

  const context = {
    waitUntil: () => {},
    passThroughOnException: () => {},
  } as unknown as ExecutionContext;

  afterEach(() => {
    vi.restoreAllMocks();
  });

  /** The bucket, refusing every read and write of a health record. */
  function failingHealth(bucket: R2Bucket): R2Bucket {
    return new Proxy(bucket, {
      get(target, property) {
        const value = Reflect.get(target, property, target) as unknown;
        if (typeof value !== "function") return value;
        return (key: unknown, ...rest: unknown[]) => {
          if (typeof key === "string" && key.startsWith("internal/health/")) {
            throw new Error(`R2 refused ${String(property)} ${key}`);
          }
          return (value as (...a: unknown[]) => unknown).call(target, key, ...rest);
        };
      },
    });
  }

  /** ntfy answering, every upstream unreachable, and a record of every push. */
  function network() {
    const pushes: { title: string; body: string }[] = [];
    vi.spyOn(globalThis, "fetch").mockImplementation(async (input, init) => {
      const url = String(input instanceof Request ? input.url : input);
      if (url.startsWith("https://ntfy.example/")) {
        pushes.push({
          title: new Headers(init?.headers).get("Title") ?? "",
          body: String(init?.body ?? ""),
        });
        return new Response("ok");
      }
      throw new Error(`unreachable: ${url}`);
    });
    return pushes;
  }

  const broken = () =>
    ({
      ...env,
      AURORAWATCH_STATUS_URL: "http://127.0.0.1:1/status.xml",
      SWPC_OVATION_URL: "http://127.0.0.1:1/ovation",
      NTFY_BASE_URL: "https://ntfy.example",
      NTFY_TOPIC: "topic",
      DATA: failingHealth(env.DATA),
    }) as unknown as Env;

  const at = (cron: string, iso: string) =>
    ({ cron, scheduledTime: Date.parse(iso), noRetry: () => {} }) as ScheduledController;

  it("tells the maintainer", async () => {
    const pushes = network();

    await expect(
      worker.scheduled(at(AURORAWATCH_CRON, "2026-08-22T09:00:00Z"), broken(), context),
    ).rejects.toThrow();

    expect(pushes).toHaveLength(1);
    expect(pushes[0]!.title).toBe("Gloaming: health could not be recorded");
    expect(pushes[0]!.body).toContain("R2 refused get internal/health/");
    expect(pushes[0]!.body).toContain("aurorawatch");
  });

  /**
   * Nothing can be stored while the bucket is down, so the limit is read off
   * the schedule: each cron speaks at one minute of the hour, half an hour
   * apart, so there is one push every thirty minutes between them, and still
   * one an hour if either cron stops firing.
   */
  it("says so once each half hour across both crons, not on every run", async () => {
    const pushes = network();
    const runs: [string, string][] = [
      [AURORAWATCH_CRON, "2026-08-22T09:00:00Z"],
      [SWPC_CRON, "2026-08-22T09:00:00Z"],
      [AURORAWATCH_CRON, "2026-08-22T09:03:00Z"],
      [SWPC_CRON, "2026-08-22T09:05:00Z"],
      [AURORAWATCH_CRON, "2026-08-22T09:30:00Z"],
      [SWPC_CRON, "2026-08-22T09:30:00Z"],
      [AURORAWATCH_CRON, "2026-08-22T09:57:00Z"],
    ];

    for (const [cron, iso] of runs) {
      await worker.scheduled(at(cron, iso), broken(), context).catch(() => {});
    }

    // One at 09:00 from the UK cron and one at 09:30 from SWPC; each names the
    // manifest step and its own source.
    expect(pushes.map((push) => push.body)).toEqual([
      expect.stringContaining("aurorawatch: failed"),
      expect.stringContaining("swpc: failed"),
    ]);
  });
});

/**
 * A "source is failing" alert used to be sent only on the transition into
 * failure, with nothing checking that ntfy took it. A 429 at that moment lost
 * it for good, and the source could then fail for days unannounced.
 */
describe("a failing alert ntfy did not accept", () => {
  const SWPC_CRON = "*/5 * * * *";
  const context = {
    waitUntil: () => {},
    passThroughOnException: () => {},
  } as unknown as ExecutionContext;

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it("is sent again on the next run, and only until it is accepted", async () => {
    const offline = {
      ...env,
      SWPC_OVATION_URL: "http://127.0.0.1:1/ovation",
      NTFY_BASE_URL: "https://ntfy.example",
      NTFY_TOPIC: "topic",
    } as unknown as Env;
    await env.DATA.delete(["internal/health/swpc.json", "internal/alerted/swpc.json"]);

    const offered: { title: string; accepted: boolean }[] = [];
    let refuseNext = true;
    vi.spyOn(globalThis, "fetch").mockImplementation(async (input, init) => {
      const url = String(input instanceof Request ? input.url : input);
      if (!url.startsWith("https://ntfy.example/")) throw new Error(`unreachable: ${url}`);
      const title = new Headers(init?.headers).get("Title") ?? "";
      if (!title.includes("swpc")) return new Response("ok");
      const accepted = !refuseNext;
      refuseNext = false;
      offered.push({ title, accepted });
      return accepted ? new Response("ok") : new Response("rate limited", { status: 429 });
    });

    for (const minute of ["05", "10", "15"]) {
      const controller = {
        cron: SWPC_CRON,
        scheduledTime: Date.parse(`2026-08-22T09:${minute}:00Z`),
        noRetry: () => {},
      } as ScheduledController;
      await worker.scheduled(controller, offline, context).catch(() => {});
    }

    expect(offered).toEqual([
      { title: "Gloaming: swpc is failing", accepted: false },
      { title: "Gloaming: swpc is failing", accepted: true },
    ]);
  });
});

/**
 * `schedule` recovers only through the check a recognised cron makes while its
 * record is failing, and that record is ok from the moment the recovery is
 * recorded. So a "recovered" push ntfy refused was never made again, and the
 * latch it would have cleared stayed for good - saying the maintainer had
 * already been told, and silencing the next unrecognised schedule.
 */
describe("a schedule recovery ntfy did not accept", () => {
  const context = {
    waitUntil: () => {},
    passThroughOnException: () => {},
  } as unknown as ExecutionContext;

  afterEach(() => {
    vi.restoreAllMocks();
  });

  const alerting = {
    ...env,
    SWPC_OVATION_URL: "http://127.0.0.1:1/ovation",
    NTFY_BASE_URL: "https://ntfy.example",
    NTFY_TOPIC: "topic",
  } as unknown as Env;

  // From the clock, because the record's times are taken from it and the day
  // is counted from them.
  const start = Date.now();
  const hours = (n: number) => n * 60 * 60 * 1000;
  const at = (cron: string, offsetMillis: number) =>
    ({ cron, scheduledTime: start + offsetMillis, noRetry: () => {} }) as ScheduledController;

  /** ntfy, refusing the pushes [refuse] picks, and a record of every schedule push. */
  function ntfy(refuse: (title: string, offeredBefore: number) => boolean) {
    const offered: { title: string; accepted: boolean }[] = [];
    vi.spyOn(globalThis, "fetch").mockImplementation(async (input, init) => {
      const url = String(input instanceof Request ? input.url : input);
      if (!url.startsWith("https://ntfy.example/")) throw new Error(`unreachable: ${url}`);
      const title = new Headers(init?.headers).get("Title") ?? "";
      if (!title.includes("schedule")) return new Response("ok");
      const before = offered.filter((push) => push.title === title).length;
      const accepted = !refuse(title, before);
      offered.push({ title, accepted });
      return accepted ? new Response("ok") : new Response("rate limited", { status: 429 });
    });
    return offered;
  }

  async function run(controller: ScheduledController) {
    await worker.scheduled(controller, alerting, context).catch(() => {});
  }

  it("is made again until accepted, and the next unknown schedule is pushed", async () => {
    await env.DATA.delete(["internal/health/schedule.json", "internal/alerted/schedule.json"]);
    const offered = ntfy(
      (title, before) => title === "Gloaming: schedule recovered" && before === 0,
    );

    await run(at("*/7 * * * *", 0));
    await run(at(SWPC_CRON, hours(25)));
    await run(at(SWPC_CRON, hours(25) + 5 * 60 * 1000));
    await run(at(SWPC_CRON, hours(25) + 10 * 60 * 1000));
    await run(at("*/7 * * * *", hours(49)));

    expect(offered).toEqual([
      { title: "Gloaming: schedule is failing", accepted: true },
      { title: "Gloaming: schedule recovered", accepted: false },
      { title: "Gloaming: schedule recovered", accepted: true },
      { title: "Gloaming: schedule is failing", accepted: true },
    ]);
  });

  // However long ntfy goes on refusing the recovery, a schedule that fails
  // again is a new failure, and it is pushed.
  it("does not silence the next unknown schedule when it is never accepted", async () => {
    await env.DATA.delete(["internal/health/schedule.json", "internal/alerted/schedule.json"]);
    const offered = ntfy((title) => title === "Gloaming: schedule recovered");

    await run(at("*/7 * * * *", 0));
    await run(at(SWPC_CRON, hours(25)));
    await run(at(SWPC_CRON, hours(25) + 5 * 60 * 1000));
    await run(at("*/7 * * * *", hours(49)));

    expect(offered.map((push) => push.title)).toEqual([
      "Gloaming: schedule is failing",
      "Gloaming: schedule recovered",
      "Gloaming: schedule recovered",
      "Gloaming: schedule is failing",
    ]);
  });
});
