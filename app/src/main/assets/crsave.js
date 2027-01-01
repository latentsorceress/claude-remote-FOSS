// Injected into every frame. Files the page builds in memory (blob: URLs) only
// exist inside the page, so Android can't download them. This remembers each
// blob and hands its bytes to the native app (CRNative) when a download starts.
(function () {
  if (window.__crSave) return;

  const CHUNK = 384 * 1024;
  const KEEP_AFTER_REVOKE_MS = 60000;
  const blobs = new Map();
  const names = new Map();

  // Pages often revoke the URL right after the click, before the native side
  // hears about the download, so keep the blob itself for a little longer.
  const create = URL.createObjectURL;
  URL.createObjectURL = function (obj) {
    const url = create.apply(URL, arguments);
    if (obj instanceof Blob) blobs.set(url, obj);
    return url;
  };
  const revoke = URL.revokeObjectURL;
  URL.revokeObjectURL = function (url) {
    setTimeout(() => { blobs.delete(url); names.delete(url); }, KEEP_AFTER_REVOKE_MS);
    return revoke.apply(URL, arguments);
  };

  // The file name is only on the link's download attribute.
  function remember(a) {
    if (!a || !a.href) return;
    // New windows are never shown in this app, so a blob opened in one would
    // be invisible. Download it instead.
    if (a.target === "_blank" && a.href.startsWith("blob:") && !a.hasAttribute("download")) {
      a.setAttribute("download", "");
    }
    if (a.download) names.set(a.href, a.download);
  }
  const open = window.open;
  window.open = function (url) {
    if (url && String(url).startsWith("blob:")) {
      const a = document.createElement("a");
      a.href = url;
      a.download = "";
      a.click();
      return null;
    }
    return open.apply(window, arguments);
  };
  const click = HTMLElement.prototype.click;
  HTMLAnchorElement.prototype.click = function () {
    remember(this);
    return click.apply(this, arguments);
  };
  document.addEventListener("click", (e) => {
    const t = e.composedPath()[0];
    remember(t && t.closest && t.closest("a[href]"));
  }, true);

  function toBase64(blob) {
    return new Promise((resolve, reject) => {
      const r = new FileReader();
      r.onload = () => resolve(r.result.slice(r.result.indexOf(",") + 1));
      r.onerror = () => reject(r.error);
      r.readAsDataURL(blob);
    });
  }

  async function send(token, url, blob) {
    // False if another frame already answered, or the app never asked.
    if (!CRNative.saveBegin(token, names.get(url) || "", blob.type || "", "", blob.size)) return;
    if (await sendBytes(token, blob)) CRNative.saveEnd(token);
  }

  async function sendBytes(token, blob) {
    for (let at = 0; at < blob.size; at += CHUNK) {
      if (!CRNative.saveChunk(token, await toBase64(blob.slice(at, at + CHUNK)))) return false;
    }
    return true;
  }

  // Announce the file as soon as the headers are in, so the app can ask where
  // to save it while the rest is still arriving.
  async function sendResponse(token, url, r) {
    if (!r.ok) throw new Error("HTTP " + r.status);
    // A compressed response declares its compressed size, which is no use here.
    const size = r.headers.get("content-encoding") ? 0 : Number(r.headers.get("content-length")) || 0;
    if (!CRNative.saveBegin(token, names.get(url) || "", r.headers.get("content-type") || "",
                            r.headers.get("content-disposition") || "", size)) return;
    const reader = r.body.getReader();
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      if (!(await sendBytes(token, new Blob([value])))) { reader.cancel(); return; }
    }
    CRNative.saveEnd(token);
  }

  function save(token, url) {
    const blob = blobs.get(url);
    if (blob) {
      send(token, url, blob).catch((e) => CRNative.saveFailed(token, String(e)));
      return;
    }
    if (window === top && url.startsWith(location.origin + "/")) {
      // claude.ai's own files: fetch as the page, so the login applies.
      fetch(url, { credentials: "include" })
        .then((r) => sendResponse(token, url, r))
        .catch((e) => CRNative.saveFailed(token, String(e)));
      return;
    }
    // The blob may belong to an embedded frame; pass the request down.
    for (let i = 0; i < frames.length; i++) {
      frames[i].postMessage({ __crSave: { token: token, url: url } }, "*");
    }
  }

  // Only the app knows a valid token, so a forged message achieves nothing.
  window.addEventListener("message", (e) => {
    const m = e.data && e.data.__crSave;
    if (!m) return;
    e.stopImmediatePropagation();
    if (e.source === parent && typeof m.url === "string") save(m.token, m.url);
  }, true);

  Object.defineProperty(window, "__crSave", { value: save });
  Object.defineProperty(window, "__crName", { value: (url) => names.get(url) || "" });
})();
