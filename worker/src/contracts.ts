/**
 * Shapes that more than one component has to agree on.
 *
 * These live apart from the code that writes them because the CelesTrak source
 * no longer runs in the Worker - it runs on a host outside Cloudflare (see
 * ADR-0008) and writes its own health record into the same bucket, which the
 * Worker then composes into `health.json` without knowing or caring where it
 * came from. Keeping the shapes in a file with no imports and no runtime
 * dependencies means both sides can share them without either dragging the
 * other's globals along.
 */

export const HEALTH_SCHEMA = 1;

export type Transition = "none" | "failed" | "recovered";

export interface SourceHealth {
  source: string;
  /**
   * `ok`, `degraded` and `failing` record what the last attempt did. Degraded
   * is a run that published, but without part of what it normally carries -
   * comets without COBS's measurements - and says why in `last_error`. `stale`
   * is different in kind: it means nothing has been attempted recently enough
   * for the last result to be worth believing, and it is decided when the
   * document is composed rather than stored.
   */
  state: "ok" | "degraded" | "failing" | "stale";
  last_success: string | null;
  last_error: string | null;
  last_error_at: string | null;
  consecutive_failures: number;
}

export interface Health {
  schema: number;
  generated: string;
  sources: Record<string, SourceHealth>;
}
