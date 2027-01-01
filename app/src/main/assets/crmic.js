// Injected into claude.ai pages. Adds a mic button that takes the send
// button's place while the message box is empty. Tapping it asks the native app (CRNative) to run Android's
// speech recognizer; the native side calls window.__crDictated(text) back.
(function () {
  if (window.__crMic) return;
  window.__crMic = true;

  const ICON =
    '<svg width="20" height="20" viewBox="0 0 24 24" fill="currentColor"><path d="M12 14c1.66 0 3-1.34 3-3V5c0-1.66-1.34-3-3-3S9 3.34 9 5v6c0 1.66 1.34 3 3 3zm5.3-3c0 3-2.54 5.1-5.3 5.1S6.7 14 6.7 11H5c0 3.41 2.72 6.23 6 6.72V21h2v-3.28c3.28-.48 6-3.3 6-6.72h-1.7z"/></svg>';

  let editor = null;

  function log(text) {
    try { window.CRNative && CRNative.log(String(text).slice(0, 4000)); } catch (e) {}
  }

  const btn = document.createElement("button");
  btn.type = "button";
  btn.id = "cr-mic";
  btn.setAttribute("aria-label", "Dictate");
  btn.innerHTML = ICON;
  btn.addEventListener("pointerdown", (e) => e.preventDefault());
  btn.addEventListener("click", () => {
    btn.style.opacity = "0.5";
    try { CRNative.dictate(); } catch (e) { btn.style.opacity = "1"; alert("Dictation bridge unavailable: " + e); }
  });

  // Regular chat has its own "Dictate" button, which needs the in-page mic
  // (blocked in WebView). Route its clicks to the native recognizer instead.
  document.addEventListener(
    "click",
    (e) => {
      const t = e.target && e.target.closest && e.target.closest('button[aria-label="Dictate"]');
      if (!t || t === btn) return;
      e.preventDefault();
      e.stopPropagation();
      e.stopImmediatePropagation();
      log("intercepted page Dictate click");
      editor = findEditor();
      try { CRNative.dictate(); } catch (err) { alert("Dictation bridge unavailable: " + err); }
    },
    true
  );

  // Called by the native side with the recognized text ("" if cancelled).
  window.__crDictated = function (text) {
    btn.style.opacity = "1";
    if (!text || !editor) return;
    editor.focus();
    if (!document.execCommand("insertText", false, text) && editor.value !== undefined) {
      editor.value += text;
    }
  };

  function describe(el) {
    const cs = getComputedStyle(el);
    const r = el.getBoundingClientRect();
    return el.tagName.toLowerCase() + (el.id ? "#" + el.id : "") +
      "[role=" + (el.getAttribute("role") || "") + "][aria=" + (el.getAttribute("aria-label") || "") +
      "] rad=" + cs.borderTopLeftRadius + " " + Math.round(r.width) + "x" + Math.round(r.height) +
      "@" + Math.round(r.left) + "," + Math.round(r.top);
  }

  let lastDump = "";
  function dump(why, ed, box) {
    const lines = [why + ": editor " + (ed ? describe(ed) : "none")];
    if (ed) {
      let n = ed;
      for (let i = 0; i < 7 && n.parentElement; i++) { n = n.parentElement; lines.push("  anc" + i + " " + describe(n)); }
    }
    if (box) for (const b of box.querySelectorAll("button")) lines.push("  btn " + describe(b));
    const out = lines.join("\n");
    if (out !== lastDump) { lastDump = out; log(out); }
  }

  function findEditor() {
    let best = null;
    for (const el of document.querySelectorAll('div[contenteditable="true"], textarea')) {
      const r = el.getBoundingClientRect();
      if (r.width < 100 || r.height < 10) continue;
      if (!best || r.bottom > best.getBoundingClientRect().bottom) best = el;
    }
    return best;
  }

  function composerBox(el) {
    let n = el;
    for (let i = 0; i < 8 && n.parentElement; i++, n = n.parentElement) {
      const cs = getComputedStyle(n);
      if (parseFloat(cs.borderTopLeftRadius) >= 12 && n.getBoundingClientRect().height > 40) return n;
    }
    return el.parentElement;
  }

  // True if the element is really on screen and tappable (not hidden by
  // opacity/overflow/zero size): the topmost element at its centre is it.
  function isVisible(el) {
    const r = el.getBoundingClientRect();
    if (r.width < 4 || r.height < 4) return false;
    const cx = r.left + r.width / 2, cy = r.top + r.height / 2;
    if (cx < 0 || cy < 0 || cx > innerWidth || cy > innerHeight) return true; // off-screen: can't tell
    const hit = document.elementFromPoint(cx, cy);
    return !!hit && (el === hit || el.contains(hit));
  }

  function opaqueBackground(el) {
    for (let n = el; n; n = n.parentElement) {
      const c = getComputedStyle(n).backgroundColor;
      if (c && c !== "transparent" && c !== "rgba(0, 0, 0, 0)") return c;
    }
    return "#1a1a1a";
  }

  // The real "Send" button (not "More send options"), else the best guess.
  function pickSend(box) {
    const all = [...box.querySelectorAll("button")].filter((b) => b !== btn && isVisible(b));
    const exact = all.filter((b) => {
      const l = b.getAttribute("aria-label") || "";
      return /^send/i.test(l) && !/option/i.test(l);
    });
    // No guessing: falling back to "rightmost button" picks the + button.
    return exact[exact.length - 1] || null;
  }

  function hasAttachments(box) {
    return [...box.querySelectorAll("button")].some((b) =>
      /^remove /i.test(b.getAttribute("aria-label") || "")
    );
  }

  function editorEmpty() {
    return !editor || (editor.value !== undefined ? editor.value : editor.textContent || "").trim() === "";
  }

  // The mic takes the send button's place while the message box is empty
  // (like regular chat) and gives it back as soon as there is text to send.
  function mount() {
    // Our own button sits over Send; let hit-testing see through it, or Send
    // looks hidden and the mic flickers off and on.
    btn.style.pointerEvents = "none";
    try { mountInner(); } finally { btn.style.pointerEvents = "auto"; }
  }

  function mountInner() {
    editor = findEditor();
    if (!editor) { dump("mount", null, null); return; }
    const box = composerBox(editor);
    if (!box) { dump("mount-nobox", editor, null); return; }
    const own = [...box.querySelectorAll('button[aria-label="Dictate"]')].some((b) => b !== btn);
    if (own) {
      if (btn.parentElement) btn.remove();
      dump("page-has-own-dictate", editor, box);
      return;
    }
    const send = pickSend(box);
    const stopping = [...box.querySelectorAll("button")].some(
      (b) => b !== btn && /stop/i.test(b.getAttribute("aria-label") || "") && isVisible(b)
    );
    if (!send || stopping || !editorEmpty() || hasAttachments(box)) {
      if (btn.parentElement) btn.remove();
      dump("mic-hidden send=" + (send ? describe(send) : "none") + " stopping=" + stopping +
           " empty=" + editorEmpty() + " attach=" + hasAttachments(box), editor, box);
      return;
    }

    if (getComputedStyle(box).position === "static") box.style.position = "relative";
    const br = box.getBoundingClientRect();
    const sr = send.getBoundingClientRect();
    const scs = getComputedStyle(send);
    const sbg = scs.backgroundColor;
    const bg = sbg && sbg !== "transparent" && sbg !== "rgba(0, 0, 0, 0)" ? sbg : opaqueBackground(box);
    btn.style.cssText =
      "position:absolute;z-index:10;display:flex;align-items:center;justify-content:center;" +
      "padding:0;border:none;cursor:pointer;" +
      "width:" + Math.round(sr.width) + "px;height:" + Math.round(sr.height) + "px;" +
      "left:" + Math.round(sr.left - br.left - box.clientLeft) + "px;" +
      "top:" + Math.round(sr.top - br.top - box.clientTop) + "px;" +
      "border-radius:" + scs.borderTopLeftRadius + ";background:" + bg + ";color:" + scs.color + ";";
    if (btn.parentElement !== box) box.appendChild(btn);
    dump("mic-over-send send=" + describe(send), editor, box);
  }

  log("crmic loaded on " + location.href);
  // The page re-renders (and swaps whole screens), which drops the button.
  // Re-attach on the very next frame after any DOM change, so it doesn't
  // visibly blink away, with a slow timer as a safety net.
  let pending = false;
  function schedule() {
    if (pending) return;
    pending = true;
    requestAnimationFrame(() => { pending = false; mount(); });
  }
  new MutationObserver(schedule).observe(document.documentElement, {
    childList: true, subtree: true, characterData: true,
  });
  document.addEventListener("input", schedule, true);
  document.addEventListener("keyup", schedule, true);
  window.addEventListener("popstate", schedule);
  window.addEventListener("resize", schedule);
  setInterval(mount, 1000);
  schedule();
})();
