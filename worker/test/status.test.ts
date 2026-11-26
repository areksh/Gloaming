import { describe, expect, it } from "vitest";
import { activityFor, composeStatus, maxProbability, STATUS_SCHEMA } from "../src/status";
import { OVAL_GRID_BYTES, ovalIndex } from "../src/oval";

function gridWithPeak(peak: number): Uint8Array {
  const packed = new Uint8Array(OVAL_GRID_BYTES);
  packed[ovalIndex(10, 60)] = peak;
  return packed;
}

const space = {
  updated: "2026-08-04T21:30:00Z",
  observationTime: "2026-08-04T21:26:00Z",
  forecastTime: "2026-08-04T22:32:00Z",
  ovalEtag: '"abc123"',
  maxProbability: 42,
  kp: { value: 4.33, time: "2026-08-04T21:36:00Z" },
  solarWind: { bz: -8.36, bt: 10.85, speed: 406, time: "2026-08-04T21:33:00Z" },
};

const uk = {
  updated: "2026-08-04T21:39:32+0000",
  status: "amber",
  siteId: "site:SAMNET:CRK2",
};

describe("maxProbability", () => {
  it("finds the strongest cell anywhere on the globe", () => {
    expect(maxProbability(gridWithPeak(73))).toBe(73);
  });

  it("is zero for an entirely quiet grid", () => {
    expect(maxProbability(new Uint8Array(OVAL_GRID_BYTES))).toBe(0);
  });
});

describe("activityFor", () => {
  it("buckets the peak probability so a device can skip fetching the grid", () => {
    expect(activityFor(0)).toBe("none");
    expect(activityFor(5)).toBe("none");
    expect(activityFor(10)).toBe("low");
    expect(activityFor(30)).toBe("moderate");
    expect(activityFor(60)).toBe("high");
    expect(activityFor(100)).toBe("high");
  });
});

describe("composeStatus", () => {
  // The 3-minute AuroraWatch cron and the 5-minute SWPC cron both contribute to
  // status.json. Composing from stored partials is what stops the faster one
  // republishing a stale copy of the other's fields.
  it("combines both sources into one document", () => {
    const status = composeStatus({ space, uk, now: "2026-08-04T21:40:00Z" });

    expect(status.schema).toBe(STATUS_SCHEMA);
    expect(status.generated).toBe("2026-08-04T21:40:00Z");
    expect(status.oval_etag).toBe('"abc123"');
    expect(status.global_activity).toBe("moderate");
    expect(status.max_probability).toBe(42);
    expect(status.kp).toEqual({ value: 4.33, time: "2026-08-04T21:36:00Z" });
    expect(status.solar_wind).toEqual({
      bz: -8.36,
      bt: 10.85,
      speed: 406,
      time: "2026-08-04T21:33:00Z",
    });
    expect(status.aurorawatch).toEqual({
      status: "amber",
      updated: "2026-08-04T21:39:32+0000",
      site_id: "site:SAMNET:CRK2",
    });
  });

  it("keeps the space-weather fields when the UK partial is missing", () => {
    const status = composeStatus({ space, uk: null, now: "2026-08-04T21:40:00Z" });

    expect(status.aurorawatch).toBeNull();
    expect(status.kp?.value).toBe(4.33);
    expect(status.global_activity).toBe("moderate");
  });

  it("keeps the UK fields when the space-weather partial is missing", () => {
    const status = composeStatus({ space: null, uk, now: "2026-08-04T21:40:00Z" });

    expect(status.aurorawatch?.status).toBe("amber");
    expect(status.kp).toBeNull();
    expect(status.solar_wind).toBeNull();
    expect(status.oval_etag).toBeNull();
    // With no grid there is no basis for claiming any activity level.
    expect(status.global_activity).toBe("unknown");
  });

  it("produces a usable document when neither partial exists yet", () => {
    const status = composeStatus({ space: null, uk: null, now: "2026-08-04T21:40:00Z" });

    expect(status.schema).toBe(STATUS_SCHEMA);
    expect(status.global_activity).toBe("unknown");
    expect(status.aurorawatch).toBeNull();
  });

  /**
   * A partial is only ever replaced by a successful run, so while a source is
   * failing its last word is composed into every later document with a fresh
   * `generated`. A UK "red" from before an outage would go on raising every UK
   * install's probability and alerting them for as long as it lasted.
   */
  describe("an expired partial", () => {
    const empty = {
      global_activity: "unknown",
      max_probability: null,
      oval_etag: null,
      oval_observed: null,
      oval_forecast: null,
      space_updated: null,
      kp: null,
      solar_wind: null,
    };

    it("leaves out an AuroraWatch level not refreshed for over half an hour", () => {
      const red = { ...uk, status: "red", fetched: "2026-08-04T18:00:00Z" };

      const status = composeStatus({ space, uk: red, now: "2026-08-04T21:40:00Z" });

      // Null is what the app already reads as "no UK reading", and it falls
      // back to the global grid; it is not quiet.
      expect(status.aurorawatch).toBeNull();
      expect(status.kp?.value).toBe(4.33);
    });

    it("keeps an AuroraWatch level refreshed within half an hour", () => {
      const recent = { ...uk, fetched: "2026-08-04T21:10:00Z" };

      const status = composeStatus({ space, uk: recent, now: "2026-08-04T21:40:00Z" });

      expect(status.aurorawatch?.status).toBe("amber");
    });

    // A partial written before fetch times were recorded is judged by
    // AuroraWatch's own update time, which can only be earlier.
    it("judges an AuroraWatch level with no fetch time by its own update time", () => {
      expect(
        composeStatus({ space, uk, now: "2026-08-04T22:09:00Z" }).aurorawatch?.status,
      ).toBe("amber");
      expect(composeStatus({ space, uk, now: "2026-08-04T22:10:00Z" }).aurorawatch).toBeNull();
    });

    /**
     * AuroraWatch can go on answering 200 with a status whose own time has
     * stopped. Fetched every three minutes it looks fresh by its fetch time,
     * so a "red" it stopped updating would be repeated for ever.
     */
    it("leaves out an AuroraWatch level whose own time is over an hour old", () => {
      const stuck = {
        ...uk,
        status: "red",
        updated: "2026-08-04T20:39:00+0000",
        fetched: "2026-08-04T21:39:00Z",
      };

      const status = composeStatus({ space, uk: stuck, now: "2026-08-04T21:40:00Z" });

      expect(status.aurorawatch).toBeNull();
      expect(status.kp?.value).toBe(4.33);
    });

    it("keeps an AuroraWatch level whose own time is within the hour", () => {
      const steady = {
        ...uk,
        updated: "2026-08-04T20:41:00+0000",
        fetched: "2026-08-04T21:39:00Z",
      };

      const status = composeStatus({ space, uk: steady, now: "2026-08-04T21:40:00Z" });

      expect(status.aurorawatch?.status).toBe("amber");
    });

    // The parser stores an empty string when the document carries no time.
    // That says nothing about how old the level is, so the fetch time decides.
    it("judges an AuroraWatch level whose own time cannot be read by its fetch time", () => {
      for (const updated of ["", "not a time"]) {
        const unreadable = { ...uk, updated, fetched: "2026-08-04T21:39:00Z" };
        expect(
          composeStatus({ space, uk: unreadable, now: "2026-08-04T21:40:00Z" }).aurorawatch
            ?.status,
        ).toBe("amber");
        expect(
          composeStatus({ space, uk: unreadable, now: "2026-08-04T22:10:00Z" }).aurorawatch,
        ).toBeNull();
      }
    });

    // The first composition after a deploy reads a partial the previous code
    // wrote. It has the same fields, so it is judged by the same two limits
    // at once rather than given a grace period.
    it("judges a partial written before this limit existed by both limits", () => {
      const written = JSON.parse(
        '{"updated":"2026-08-04T20:30:00+0000","status":"red",' +
          '"siteId":"site:SAMNET:CRK2","fetched":"2026-08-04T21:38:00Z"}',
      );
      expect(composeStatus({ space, uk: written, now: "2026-08-04T21:40:00Z" }).aurorawatch).toBeNull();

      const current = { ...written, updated: "2026-08-04T21:36:00+0000" };
      expect(
        composeStatus({ space, uk: current, now: "2026-08-04T21:40:00Z" }).aurorawatch?.status,
      ).toBe("red");
    });

    it("leaves out space weather not refreshed for over an hour", () => {
      const recent = { ...uk, fetched: "2026-08-04T22:30:00Z" };

      const status = composeStatus({ space, uk: recent, now: "2026-08-04T22:31:00Z" });

      // The form the app already treats as "the server could not say": not
      // "none", which would read as no aurora anywhere.
      expect(status).toMatchObject(empty);
      expect(status.aurorawatch?.status).toBe("amber");
    });

    it("keeps space weather refreshed within the hour", () => {
      const status = composeStatus({ space, uk, now: "2026-08-04T22:29:00Z" });

      expect(status.global_activity).toBe("moderate");
    });

    /**
     * SWPC can answer 200 with a grid whose observation never moves. Fetched
     * every five minutes it looks fresh by its fetch time, so the observation
     * itself has to be judged too.
     */
    it("leaves out space weather whose grid has not moved for over an hour", () => {
      const frozen = { ...space, updated: "2026-08-04T21:40:00Z", observationSince: "2026-08-04T20:30:00Z" };

      const status = composeStatus({ space: frozen, uk, now: "2026-08-04T21:40:00Z" });

      expect(status).toMatchObject(empty);
    });
  });

  // The app displays data age prominently, so every component carries the time
  // it was actually observed rather than the time it was republished.
  it("carries each source's own observation time, not the composition time", () => {
    const status = composeStatus({ space, uk, now: "2026-08-04T21:40:00Z" });

    expect(status.oval_observed).toBe("2026-08-04T21:26:00Z");
    expect(status.oval_forecast).toBe("2026-08-04T22:32:00Z");
    expect(status.space_updated).toBe("2026-08-04T21:30:00Z");
  });
});
