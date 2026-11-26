import {
  buildSatellites,
  parseOmmCsv,
  type ParsedSatellite,
  type SatellitesDocument,
} from "./celestrak";
import { detectTrains, type StarlinkTrain } from "./trains";
import {
  OBSERVATION_WINDOW_DAYS,
  buildComets,
  cobsPageCount,
  parseCobsObservations,
  parseCometEls,
  type CobsObservation,
  type CometsDocument,
  type ObservedMagnitude,
} from "./comets";
import { fetchThroughBreaker } from "./breaker";
import { upstreamSignal } from "./budget";
import { explainFailure, fetchOrExplain } from "../../worker/src/network";
import { recordOutcome, reportFailure, type Alerting } from "./health";
import type { ObjectStore } from "./store";
import { supplementalFile, supplementalUpdatedAt } from "./supplemental";

export const CELESTRAK_SOURCE = "celestrak";
const SATS_KEY = "v1/sats.json";

/**
 * The published caching contract for `sats.json`.
 *
 * Lives here rather than in the Worker's table because this is what publishes
 * the object. The Worker is never in the read path, so an object's cache
 * headers only exist if they are set at PUT time; without this every device's
 * poll goes back to R2 instead of stopping at the edge.
 */
const SATS_CACHE_CONTROL = "public, max-age=1800";

export interface Config {
  stationsUrl: string;
  visualUrl: string;
  /**
   * The Starlink list, from the **supplemental** endpoint rather than GP.
   *
   * The satellites that make a train are by definition the ones GP serves
   * worst: freshly deployed, actively raising orbit, elements going stale in
   * hours. SupGP is built from the operator's own ephemerides for exactly that
   * case. It is the same OMM CSV, so the parser is reused, and the two-hour cap
   * and the breaker apply to it identically.
   */
  starlinkUrl: string;
  /**
   * CelesTrak's directory of supplemental files, asked before the Starlink
   * list so that the list is requested only when it has changed.
   *
   * CelesTrak refuses a second download of an unchanged list with a 403, and a
   * refusal trips the breaker for two days; the directory is what its usage
   * policy offers for knowing first. See `supplemental.ts`. Left out, the list
   * is asked for on every run, which is what the fetcher did before; `main.ts`
   * leaves it out when the environment says `off`.
   */
  supplementalDirectoryUrl?: string;
  userAgent: string;
}

export interface RunResult {
  published: boolean;
  satellites: number;
  trains: number;
  /**
   * Why the source failed, if it did. Present alongside `published: true` when
   * the supplemental list was refused after the core groups had been read: the
   * document went out, and the source is still failing.
   */
  error?: string;
}

/**
 * The trains in a supplemental document, or none if it cannot be read.
 *
 * Deliberately softer than the core groups, which throw on a bad row so a
 * moved format alerts a human rather than quietly losing the ISS. Trains are an
 * addition; the elements the app needs to work are not. A supplemental document
 * that cannot be parsed should cost this cycle its trains and nothing else,
 * where throwing would take the station and the bright catalogue down with it.
 *
 * A non-200 is a different matter entirely and never reaches here: the breaker
 * trips and stops all further querying, as CelesTrak's policy requires, and the
 * run carries the previous trains forward instead - see [carriedTrains].
 */
function readTrains(
  csv: string,
  atMillis: number,
): { trains: StarlinkTrain[]; members: ParsedSatellite[] } {
  try {
    const members = parseOmmCsv(csv);
    return { trains: detectTrains(atMillis, members), members };
  } catch (error) {
    const message = explainFailure(error);
    console.warn(`no trains this run: ${message}`);
    return { trains: [], members: [] };
  }
}

/**
 * How long trains may be carried forward after they were last actually read.
 *
 * A run whose supplemental request is refused still publishes the station and
 * the bright catalogue, and keeps the trains the published document already
 * had rather than dropping them. But the app judges the age of every element
 * set by when the document was published, and a carried train is published
 * afresh each time, so without a bound it would look as new as the station for
 * as long as the supplemental list kept refusing. Train elements go stale
 * within hours - these are satellites still raising their orbits, which is
 * why they are taken from SupGP at all - so twelve hours is the most they are
 * worth carrying. Past it the document goes out with no trains.
 */
const TRAINS_CARRY_LIMIT_MILLIS = 12 * 60 * 60 * 1000;

interface Trains {
  trains: StarlinkTrain[];
  members: ParsedSatellite[];
  /** When these were read from the supplemental list, ISO-8601, or null if never. */
  read: string | null;
}

/**
 * The trains and their two ends from the document already published, while
 * they were read recently enough to be worth carrying, otherwise none.
 *
 * Read from the bucket, never from CelesTrak, so carrying them forward sends
 * nothing further to a host that has just refused a request. A document from
 * before `trains_read` existed counts as read when it was published, which is
 * when it was. With no document at all there are no trains and the list has
 * never been read.
 *
 * Neither of those is the same as not being able to tell, and "cannot tell"
 * must never be taken for "never read": the stamp is what decides whether the
 * list may be asked for again, and asking for it blind is what CelesTrak
 * refuses, which stops everything for two days.
 *
 * - **The bucket could not be asked** (the read failed or timed out): this
 *   throws. The document is probably fine and holds trains this run cannot
 *   see, so the run asks CelesTrak for nothing and publishes nothing over it,
 *   and the next one tries again.
 * - **The document is there and is not one** (damaged): there is nothing to
 *   carry and nothing to protect, so the run goes on and replaces it - but
 *   with the list counted as read just now. It is then asked for only once
 *   the directory shows a change after this moment, never on a guess.
 */
async function carriedTrains(store: ObjectStore, now: Date): Promise<Trains> {
  const none: Trains = { trains: [], members: [], read: null };

  let stored: string | null;
  try {
    stored = await store.get(SATS_KEY);
  } catch (error) {
    throw new Error(
      `the published ${SATS_KEY} could not be read, so nothing was asked of CelesTrak ` +
        `and nothing was published over it: ${explainFailure(error)}`,
    );
  }
  if (stored === null) return none;

  let previous: Partial<SatellitesDocument>;
  try {
    const parsed: unknown = JSON.parse(stored);
    if (typeof parsed !== "object" || parsed === null || Array.isArray(parsed)) {
      throw new Error("it is not a satellites document");
    }
    previous = parsed as Partial<SatellitesDocument>;
  } catch (error) {
    console.warn(
      `the published ${SATS_KEY} is damaged and will be replaced, with no trains ` +
        `carried forward: ${explainFailure(error)}`,
    );
    return { trains: [], members: [], read: now.toISOString() };
  }

  // When the list was last read: what the document says, or failing that when
  // the document itself was published, which is at or after any read that
  // went into it and so errs towards not asking. A document from before
  // `trains_read` existed has only the second; one written by a run whose
  // request for the list was refused has a `trains_read` of null, and that
  // refusal is itself proof the list had been downloaded from here.
  //
  // With neither readable there is still a document, so this is still not
  // "never read": the list counts as read now, and nothing is carried from a
  // document that cannot say how old its trains are.
  const readable = (value: unknown): string | null =>
    typeof value === "string" && Number.isFinite(Date.parse(value)) ? value : null;
  const read = readable(previous.trains_read) ?? readable(previous.updated);
  if (read === null) return { trains: [], members: [], read: now.toISOString() };

  // A stamp from the future is as untrustworthy as one too old, and treating
  // it as fresh would let a clock fault hold trains for as long as it lasted.
  const age = now.getTime() - Date.parse(read);
  if (!(age >= 0 && age < TRAINS_CARRY_LIMIT_MILLIS)) {
    return { trains: [], members: [], read };
  }

  const trains = Array.isArray(previous.trains) ? previous.trains : [];
  const ends = new Set(trains.flatMap((train) => [train.lead, train.tail]));
  const members = (Array.isArray(previous.satellites) ? previous.satellites : [])
    .filter((satellite) => ends.has(satellite.catalogue))
    .map((satellite) => ({ ...satellite, objectId: null }));
  return { trains, members, read };
}

/**
 * The least of the run's upstream time that must be left before the
 * supplemental list is asked for. It is 1.8 megabytes; a healthy CelesTrak
 * sends it in about two seconds, and fifteen leaves room for a slow one.
 */
const SUPPLEMENTAL_NEEDS_MILLIS = 15_000;

/**
 * How far a change has to be past the last read before the list is asked for
 * again.
 *
 * The directory's time is CelesTrak's clock and the last read is this
 * machine's, and the file can change between the directory being read and the
 * list arriving. Either way a change stamped at about the moment of the last
 * read may be the very copy that read took, and asking again for it is how to
 * be refused. Five minutes covers any clock that is being kept at all; what it
 * costs is that a change landing in those five minutes waits for the next one.
 */
const SUPPLEMENTAL_CHANGE_MARGIN_MILLIS = 5 * 60 * 1000;

/**
 * Whether the supplemental list is worth asking for this run.
 *
 * True when there is no directory configured (the old behaviour) and when the
 * list has never been read, since there is nothing for it to be unchanged
 * since. Otherwise the directory decides. A directory that answers but cannot
 * be understood throws: unable to tell is not a reason to ask, and the run is
 * recorded as failed so that somebody looks at what CelesTrak now sends. The
 * directory goes through the breaker like every other request to CelesTrak, so
 * a refusal of it stops the run as any refusal does.
 */
async function supplementalHasChanged(
  store: ObjectStore,
  alerting: Alerting,
  config: Config,
  lastRead: string | null,
  now: () => Date,
): Promise<boolean> {
  const directoryUrl = config.supplementalDirectoryUrl;
  if (directoryUrl === undefined || directoryUrl === "") return true;
  const readAt = lastRead === null ? Number.NaN : Date.parse(lastRead);
  if (!Number.isFinite(readAt)) return true;

  const file = supplementalFile(config.starlinkUrl);
  if (file === null) {
    throw new Error(
      `the supplemental URL names no FILE, so the directory cannot be asked about it: ${config.starlinkUrl}`,
    );
  }
  const response = await fetchThroughBreaker(
    store,
    alerting,
    CELESTRAK_SOURCE,
    { url: directoryUrl, userAgent: config.userAgent },
    now(),
  );
  const changed = supplementalUpdatedAt(await response.text(), file);
  if (changed === null) {
    throw new Error(
      `the supplemental directory at ${directoryUrl} did not say when ${file} last changed, ` +
        "so the list was not asked for",
    );
  }
  return changed.getTime() > readAt + SUPPLEMENTAL_CHANGE_MARGIN_MILLIS;
}

/**
 * Records a failed run and tells the maintainer on the edge into failure.
 *
 * Returns what the run should report. Recording the failure can itself fail -
 * R2 being unreachable is one way for the run to have gone wrong in the first
 * place. If it does, the original problem is still the one worth reporting: it
 * is what a human needs to read, and losing it behind a complaint about the
 * health record would send them looking in the wrong place entirely.
 */
async function recordFailure(
  store: ObjectStore,
  alerting: Alerting,
  message: string,
  now: Date,
): Promise<string> {
  try {
    const outcome = { ok: false, error: message } as const;
    await recordOutcome(store, CELESTRAK_SOURCE, outcome, now);
    // Once per failure, not once per run: a source down for a day would
    // otherwise produce twelve identical alerts and train the maintainer to
    // ignore them. Owed until ntfy takes it. The breaker sends its own push
    // when it trips, which says a different thing: what CelesTrak actually
    // returned.
    await reportFailure(store, alerting, CELESTRAK_SOURCE, outcome, now);
    return message;
  } catch (recording) {
    const also = explainFailure(recording);
    return `${message} (the health record could not be written either: ${also})`;
  }
}

/**
 * One run: fetch the groups, publish the elements, record what happened.
 *
 * The groups are fetched **sequentially on purpose**. In parallel, the second
 * request would be on the wire before the first response could forbid it, which
 * is precisely the behaviour the breaker exists to prevent. That holds for the
 * supplemental list too - it goes last, so a breaker already tripped by one of
 * the core groups stops it before it is asked for.
 *
 * Going last also means that when the supplemental list is the one refused,
 * the station and the bright catalogue are already in hand. They are published
 * all the same, with the trains carried forward from the published document,
 * and the run is then recorded as failed exactly as any other refusal is: the
 * breaker has tripped and stops every further request, and the maintainer is
 * told. Discarding two good documents would have cost every install two days
 * of fresh elements for a refusal that, at 403, means only that the list has
 * not changed.
 *
 * Nothing here throws. A scheduled job that crashes is worse than one that
 * records a failure and comes back, and the failure needs to reach the health
 * record either way.
 */
export async function run(
  store: ObjectStore,
  alerting: Alerting,
  config: Config,
  now: () => Date = () => new Date(),
): Promise<RunResult> {
  try {
    // What the published document already holds, and when the supplemental
    // list was last read: what is carried forward when the list is not read
    // this run, and what the directory's answer is measured against. First,
    // before anything is asked of CelesTrak, because a run that cannot read
    // it must not ask.
    const held = await carriedTrains(store, now());

    const parsed: ParsedSatellite[] = [];

    for (const url of [config.stationsUrl, config.visualUrl]) {
      const response = await fetchThroughBreaker(
        store,
        alerting,
        CELESTRAK_SOURCE,
        { url, userAgent: config.userAgent },
        now(),
      );
      parsed.push(...parseOmmCsv(await response.text()));
    }

    let supplementalFailure: string | null = null;
    let trains: Trains;
    try {
      if (await supplementalHasChanged(store, alerting, config, held.read, now)) {
        const starlink = await fetchThroughBreaker(
          store,
          alerting,
          CELESTRAK_SOURCE,
          {
            url: config.starlinkUrl,
            userAgent: config.userAgent,
            // Not started without time to finish. It is the large one and the
            // last, and a list cut off part way may already count, to
            // CelesTrak, as downloaded: there would then be no trains and no
            // record of the read, and the next run would ask again and be
            // refused.
            needsMillis: SUPPLEMENTAL_NEEDS_MILLIS,
          },
          now(),
        );
        // Measured at the moment the document is being written, because each
        // satellite's elements are stated at an epoch of its own.
        const at = now();
        trains = { ...readTrains(await starlink.text(), at.getTime()), read: at.toISOString() };
      } else {
        console.log("the supplemental Starlink list has not changed since it was last read; not asked for");
        trains = held;
      }
    } catch (error) {
      supplementalFailure = explainFailure(error);
      trains = held;
    }

    // Only the two ends of each train, not the launch. Everything the app says
    // about a train comes from when the front rises and when the back is clear,
    // and thousands of Starlink element sets on every device would cost two
    // orders of magnitude more than the document does today.
    const ends = new Set(trains.trains.flatMap((train) => [train.lead, train.tail]));
    parsed.push(...trains.members.filter((member) => ends.has(member.catalogue)));

    const document = buildSatellites(parsed, trains.trains, now(), trains.read);
    await store.put(SATS_KEY, JSON.stringify(document), {
      contentType: "application/json",
      cacheControl: SATS_CACHE_CONTROL,
    });

    const published = {
      published: true,
      satellites: document.satellites.length,
      trains: document.trains.length,
    };

    if (supplementalFailure !== null) {
      return {
        ...published,
        error: await recordFailure(store, alerting, supplementalFailure, now()),
      };
    }

    await recordOutcome(store, CELESTRAK_SOURCE, { ok: true }, now());
    await reportFailure(store, alerting, CELESTRAK_SOURCE, { ok: true }, now());

    return published;
  } catch (error) {
    const message = await recordFailure(store, alerting, explainFailure(error), now());
    return { published: false, satellites: 0, trains: 0, error: message };
  }
}

// --- comets ---

/**
 * A second source, entirely separate from CelesTrak.
 *
 * Separate on purpose, at every level: its own health record, its own failure
 * path, and no shared breaker. A 403 from the Minor Planet Center must not stop
 * the station's elements refreshing, and the reverse holds too.
 *
 * **Deliberately no circuit breaker.** The one on CelesTrak exists because
 * CelesTrak's usage policy demands stopping on any non-200 and Kelso states it
 * is what keeps an IP off the firewall (Sec. 3). Neither the MPC nor COBS asks
 * for anything of the kind, and a breaker on them would mean one transient
 * 500 halts comet updates for two days unless a human notices. What they get
 * instead is what any polite client owes: a named User-Agent, one request a
 * day, and a failure recorded and alerted on rather than retried.
 */
export const COMETS_SOURCE = "comets";

const COMETS_KEY = "v1/comets.json";

/**
 * Six hours, against `sats.json`'s thirty minutes.
 *
 * Orbital elements for a satellite in low orbit go stale in hours; a comet's
 * go stale in months, and the observed magnitudes underneath change daily at
 * the very most. Nothing is gained by asking more often than the document
 * changes.
 */
const COMETS_CACHE_CONTROL = "public, max-age=21600";

/** COBS's own maximum page size, so a fortnight normally arrives in one request. */
const COBS_PAGE_SIZE = 2500;

/**
 * A ceiling on paging, so a misread response cannot become an unbounded loop
 * against somebody else's observatory. Ten pages is 25,000 observations in a
 * fortnight, some forty times the ordinary volume.
 */
const COBS_MAX_PAGES = 10;

export interface CometConfig {
  /** The MPC's comet element file, fixed-width. */
  elementsUrl: string;
  /** COBS's observation API, without its query - this adds one. */
  observationsUrl: string;
  userAgent: string;
}

export interface CometRunResult {
  published: boolean;
  comets: number;
  /** How many of them carry a magnitude somebody actually measured. */
  measured: number;
  /** True when the published document was recent enough to leave alone. */
  skipped?: boolean;
  error?: string;
}

/**
 * How recent the published document has to be for a run to leave it alone.
 *
 * The timer that drives this fires every two hours, because that is what
 * CelesTrak's policy requires of the satellite elements. Comets need nothing
 * like it, so without this the same document would be rebuilt twelve times a
 * day and both hosts asked for about a megabyte each time.
 *
 * **Eleven hours, which makes it twice a day**, and the number is set by the
 * consumer rather than by the upstreams. COBS states no rate limit at all, so
 * the question is not what they permit but what could reach anybody: the app's
 * calendar poller sleeps up to twelve hours between wakes and this object is
 * cached at the edge for six, so data fetched more often than twice a day
 * cannot reach a phone any sooner. Eleven rather than twelve so the cycle
 * cannot drift later and later and drop to once a day whenever the timer lands
 * a few minutes shy.
 *
 * Measured before choosing it: across every comet COBS carries, reports arrive
 * at about 1.65 an hour, and for the two comets currently bright enough to
 * matter, removing a whole report moves the fortnight median by 0.000
 * magnitudes. Hourly polling would transfer a megabyte to change nothing.
 *
 * The age comes from the published document itself rather than from local
 * state, which keeps the machine disposable - the same reasoning that puts the
 * breaker and the health record in R2.
 */
const COMETS_MIN_AGE_MILLIS = 11 * 60 * 60 * 1000;

/**
 * A plain fetch with a name attached, which says what went wrong when nothing
 * answers.
 *
 * Redirects are not followed, for the same reason the breaker does not follow
 * them: a followed 301 arrives as a 200 from wherever it pointed, and the whole
 * value of a 301 is that it says the URL is legacy. `www.minorplanetcenter.net`
 * answers 403 to some clients and redirects `/data` elsewhere, which is why
 * `data.minorplanetcenter.net` is the host used.
 */
async function fetchText(
  alerting: Alerting,
  url: string,
  userAgent: string,
): Promise<string> {
  const response = await fetchOrExplain(alerting.fetch, url, {
    headers: { "User-Agent": userAgent },
    redirect: "manual",
    signal: upstreamSignal(),
  });
  if (!response.ok) {
    throw new Error(`HTTP ${response.status} from ${url}`);
  }
  return response.text();
}

/** One page of the observation window, as a URL. */
function observationsUrl(base: string, now: Date, page: number): string {
  const from = new Date(now.getTime() - OBSERVATION_WINDOW_DAYS * 24 * 60 * 60 * 1000);
  const url = new URL(base);
  url.searchParams.set("format", "json");
  url.searchParams.set("from_date", from.toISOString().slice(0, 10));
  url.searchParams.set("length", String(COBS_PAGE_SIZE));
  url.searchParams.set("page", String(page));
  return url.toString();
}

/**
 * The fortnight of observations, or none and the reason if COBS cannot be
 * read.
 *
 * Softer than the elements, on the same reasoning `readTrains` uses: without
 * elements there are no comets at all, but without observations there are still
 * comets - the app falls back to the predicted magnitude and says so. Losing
 * the measurements should cost this run its measurements and not its comets.
 * It is still not a success, so the reason comes back for the run to record.
 */
async function readObservations(
  alerting: Alerting,
  config: CometConfig,
  now: Date,
): Promise<{ observations: Map<string, CobsObservation[]>; failure: string | null }> {
  const merged = new Map<string, CobsObservation[]>();

  try {
    let pages = 1;
    for (let page = 1; page <= Math.min(pages, COBS_MAX_PAGES); page += 1) {
      const body = await fetchText(
        alerting,
        observationsUrl(config.observationsUrl, now, page),
        config.userAgent,
      );
      if (page === 1) pages = cobsPageCount(body);

      for (const [key, observations] of parseCobsObservations(body)) {
        merged.set(key, [...(merged.get(key) ?? []), ...observations]);
      }
    }
  } catch (error) {
    const message = explainFailure(error);
    console.warn(`no observed magnitudes this run: ${message}`);
    return { observations: new Map(), failure: message };
  }

  return { observations: merged, failure: null };
}

/**
 * How old a measurement may be and still be carried forward when COBS cannot
 * be read: as old as the longest window a working COBS is ever read over.
 *
 * Measured from the measurement's own newest report, which is also what the
 * app ages it by, so carrying it changes nothing about how old it looks - the
 * app already stops trusting it at the user's own limit, a week by default.
 * The bound is for the document: a reading a working COBS would no longer have
 * used must not go on deciding which comets are published.
 */
const OBSERVATION_CARRY_MILLIS = OBSERVATION_WINDOW_DAYS * 24 * 60 * 60 * 1000;

/**
 * The published document, or null if there is none or it cannot be read.
 *
 * A document that cannot be parsed is treated as absent, so a corrupt object
 * gets replaced on the next run rather than freezing the source forever.
 */
async function readPublished(store: ObjectStore): Promise<Partial<CometsDocument> | null> {
  try {
    const stored = await store.get(COMETS_KEY);
    return stored === null ? null : (JSON.parse(stored) as Partial<CometsDocument>);
  } catch {
    return null;
  }
}

/** How old the published document is, or null if that cannot be told. */
function publishedAgeMillis(published: Partial<CometsDocument> | null, now: Date): number | null {
  const updated = Number(published?.updated);
  return Number.isFinite(updated) ? now.getTime() - updated * 1000 : null;
}

/** The measurements in [published] still recent enough to carry forward. */
function carriedObservations(
  published: Partial<CometsDocument> | null,
  now: Date,
): Map<string, ObservedMagnitude> {
  const carried = new Map<string, ObservedMagnitude>();
  for (const comet of Array.isArray(published?.comets) ? published.comets : []) {
    const observed = comet?.observed;
    if (typeof comet?.key !== "string" || observed === null || observed === undefined) continue;
    const age = now.getTime() - observed.atMillis;
    if (age >= 0 && age <= OBSERVATION_CARRY_MILLIS) carried.set(comet.key, observed);
  }
  return carried;
}

/**
 * One comet run: elements, observations, published document.
 *
 * Sequential like the CelesTrak run, and for a milder version of the same
 * reason: two academic hosts should not be asked for large documents at the
 * same instant by the same client.
 *
 * Does nothing at all if the published document is recent enough. This shares
 * a two-hourly timer with the satellite elements, which need that cadence and
 * comets do not - see [COMETS_MIN_AGE_MILLIS].
 */
export async function runComets(
  store: ObjectStore,
  alerting: Alerting,
  config: CometConfig,
  now: () => Date = () => new Date(),
): Promise<CometRunResult> {
  try {
    const previous = await readPublished(store);
    const age = publishedAgeMillis(previous, now());
    if (age !== null && age >= 0 && age < COMETS_MIN_AGE_MILLIS) {
      return { published: false, comets: 0, measured: 0, skipped: true };
    }

    const elements = parseCometEls(
      await fetchText(alerting, config.elementsUrl, config.userAgent),
    );
    if (elements.length === 0) {
      throw new Error(`${config.elementsUrl} parsed to no comets at all`);
    }

    // Without COBS, the measurements already published stand in for comets
    // still listed, rather than a document of predictions alone replacing one
    // that had measured magnitudes. The run is then recorded as degraded and
    // the maintainer told, where it used to say ok and nothing at all.
    const { observations, failure } = await readObservations(alerting, config, now());
    const carried = failure === null ? new Map() : carriedObservations(previous, now());
    const document = buildComets(elements, observations, now().getTime(), carried);

    await store.put(COMETS_KEY, JSON.stringify(document), {
      contentType: "application/json",
      cacheControl: COMETS_CACHE_CONTROL,
    });

    const outcome =
      failure === null
        ? { ok: true as const }
        : {
            ok: true as const,
            degraded:
              `published without new measured magnitudes, carrying forward ` +
              `${document.comets.filter((comet) => comet.observed !== null).length} ` +
              `from the previous document: ${failure}`,
          };
    await recordOutcome(store, COMETS_SOURCE, outcome, now());
    await reportFailure(store, alerting, COMETS_SOURCE, outcome, now());

    return {
      published: true,
      comets: document.comets.length,
      measured: document.comets.filter((comet) => comet.observed !== null).length,
    };
  } catch (error) {
    const message = explainFailure(error);

    try {
      const outcome = { ok: false, error: message } as const;
      await recordOutcome(store, COMETS_SOURCE, outcome, now());
      await reportFailure(store, alerting, COMETS_SOURCE, outcome, now());
    } catch (recording) {
      const also = explainFailure(recording);
      return {
        published: false,
        comets: 0,
        measured: 0,
        error: `${message} (the health record could not be written either: ${also})`,
      };
    }

    return { published: false, comets: 0, measured: 0, error: message };
  }
}
