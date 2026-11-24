// Vite's `?raw` suffix imports a file's text as a string. The Workers test
// pool has no filesystem to read it from at run time, so this is how a test
// reads `wrangler.jsonc`.
declare module "*?raw" {
  const content: string;
  export default content;
}
