// extract-pdf.js: extract a PDF's text layer as markdown, in the page, via the bundled (downloaded) PDF.js.
//
// A function, which BrowserSession.extractPdf calls with the sources of pdf.min.mjs and pdf.worker.min.mjs (PDF.js
// ships only ES modules since 4.0) and the PDF's bytes in base64; BrowserBackend.evaluate awaits the promise.
//
// Returns a markdown-ish string (pages separated by `---`). Digital / text-layer PDFs only; a scanned (image-only)
// PDF has no text layer and yields little; the caller falls back to a native attachment / note in that case.
(async (lib, worker, base64) => {
  // Both modules are imported from Blob URLs, so the blank page needs no served file. PDF.js starts the worker itself,
  // and runs on the main thread (slower, but works) when it cannot.
  const url = (src) => URL.createObjectURL(new Blob([src], { type: "text/javascript" }));
  let pdfjsLib;
  try {
    pdfjsLib = await import(url(lib));
  } catch (e) {
    return "[pdf.js failed to load: " + (e && e.message ? e.message : e) + "]";
  }
  pdfjsLib.GlobalWorkerOptions.workerSrc = url(worker);

  let doc;
  try {
    const bin = atob(base64);
    const bytes = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
    doc = await pdfjsLib.getDocument({ data: bytes, disableFontFace: true, isEvalSupported: false }).promise;
  } catch (e) {
    return "[pdf parse failed: " + (e && e.message ? e.message : e) + "]";
  }

  const MAX_PAGES = 300;
  const pages = [];
  const n = Math.min(doc.numPages, MAX_PAGES);
  for (let p = 1; p <= n; p++) {
    const page = await doc.getPage(p);
    const tc = await page.getTextContent();
    // group glyph runs into lines by their y position so reading order survives
    const lines = [];
    let line = [];
    let lastY = null;
    for (const it of tc.items) {
      const y = it.transform ? Math.round(it.transform[5]) : lastY;
      if (lastY !== null && y !== null && Math.abs(y - lastY) > 2 && line.length) {
        lines.push(line.join(""));
        line = [];
      }
      line.push(it.str || "");
      if (it.hasEOL) {
        lines.push(line.join(""));
        line = [];
        lastY = null;
        continue;
      }
      lastY = y;
    }
    if (line.length) lines.push(line.join(""));
    pages.push(lines.join("\n").replace(/[ \t]+$/gm, "").trim());
  }
  return pages.filter(Boolean).join("\n\n---\n\n");
})
