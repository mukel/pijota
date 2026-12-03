# Browser-injected scripts

These run inside the real browser via `BrowserSession` (`BrowserBackend.evaluate`).

## Committed (small, in the repo)

| file | purpose | license |
|------|---------|---------|
| `Readability.js` | Mozilla Readability (Firefox Reader View engine) | Apache-2.0 |
| `reader.js` | runs Readability on a clone of the rendered DOM | n/a |
| `extract-page.js` | visible-only DOM walk → markdown (tier 2) | n/a |
| `extract-search.js` | Google results → markdown | n/a |
| `dismiss-consent.js` | best-effort consent/cookie wall dismissal | n/a |
| `extract-pdf.js` | PDF text layer → markdown via PDF.js | n/a |

## Downloaded at build time (**not** committed)

`pdf.min.mjs` and `pdf.worker.min.mjs` (PDF.js, **Apache-2.0**, the legacy build) are fetched into the
classpath (`target/classes/browser/`) during the `generate-resources` phase by the
`download-maven-plugin` (see `pom.xml`), exactly like the web-UI libraries in
`web/vendor/`. Both are **version-pinned** (`pdfjs.version` in `pom.xml`) and
**sha512-verified** (the build fails if the bytes don't match) and cached after the
first fetch so rebuilds work offline.

PDF.js ships only ES modules (since 4.0). `BrowserSession` hands both sources to the
blank page as strings, and `extract-pdf.js` imports the library from a Blob URL and
gives PDF.js the worker the same way, so the page needs no served file.

### Updating PDF.js

Bump `pdfjs.version` in `pom.xml`, then update both `<sha512>` values (the build
prints the expected vs actual on a mismatch, or run `sha512sum` on the downloaded
files under `target/classes/browser/`).
