import { env } from "cloudflare:workers";
import { describe, expect, it } from "vitest";
import { toPem } from "../src/manifest";
import { GRID_LONGITUDES } from "../src/oval";
import { ensureManifest, refreshSpaceWeather, refreshUk } from "../src/pipeline";
import type { Status } from "../src/status";

function ovationBody(peak: number) {
  const coordinates: [number, number, number][] = [];
  for (let lon = 0; lon < GRID_LONGITUDES; lon++) {
    for (let lat = -90; lat <= 90; lat++) {
      coordinates.push([lon, lat, lon === 10 && lat === 60 ? peak : 0]);
    }
  }
  return {
    "Observation Time": "2026-08-04T21:26:00Z",
    "Forecast Time": "2026-08-04T22:32:00Z",
    "Data Format": "[Longitude, Latitude, Aurora]",
    coordinates,
  };
}

const AURORAWATCH_XML = `<?xml version='1.0' encoding='UTF-8'?>
<current_status api_version="0.2.5"><updated><datetime>2026-08-04T21:39:32+0000</datetime></updated><site_status project_id="project:SAMNET" site_id="site:SAMNET:CRK2" status_id="amber"/></current_status>`;

/** A fetch stub that answers by URL substring, and records what was asked for. */
function stubFetch(routes: Record<string, () => Response>) {
  const seen: string[] = [];
  const fetcher = async (input: RequestInfo | URL): Promise<Response> => {
    const url = String(input);
    seen.push(url);
    for (const [fragment, respond] of Object.entries(routes)) {
      if (url.includes(fragment)) {
        return respond();
      }
    }
    throw new Error(`unexpected fetch: ${url}`);
  };
  return { fetcher: fetcher as unknown as typeof fetch, seen };
}

function spaceRoutes(peak: number) {
  return {
    ovation_aurora_latest: () => Response.json(ovationBody(peak)),
    planetary_k_index: () =>
      Response.json([{ time_tag: "2026-08-04T21:36:00", kp_index: 4.33, estimated_kp: 4.33, kp: "4P" }]),
    "solar-wind-mag-field": () =>
      Response.json([{ bt: 10.85, bz_gsm: -8.36, time_tag: "2026-08-04T21:33:00Z" }]),
    "solar-wind-speed": () => Response.json([{ proton_speed: 406, time_tag: "2026-08-04T21:35:00Z" }]),
  };
}

async function readStatus(): Promise<Status> {
  const stored = await env.DATA.get("v1/status.json");
  if (stored === null) {
    throw new Error("status.json was not published");
  }
  return JSON.parse(await stored.text()) as Status;
}

const now = () => new Date("2026-08-04T21:40:00Z");

describe("refreshSpaceWeather", () => {
  it("publishes a gzipped grid and a status document referencing its ETag", async () => {
    const { fetcher } = stubFetch(spaceRoutes(73));

    await refreshSpaceWeather(env, { fetch: fetcher, now });

    const oval = await env.DATA.get("v1/oval.bin");
    expect(oval).not.toBeNull();
    // The packed grid is 65,160 bytes and almost all zeros, so it must
    // compress to a small fraction of that.
    expect(oval!.size).toBeLessThan(5000);

    // Compression is part of the payload, not an HTTP transfer encoding.
    // Declaring Content-Encoding lets the CDN inflate the object and serve the
    // full 65 KB, so the body is opaque gzip the client inflates itself and
    // carries no encoding header for anything to act on.
    expect(oval?.httpMetadata?.contentEncoding).toBeUndefined();
    const magic = new Uint8Array(await oval!.arrayBuffer()).slice(0, 2);
    expect([...magic]).toEqual([0x1f, 0x8b]);

    const status = await readStatus();
    // The device compares this against the ETag the CDN serves, which is the
    // quoted form.
    expect(status.oval_etag).toBe(oval?.httpEtag);
    expect(status.global_activity).toBe("high");
    expect(status.max_probability).toBe(73);
    expect(status.kp).toEqual({ value: 4.33, time: "2026-08-04T21:36:00" });
    expect(status.solar_wind?.bz).toBe(-8.36);
    expect(status.solar_wind?.speed).toBe(406);
    expect(status.generated).toBe("2026-08-04T21:40:00.000Z");
  });

  it("sends a User-Agent naming the app on every upstream request", async () => {
    const seenAgents: (string | null)[] = [];
    const fetcher = (async (input: RequestInfo | URL, init?: RequestInit) => {
      seenAgents.push(new Headers(init?.headers).get("User-Agent"));
      const url = String(input);
      for (const [fragment, respond] of Object.entries(spaceRoutes(10))) {
        if (url.includes(fragment)) return respond();
      }
      throw new Error(`unexpected fetch: ${url}`);
    }) as unknown as typeof fetch;

    await refreshSpaceWeather(env, { fetch: fetcher, now });

    expect(seenAgents.length).toBeGreaterThan(0);
    for (const agent of seenAgents) {
      expect(agent).toMatch(/Gloaming/);
    }
  });

  // A stalled upstream must not hold the invocation open indefinitely.
  it("puts a time limit on every upstream request", async () => {
    const unlimited: string[] = [];
    const routes = spaceRoutes(10);
    const fetcher = (async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (!(init?.signal instanceof AbortSignal)) unlimited.push(url);
      for (const [fragment, respond] of Object.entries(routes)) {
        if (url.includes(fragment)) return respond();
      }
      throw new Error(`unexpected fetch: ${url}`);
    }) as unknown as typeof fetch;

    await refreshSpaceWeather(env, { fetch: fetcher, now });
    await refreshUk(env, {
      fetch: (async (input: RequestInfo | URL, init?: RequestInit) => {
        if (!(init?.signal instanceof AbortSignal)) unlimited.push(String(input));
        return new Response(AURORAWATCH_XML);
      }) as unknown as typeof fetch,
      now,
    });

    expect(unlimited).toEqual([]);
  });

  it("fails loudly when an upstream is down rather than publishing a quiet grid", async () => {
    const { fetcher } = stubFetch({
      ovation_aurora_latest: () => new Response("upstream down", { status: 503 }),
      planetary_k_index: () => Response.json([]),
      "solar-wind-mag-field": () => Response.json([]),
      "solar-wind-speed": () => Response.json([]),
    });

    await expect(refreshSpaceWeather(env, { fetch: fetcher, now })).rejects.toThrow(/503/);
  });
});

/**
 * SWPC answering 200 with a grid that never moves is invisible to every other
 * check: each run succeeds, the partial is rewritten with a fresh fetch time,
 * and installed apps go on deciding from the frozen grid. Only the grid's own
 * observation time can tell, so a run judges it and fails the source.
 */
describe("a frozen grid", () => {
  const at = (iso: string) => ({ fetch: stubFetch(spaceRoutes(73)).fetcher, now: () => new Date(iso) });

  async function forget() {
    await env.DATA.delete("internal/space.json");
  }

  it("fails the source when the observation has not advanced for over an hour", async () => {
    await forget();
    await refreshSpaceWeather(env, at("2026-08-04T21:40:00Z"));

    await expect(refreshSpaceWeather(env, at("2026-08-04T22:41:00Z"))).rejects.toThrow(
      /frozen/,
    );
  });

  it("does not call a grid frozen within the hour", async () => {
    await forget();
    await refreshSpaceWeather(env, at("2026-08-04T21:40:00Z"));
    await refreshSpaceWeather(env, at("2026-08-04T22:10:00Z"));

    await expect(refreshSpaceWeather(env, at("2026-08-04T22:39:00Z"))).resolves.toBeUndefined();
  });

  // Nothing recorded - a new bucket, or the partial deleted - is no evidence
  // that anything has stood still, however old the observation itself is.
  it("does not call a grid frozen on the first run with nothing recorded", async () => {
    await forget();

    await expect(refreshSpaceWeather(env, at("2026-08-05T09:00:00Z"))).resolves.toBeUndefined();
  });

  it("replaces a recorded partial that cannot be read rather than failing on it", async () => {
    await env.DATA.put("internal/space.json", "not json");

    await expect(refreshSpaceWeather(env, at("2026-08-04T21:40:00Z"))).resolves.toBeUndefined();
  });

  /** A run at [iso] whose grid carries the given times, or omits them when undefined. */
  const serving = (iso: string, times: { observation?: string; forecast?: string }) => {
    const routes = spaceRoutes(73);
    return {
      fetch: stubFetch({
        ...routes,
        ovation_aurora_latest: () => {
          const body: Record<string, unknown> = ovationBody(73);
          delete body["Observation Time"];
          delete body["Forecast Time"];
          if (times.observation !== undefined) body["Observation Time"] = times.observation;
          if (times.forecast !== undefined) body["Forecast Time"] = times.forecast;
          return Response.json(body);
        },
      }).fetcher,
      now: () => new Date(iso),
    };
  };

  // It is not known that SWPC never holds the observation time while the
  // forecast moves, and a forecast that moves is a grid that moves.
  it("does not call a grid frozen while its forecast time advances", async () => {
    await forget();
    const observation = "2026-08-04T21:26:00Z";
    await refreshSpaceWeather(
      env,
      serving("2026-08-04T21:40:00Z", { observation, forecast: "2026-08-04T22:32:00Z" }),
    );
    await refreshSpaceWeather(
      env,
      serving("2026-08-04T22:10:00Z", { observation, forecast: "2026-08-04T23:02:00Z" }),
    );

    await expect(
      refreshSpaceWeather(
        env,
        serving("2026-08-04T22:41:00Z", { observation, forecast: "2026-08-04T23:33:00Z" }),
      ),
    ).resolves.toBeUndefined();
  });

  it("calls a grid frozen when neither of its times has advanced for over an hour", async () => {
    await forget();
    const times = { observation: "2026-08-04T21:26:00Z", forecast: "2026-08-04T22:32:00Z" };
    await refreshSpaceWeather(env, serving("2026-08-04T21:40:00Z", times));

    await expect(refreshSpaceWeather(env, serving("2026-08-04T22:41:00Z", times))).rejects.toThrow(
      /frozen/,
    );
  });

  // A missing field reads as an empty string, which always equals itself: a
  // feed that stopped sending it would otherwise be frozen an hour later
  // whatever its data did.
  it("does not call a grid frozen on the strength of a time it does not carry", async () => {
    await forget();
    const forecast = "2026-08-04T22:32:00Z";
    await refreshSpaceWeather(env, serving("2026-08-04T21:40:00Z", { forecast }));

    await expect(
      refreshSpaceWeather(env, serving("2026-08-04T22:41:00Z", { forecast })),
    ).resolves.toBeUndefined();

    await forget();
    await refreshSpaceWeather(env, serving("2026-08-04T21:40:00Z", {}));

    await expect(refreshSpaceWeather(env, serving("2026-08-04T22:41:00Z", {}))).resolves.toBeUndefined();
  });

  it("counts from when the observation was first seen, not from the last fetch", async () => {
    await forget();
    await refreshSpaceWeather(env, at("2026-08-04T21:40:00Z"));
    for (const minute of ["21:55", "22:10", "22:25", "22:40"]) {
      await refreshSpaceWeather(env, at(`2026-08-04T${minute}:00Z`));
    }

    await expect(refreshSpaceWeather(env, at("2026-08-04T22:41:00Z"))).rejects.toThrow(
      /frozen/,
    );
  });
});

describe("refreshUk", () => {
  it("publishes the AuroraWatch level into status.json", async () => {
    const { fetcher } = stubFetch({ "current-status.xml": () => new Response(AURORAWATCH_XML) });

    await refreshUk(env, { fetch: fetcher, now });

    const status = await readStatus();
    expect(status.aurorawatch).toEqual({
      status: "amber",
      updated: "2026-08-04T21:39:32+0000",
      site_id: "site:SAMNET:CRK2",
    });
  });
});

describe("composition across the two crons", () => {
  // The 3-minute UK cron and the 5-minute space-weather cron both republish
  // status.json. Neither may drop the other's fields, which is the whole reason
  // each stores a partial rather than writing the document directly.
  it("keeps both sources' fields no matter which cron ran last", async () => {
    const space = stubFetch(spaceRoutes(73));
    const ukFetch = stubFetch({ "current-status.xml": () => new Response(AURORAWATCH_XML) });

    await refreshSpaceWeather(env, { fetch: space.fetcher, now });
    await refreshUk(env, { fetch: ukFetch.fetcher, now });

    let status = await readStatus();
    expect(status.aurorawatch?.status).toBe("amber");
    expect(status.kp?.value).toBe(4.33);
    expect(status.max_probability).toBe(73);

    // Now the space-weather cron runs again: the UK fields must survive.
    await refreshSpaceWeather(env, { fetch: stubFetch(spaceRoutes(15)).fetcher, now });

    status = await readStatus();
    expect(status.aurorawatch?.status).toBe("amber");
    expect(status.max_probability).toBe(15);
    expect(status.global_activity).toBe("low");
  });
});

describe("ensureManifest", () => {
  async function envWithKey() {
    const pair = (await crypto.subtle.generateKey({ name: "Ed25519" }, true, [
      "sign",
      "verify",
    ])) as CryptoKeyPair;
    const pkcs8 = (await crypto.subtle.exportKey("pkcs8", pair.privateKey)) as ArrayBuffer;
    const raw = new Uint8Array((await crypto.subtle.exportKey("raw", pair.publicKey)) as ArrayBuffer);
    const publicHex = [...raw].map((byte) => byte.toString(16).padStart(2, "0")).join("");
    return {
      // The key the app trusts, in this test's world, is the pair made here.
      env: {
        ...env,
        MANIFEST_SIGNING_KEY: toPem(new Uint8Array(pkcs8)),
        MANIFEST_PUBLIC_KEY: publicHex,
      } as unknown as Env,
      publicKey: pair.publicKey,
      publicHex,
      pem: toPem(new Uint8Array(pkcs8)),
    };
  }

  it("publishes the manifest with a signature its public key verifies", async () => {
    const { env: e, publicKey } = await envWithKey();

    await ensureManifest(e);

    const manifest = await e.DATA.get("v1/index.json");
    const signature = await e.DATA.get("v1/index.json.sig");
    expect(manifest).not.toBeNull();
    expect(signature).not.toBeNull();

    const body = await manifest!.text();
    const sig = await signature!.arrayBuffer();
    expect(sig.byteLength).toBe(64);

    // Verify over the bytes actually published, which is what the app does.
    const ok = await crypto.subtle.verify(
      { name: "Ed25519" },
      publicKey,
      sig,
      new TextEncoder().encode(body),
    );
    expect(ok).toBe(true);

    const parsed = JSON.parse(body);
    expect(parsed.endpoints.status).toBe(`${e.PUBLIC_BASE_URL}/status.json`);
    expect(parsed.endpoints.weather).toBe(e.OPEN_METEO_URL);
  });

  /**
   * The manifest already deployed has no stamp at all, and it has to acquire
   * one without anybody touching it.
   *
   * This is the case the stamp was introduced into, and the one it silently
   * failed: an absent `issued_at` reads as undefined, `JSON.stringify` drops
   * an undefined value, and the rebuilt document therefore came out
   * byte-identical to the unstamped one already published. It compared equal,
   * returned early, and would have done so for ever - a rollback guard that
   * never armed itself, on the only manifest that exists.
   */
  it("stamps a manifest that was published before stamps existed", async () => {
    const { env: e } = await envWithKey();
    const unstamped = {
      schema: 1,
      min_supported_version: e.MIN_SUPPORTED_VERSION,
      message: null,
      endpoints: {
        status: `${e.PUBLIC_BASE_URL}/status.json`,
        oval: `${e.PUBLIC_BASE_URL}/oval.bin`,
        weather: e.OPEN_METEO_URL,
      },
    };
    await e.DATA.put("v1/index.json", JSON.stringify(unstamped));

    await ensureManifest(e, () => new Date("2026-08-22T09:00:00Z"));

    const parsed = JSON.parse(await (await e.DATA.get("v1/index.json"))!.text());
    expect(parsed.issued_at).toBe(Math.floor(new Date("2026-08-22T09:00:00Z").getTime() / 1000));
  });

  // Ed25519 is deterministic, but republishing on every cron would still churn
  // the object and reset its cache age for no reason.
  it("leaves an unchanged manifest alone", async () => {
    const { env: e } = await envWithKey();

    await ensureManifest(e);
    const first = await e.DATA.get("v1/index.json");
    const firstUploaded = first!.uploaded.getTime();

    await ensureManifest(e);
    const second = await e.DATA.get("v1/index.json");

    expect(second!.uploaded.getTime()).toBe(firstUploaded);
  });

  it("republishes when the manifest contents change", async () => {
    const { env: e } = await envWithKey();

    await ensureManifest(e);
    await ensureManifest({ ...e, MANIFEST_MESSAGE: "Maintenance tonight" } as unknown as Env);

    const manifest = await e.DATA.get("v1/index.json");
    expect(JSON.parse(await manifest!.text()).message).toBe("Maintenance tonight");
  });

  /**
   * The app refuses a manifest older than the one it already holds, so a
   * hijacked domain cannot replay an old signed copy to move the endpoints
   * back. That only works if this stamps each publication.
   */
  it("stamps the manifest with the time its contents last changed", async () => {
    const { env: e } = await cleanEnvWithKey();
    const at = new Date("2026-08-22T09:00:00Z");

    await ensureManifest(e, () => at);

    const parsed = JSON.parse(await (await e.DATA.get("v1/index.json"))!.text());
    expect(parsed.issued_at).toBe(Math.floor(at.getTime() / 1000));
  });

  it("advances the stamp when the contents change", async () => {
    const { env: e } = await cleanEnvWithKey();

    await ensureManifest(e, () => new Date("2026-08-22T09:00:00Z"));
    await ensureManifest(
      { ...e, MANIFEST_MESSAGE: "Maintenance tonight" } as unknown as Env,
      () => new Date("2026-08-22T10:00:00Z"),
    );

    const parsed = JSON.parse(await (await e.DATA.get("v1/index.json"))!.text());
    expect(parsed.issued_at).toBe(Math.floor(new Date("2026-08-22T10:00:00Z").getTime() / 1000));
  });

  /**
   * A wall clock rather than a counter, precisely so that this case is safe: a
   * counter restarting from one after the object was deleted would look like a
   * rollback to every install that had already seen a higher number, and they
   * would refuse the replacement for good.
   */
  it("keeps moving forward after the manifest is deleted", async () => {
    const { env: e } = await envWithKey();
    await ensureManifest(e, () => new Date("2026-08-22T09:00:00Z"));
    await e.DATA.delete("v1/index.json");

    await ensureManifest(e, () => new Date("2026-08-22T11:00:00Z"));

    const parsed = JSON.parse(await (await e.DATA.get("v1/index.json"))!.text());
    expect(parsed.issued_at).toBe(Math.floor(new Date("2026-08-22T11:00:00Z").getTime() / 1000));
  });

  /**
   * A key of its own and nothing yet published. Storage is shared within a
   * file, so without the clearing a test would start from whatever manifest
   * the one before it left behind.
   */
  async function cleanEnvWithKey() {
    const made = await envWithKey();
    await made.env.DATA.delete(["v1/index.json", "v1/index.json.sig"]);
    return made;
  }

  /** Whether the published signature verifies over the published body. */
  async function publishedVerifies(e: Env, publicKey: CryptoKey): Promise<boolean> {
    const body = await (await e.DATA.get("v1/index.json"))!.arrayBuffer();
    const signature = await (await e.DATA.get("v1/index.json.sig"))!.arrayBuffer();
    return crypto.subtle.verify({ name: "Ed25519" }, publicKey, signature, body);
  }

  /** The same bucket, with something run either side of every PUT. */
  function wrapPuts(
    bucket: R2Bucket,
    before: (key: string) => Promise<void>,
    after: (key: string) => void,
  ): R2Bucket {
    return new Proxy(bucket, {
      get(target, property) {
        if (property === "put") {
          return async (key: string, ...rest: unknown[]) => {
            await before(key);
            const written = await (target.put as (...a: unknown[]) => Promise<unknown>).call(
              target,
              key,
              ...rest,
            );
            after(key);
            return written;
          };
        }
        const value = Reflect.get(target, property, target) as unknown;
        return typeof value === "function" ? value.bind(target) : value;
      },
    });
  }

  /**
   * Both crons fire in the same minute and both run this first, so after a
   * deploy that changes the contents they can both republish. Their PUTs can
   * interleave - signature A, signature B, body B, body A - which leaves one
   * run's body beside the other's signature. If the two bodies differ, every
   * install's verification fails from then on.
   */
  it("leaves a body and signature that agree when two crons publish at once", async () => {
    const { env: e, publicKey } = await cleanEnvWithKey();
    const SIG = "v1/index.json.sig";
    const BODY = "v1/index.json";

    let aSigned!: () => void;
    const aSignedGate = new Promise<void>((resolve) => (aSigned = resolve));
    let bPublished!: () => void;
    const bPublishedGate = new Promise<void>((resolve) => (bPublished = resolve));

    const a = {
      ...e,
      DATA: wrapPuts(
        e.DATA,
        async (key) => (key === BODY ? bPublishedGate : undefined),
        (key) => key === SIG && aSigned(),
      ),
    } as unknown as Env;
    const b = {
      ...e,
      DATA: wrapPuts(
        e.DATA,
        async (key) => (key === SIG ? aSignedGate : undefined),
        (key) => key === BODY && bPublished(),
      ),
    } as unknown as Env;

    await Promise.all([
      ensureManifest(a, () => new Date("2026-08-22T09:00:00.200Z")),
      ensureManifest(b, () => new Date("2026-08-22T09:00:01.400Z")),
    ]);

    expect(await publishedVerifies(e, publicKey)).toBe(true);
  });

  /**
   * However a mismatch arose, the no-change path is the only thing that runs
   * afterwards, and it used to compare the body alone - so the mismatch stood,
   * health said ok, and no install could verify the manifest again.
   */
  it("repairs a published signature that does not match the published body", async () => {
    const { env: e, publicKey } = await cleanEnvWithKey();
    await ensureManifest(e, () => new Date("2026-08-22T09:00:00Z"));
    await e.DATA.put("v1/index.json.sig", new Uint8Array(64).fill(7));
    const body = await (await e.DATA.get("v1/index.json"))!.text();

    await ensureManifest(e, () => new Date("2026-08-22T09:05:00Z"));

    expect(await publishedVerifies(e, publicKey)).toBe(true);
    // The body is the one already published: only the signature is replaced,
    // so the stamp does not move and nothing looks like a new manifest.
    expect(await (await e.DATA.get("v1/index.json"))!.text()).toBe(body);
  });

  /**
   * The signing key is a secret nobody can read back, and it is used only
   * when the manifest changes, which is a few times a year. So the Worker
   * cannot assume it is the key the app trusts - and a repair that did,
   * re-signing with whatever the secret held, would replace a signature every
   * install accepts with one none of them do, and report success. What the
   * app trusts is public, so every signature is checked against that before
   * anything is written.
   */
  it("leaves a signature the app accepts alone, whatever key the Worker holds", async () => {
    const trusted = await cleanEnvWithKey();
    await ensureManifest(trusted.env, () => new Date("2026-08-22T09:00:00Z"));
    const signature = new Uint8Array(await (await trusted.env.DATA.get("v1/index.json.sig"))!.arrayBuffer());
    // The secret has since been replaced by some other key.
    const other = await envWithKey();
    const drifted = { ...trusted.env, MANIFEST_SIGNING_KEY: other.pem } as unknown as Env;

    await ensureManifest(drifted, () => new Date("2026-08-22T09:05:00Z"));

    expect(new Uint8Array(await (await drifted.DATA.get("v1/index.json.sig"))!.arrayBuffer())).toEqual(signature);
    expect(await publishedVerifies(drifted, trusted.publicKey)).toBe(true);
  });

  it("will not replace a broken signature with one the app would reject", async () => {
    const trusted = await cleanEnvWithKey();
    await ensureManifest(trusted.env, () => new Date("2026-08-22T09:00:00Z"));
    const broken = new Uint8Array(64).fill(7);
    await trusted.env.DATA.put("v1/index.json.sig", broken);
    const other = await envWithKey();
    const drifted = { ...trusted.env, MANIFEST_SIGNING_KEY: other.pem } as unknown as Env;

    await expect(ensureManifest(drifted, () => new Date("2026-08-22T09:05:00Z"))).rejects.toThrow(
      /not the key the app trusts/,
    );

    // Nothing written: a human has to put the right key in, and can see why.
    expect(new Uint8Array(await (await drifted.DATA.get("v1/index.json.sig"))!.arrayBuffer())).toEqual(broken);
  });

  it("will not publish a changed manifest signed with a key the app would reject", async () => {
    const trusted = await cleanEnvWithKey();
    await ensureManifest(trusted.env, () => new Date("2026-08-22T09:00:00Z"));
    const body = await (await trusted.env.DATA.get("v1/index.json"))!.text();
    const other = await envWithKey();
    const drifted = {
      ...trusted.env,
      MANIFEST_SIGNING_KEY: other.pem,
      MIN_SUPPORTED_VERSION: 7,
    } as unknown as Env;

    await expect(ensureManifest(drifted, () => new Date("2026-08-22T09:05:00Z"))).rejects.toThrow(
      /not the key the app trusts/,
    );

    expect(await (await drifted.DATA.get("v1/index.json"))!.text()).toBe(body);
    expect(await publishedVerifies(drifted, trusted.publicKey)).toBe(true);
  });

  it("will not publish into an empty bucket with a key the app would reject", async () => {
    const trusted = await cleanEnvWithKey();
    const other = await envWithKey();
    const drifted = { ...trusted.env, MANIFEST_SIGNING_KEY: other.pem } as unknown as Env;

    await expect(ensureManifest(drifted, () => new Date("2026-08-22T09:00:00Z"))).rejects.toThrow(
      /not the key the app trusts/,
    );

    expect(await drifted.DATA.get("v1/index.json")).toBeNull();
    expect(await drifted.DATA.get("v1/index.json.sig")).toBeNull();
  });

  /** A scheduled time that is not a time must not become a stamp that is not a number. */
  it("stamps from the clock when it is given no usable time", async () => {
    const { env: e } = await cleanEnvWithKey();

    await ensureManifest(e, () => new Date(Number.NaN));

    const manifest = (await (await e.DATA.get("v1/index.json"))!.json()) as { issued_at: unknown };
    expect(typeof manifest.issued_at).toBe("number");
    expect(Math.abs((manifest.issued_at as number) - Date.now() / 1000)).toBeLessThan(120);
  });

  it("restores a missing signature without touching the body", async () => {
    const { env: e, publicKey } = await cleanEnvWithKey();
    await ensureManifest(e, () => new Date("2026-08-22T09:00:00Z"));
    await e.DATA.delete("v1/index.json.sig");

    await ensureManifest(e, () => new Date("2026-08-22T09:05:00Z"));

    expect(await publishedVerifies(e, publicKey)).toBe(true);
  });

  /** Seconds would let two crons in the same minute stamp differently. */
  it("stamps to the minute", async () => {
    const { env: e } = await cleanEnvWithKey();

    await ensureManifest(e, () => new Date("2026-08-22T09:00:59.900Z"));

    const parsed = JSON.parse(await (await e.DATA.get("v1/index.json"))!.text());
    expect(parsed.issued_at).toBe(Math.floor(new Date("2026-08-22T09:00:00Z").getTime() / 1000));
  });

  /**
   * The app refuses a manifest older than the one it holds, so a stamp must
   * never fall below the one published - not even when contents change twice
   * inside a minute, or the clock that stamped the last one ran ahead.
   */
  it("never stamps a change below the published stamp", async () => {
    const { env: e } = await cleanEnvWithKey();
    await ensureManifest(e, () => new Date("2026-08-22T10:00:00Z"));

    await ensureManifest(
      { ...e, MANIFEST_MESSAGE: "Maintenance tonight" } as unknown as Env,
      () => new Date("2026-08-22T09:00:00Z"),
    );

    const parsed = JSON.parse(await (await e.DATA.get("v1/index.json"))!.text());
    expect(parsed.message).toBe("Maintenance tonight");
    expect(parsed.issued_at).toBeGreaterThan(
      Math.floor(new Date("2026-08-22T10:00:00Z").getTime() / 1000),
    );
  });

  it("restores the manifest if it is deleted", async () => {
    const { env: e } = await envWithKey();
    await ensureManifest(e);
    await e.DATA.delete("v1/index.json");

    await ensureManifest(e);

    expect(await e.DATA.get("v1/index.json")).not.toBeNull();
  });
});
