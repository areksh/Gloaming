/**
 * Which cron expression drives which source.
 *
 * In a module of their own so that a test can hold them against
 * `triggers.crons` in `wrangler.jsonc`. The two must stay byte-identical: a
 * schedule registered there without a branch here fires on time and does
 * nothing, and a branch here for a schedule not registered there never runs.
 * Issue 10 in `docs/architecture.md` is what that silence once looked like.
 */
export const AURORAWATCH_CRON = "*/3 * * * *";
export const SWPC_CRON = "*/5 * * * *";
