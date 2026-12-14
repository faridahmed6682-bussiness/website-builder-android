// Phone preview loader (this app's own code).
//
// Renders a React + TypeScript + Tailwind v4 project inside the
// preview WebView with no build step and no network: Sucrase strips
// types/JSX, relative imports become blob: modules, bare react*
// imports resolve through the host page import map to bundled
// assets, and Tailwind utilities are compiled by the bundled
// @tailwindcss/browser build. This is an APPROXIMATE preview, not
// Vite output.
//
// Never a silent blank page: plain CSS always applies (even when
// Tailwind is not wanted or fails), "@/..." aliases and CSS
// modules are approximated, require() is rewritten, unsupported
// packages are stubbed with a visible banner naming them (the
// rest of the site still renders), console errors and runtime
// errors show in a dismissible banner, and an entry that renders
// nothing is reported instead of leaving a white page.
//
// Structured reports go to the Android side as console lines with
// the __WB_PREVIEW__ prefix (captured into the preview/agent log).
import { transform } from "./sucrase.js";

const SUPPORTED_BARE = new Set([
  "react",
  "react-dom",
  "react-dom/client",
  "react/jsx-runtime",
  "react/jsx-dev-runtime",
]);
const CODE_EXT = [".tsx", ".jsx", ".ts", ".js", ".mjs", ".mts", ".cts"];
const CSS_EXT = [".css", ".scss", ".sass", ".less"];
const ASSET_EXT = [
  ".png", ".jpg", ".jpeg", ".webp", ".gif", ".svg", ".ico",
  ".woff", ".woff2", ".ttf", ".otf", ".mp4", ".webm", ".mp3",
  ".wav", ".pdf", ".txt", ".md", ".avif",
];
const TAILWIND_CDN =
  "https://cdn.jsdelivr.net/npm/@tailwindcss/browser@4.3.5";

function report(level, message) {
  try {
    const line = "__WB_PREVIEW__ " +
      JSON.stringify({ level: level, message: String(message) });
    (console[level] || console.log).call(console, line);
  } catch (_) { /* logging must never break the preview */ }
}

// ---- visible banner (console/runtime errors must be seen) ----
let bannerEl = null;
let bannerTextEl = null;
let bannerTag = null;
const bannerLines = [];
function showBanner(text, tag) {
  try {
    if (!document.body) return;
    if (!bannerEl) {
      bannerEl = document.createElement("div");
      bannerEl.setAttribute("style",
        "position:fixed;left:0;right:0;top:0;z-index:2147483647;" +
        "background:#7f1d1d;color:#fff;font:13px/1.45 system-ui,sans-serif;" +
        "padding:10px 36px 10px 12px;white-space:pre-wrap;" +
        "word-break:break-word;max-height:40vh;overflow:auto");
      bannerTextEl = document.createElement("div");
      bannerEl.appendChild(bannerTextEl);
      const close = document.createElement("button");
      close.textContent = "×";
      close.setAttribute("aria-label", "Dismiss preview message");
      close.setAttribute("style",
        "position:absolute;top:2px;right:6px;background:none;" +
        "border:none;color:#fff;font-size:20px;line-height:1;" +
        "padding:6px;cursor:pointer");
      close.addEventListener("click", () => {
        bannerLines.length = 0;
        bannerTag = null;
        if (bannerEl) bannerEl.remove();
        bannerEl = null;
        bannerTextEl = null;
      });
      bannerEl.appendChild(close);
      document.body.appendChild(bannerEl);
    }
    const line = String(text).slice(0, 600);
    if (!bannerLines.includes(line)) {
      bannerLines.push(line);
      while (bannerLines.length > 5) bannerLines.shift();
    }
    bannerTag = tag || bannerTag;
    bannerTextEl.textContent = bannerLines.join("\n");
  } catch (_) { /* banner must never break the preview */ }
}
function hideBanner(tag) {
  if (bannerTag !== tag || !bannerEl) return;
  bannerLines.length = 0;
  bannerTag = null;
  bannerEl.remove();
  bannerEl = null;
  bannerTextEl = null;
}

// Tailwind compile-failure recovery state (see emitCss below).
let tailwindStyleEl = null;
let tailwindRetried = false;
function simplifyTailwindStyle(reason) {
  if (!tailwindStyleEl || tailwindRetried) return false;
  tailwindRetried = true;
  // The bundled compiler throws on @apply of unknown utilities,
  // @plugin/@config, and any non-Tailwind @import; one bad
  // directive must not cost every utility class. Retry with the
  // bare import (custom CSS still applies via the plain copy).
  tailwindStyleEl.textContent = '@import "tailwindcss";';
  report("warn", "tailwind compile failed (" + reason +
    "); retried with bare @import \"tailwindcss\" so utilities " +
    "still generate. Custom @theme/@apply rules may be missing.");
  return true;
}

// Forward page console + errors to the Android log AND show
// errors in the preview. Originals are still called, so
// onConsoleMessage also sees the raw lines.
(function hookConsoleAndErrors() {
  for (const level of ["log", "info", "warn", "error", "debug"]) {
    const original = console[level].bind(console);
    console[level] = function (...args) {
      original(...args);
      const text = args.map((a) => {
        if (typeof a === "string") return a;
        if (a instanceof Error) return a.stack || a.message;
        try { return JSON.stringify(a); } catch (_) { return String(a); }
      }).join(" ");
      if (text.startsWith("__WB_PREVIEW__")) return;
      report(level === "debug" ? "log" : level, text);
      if (level === "error") showBanner("Preview error: " + text);
    };
  }
  window.addEventListener("error", (e) => {
    // Resource load failures (img/script/link) fire on the
    // element and only reach a capture-phase listener.
    const target = e.target;
    if (target && target !== window && target.tagName) {
      const url = target.src || target.href || "";
      if (url && !String(url).includes("__wb_preview")) {
        report("warn", "preview resource failed to load: " +
          target.tagName.toLowerCase() + " " + url);
        if (target.tagName === "SCRIPT" || target.tagName === "LINK") {
          showBanner("Preview could not load: " + url);
        }
      }
      return;
    }
    report("error", "window.onerror: " + (e.message || e.type) +
      (e.filename ? " (" + e.filename + ":" + e.lineno + ")" : ""));
    showBanner("Preview error: " + (e.message || "unknown error"));
  }, true);
  window.addEventListener("unhandledrejection", (e) => {
    const reason = e.reason && e.reason.message
      ? e.reason.message : String(e.reason);
    if (/tailwind|@apply|@import|browser build does not support/i
        .test(reason) && simplifyTailwindStyle(reason)) {
      return;
    }
    report("error", "unhandledrejection: " + reason);
    showBanner("Preview error: " + reason);
  });
})();

function showOverlay(title, lines) {
  const el = document.createElement("div");
  el.setAttribute("style",
    "font:14px/1.55 system-ui,sans-serif;padding:20px 16px;color:#111;" +
    "background:#fff;min-height:100vh;box-sizing:border-box");
  const h = document.createElement("h1");
  h.textContent = title;
  h.setAttribute("style", "font-size:18px;margin:0 0 10px");
  el.appendChild(h);
  for (const line of lines) {
    const p = document.createElement("p");
    p.textContent = line;
    p.setAttribute("style", "margin:0 0 8px;white-space:pre-wrap;" +
      "word-break:break-word");
    el.appendChild(p);
  }
  document.body.replaceChildren(el);
  bannerEl = null;
  bannerTextEl = null;
  bannerLines.length = 0;
}

function extOf(path) {
  const i = path.lastIndexOf(".");
  return i < 0 ? "" : path.slice(i).toLowerCase();
}

function normalizePath(path) {
  const out = [];
  for (const seg of path.split("/")) {
    if (seg === "" || seg === ".") continue;
    if (seg === "..") out.pop();
    else out.push(seg);
  }
  return out.join("/");
}

function dirOf(path) {
  return path.includes("/") ? path.slice(0, path.lastIndexOf("/")) : "";
}

// Resolve a project-relative candidate (no leading ./) against
// the text-file map, trying extensions and index files. Binary
// assets are not in files.json; they are served from disk on
// this origin, so an asset-extension path resolves even when
// absent from the text map. Case-insensitive fallback: generated
// code often imports "./app" for App.tsx on a case-sensitive FS.
function resolveCandidate(joined, files, lowerMap) {
  const candidates = [joined];
  for (const ext of CODE_EXT.concat(CSS_EXT, [".json", ".module.css"])) {
    candidates.push(joined + ext);
  }
  for (const ext of CODE_EXT.concat(CSS_EXT)) {
    candidates.push(joined + "/index" + ext);
  }
  for (const c of candidates) {
    if (Object.prototype.hasOwnProperty.call(files, c)) return c;
    const actual = lowerMap.get(c.toLowerCase());
    if (actual) return actual;
    if (ASSET_EXT.includes(extOf(c)) && c === joined) return c;
  }
  return null;
}

function resolveRelative(fromFile, spec, files, lowerMap) {
  const base = dirOf(fromFile);
  const joined = spec.startsWith("/")
    ? normalizePath(spec)
    : normalizePath((base ? base + "/" : "") + spec);
  return resolveCandidate(joined, files, lowerMap);
}

// "@/x" and "~/x" are the Vite alias for src/x; a bare spec that
// names a project file ("components/Button", "src/App") also
// resolves instead of blocking the whole preview.
function resolveAliasOrBareFile(spec, files, lowerMap) {
  if (spec.startsWith("@/") || spec.startsWith("~/")) {
    return resolveCandidate(
      normalizePath("src/" + spec.slice(2)), files, lowerMap);
  }
  if (spec === "@" || spec === "~") {
    return resolveCandidate("src/index", files, lowerMap);
  }
  return resolveCandidate(normalizePath(spec), files, lowerMap) ||
    resolveCandidate(normalizePath("src/" + spec), files, lowerMap);
}

const SPEC_RE =
  /(\bfrom\s*|\bimport\s*\(\s*|\bimport\s+)(["'])([^"']+)\2/g;
const REQUIRE_RE = /(?<![\w$.])require\s*\(\s*(["'])([^"']+)\1\s*\)/g;

function specifiersOf(code) {
  const specs = [];
  for (const m of code.matchAll(SPEC_RE)) specs.push(m[3]);
  return specs;
}

// Named/default bindings imported from [spec] in [code], so a
// stub module can statically export exactly those names (a
// missing named export is a link-time SyntaxError = blank page).
function importedNames(code, spec) {
  const names = new Set();
  let wantsDefault = false;
  const esc = spec.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  const clauseRe = new RegExp(
    "(?:\\bimport|\\bexport)\\s+([^;]*?)\\s+from\\s*[\"']" +
      esc + "[\"']", "g");
  for (const m of code.matchAll(clauseRe)) {
    const clause = m[1].trim();
    const brace = clause.match(/\{([^}]*)\}/);
    if (brace) {
      for (const part of brace[1].split(",")) {
        const name = part.trim().split(/\s+as\s+/)[0].trim()
          .replace(/^type\s+/, "");
        if (/^[A-Za-z_$][\w$]*$/.test(name)) names.add(name);
      }
    }
    const beforeBrace = clause.replace(/\{[^}]*\}/, "")
      .replace(/,/g, " ").trim();
    if (/^[A-Za-z_$][\w$]*$/.test(beforeBrace)) wantsDefault = true;
    if (beforeBrace.startsWith("*")) wantsDefault = true;
  }
  return { names: [...names], wantsDefault };
}

// Versatile stand-in for an unsupported package export: callable
// as a component (renders a placeholder), as clsx/classnames
// (joins class strings), as a HOC (returns its argument), and
// property access chains (motion.div, Icons.Foo) return itself.
const STUB_CODE = `
const __wbStub = (() => {
  function joinClasses(args) {
    const out = [];
    for (const a of args) {
      if (!a) continue;
      if (typeof a === "string" || typeof a === "number") out.push(a);
      else if (Array.isArray(a)) out.push(joinClasses(a));
      else if (typeof a === "object") {
        for (const k of Object.keys(a)) if (a[k]) out.push(k);
      }
    }
    return out.filter(Boolean).join(" ");
  }
  function Stub(...args) {
    const first = args[0];
    // Hook-style call (useNavigate(), useStore()): return the
    // callable proxy so the result can be called/chained.
    if (args.length === 0) return proxy;
    if (first == null || typeof first === "string" ||
        typeof first === "number" || typeof first === "boolean" ||
        Array.isArray(first)) {
      // clsx("a", cond && "b") style call: a joined class
      // string is the least harmful approximation.
      return joinClasses(args);
    }
    if (typeof first === "function") return first;
    const React = globalThis.__wbReact;
    if (React && typeof first === "object") {
      const props = first;
      const children = props.children;
      if (children != null) {
        const tag = props.href ? "a" : "div";
        return React.createElement(tag, {
          className: props.className, style: props.style,
          href: props.href || props.to,
        }, children);
      }
      const size = props.size || props.width || 24;
      return React.createElement("svg", {
        width: size, height: props.height || size,
        viewBox: "0 0 24 24", fill: "none", stroke: "currentColor",
        strokeWidth: 2, className: props.className,
        style: props.style, "aria-hidden": true,
      }, React.createElement("circle",
        { cx: 12, cy: 12, r: 9 }));
    }
    return null;
  }
  const proxy = new Proxy(Stub, {
    get(target, prop) {
      if (prop === "then" || prop === "$$typeof" ||
          prop === "_payload" || prop === "_init" ||
          prop === "prototype") return undefined;
      if (prop === Symbol.toPrimitive) return () => "";
      if (prop === Symbol.iterator) {
        return function* () {};
      }
      if (prop === "default") return proxy;
      if (prop in target) return target[prop];
      return proxy;
    },
    construct() { return {}; },
  });
  return proxy;
})();
`;

const JS_RESERVED = new Set([
  "break", "case", "catch", "class", "const", "continue",
  "debugger", "default", "delete", "do", "else", "export",
  "extends", "finally", "for", "function", "if", "import",
  "in", "instanceof", "new", "return", "super", "switch",
  "this", "throw", "try", "typeof", "var", "void", "while",
  "with", "yield", "let", "static", "enum", "await",
  "implements", "package", "protected", "interface",
  "private", "public", "abstract", "boolean", "byte", "char",
  "double", "final", "float", "goto", "int", "long", "native",
  "short", "synchronized", "transient", "volatile",
]);

function stubModule(code) {
  return URL.createObjectURL(
    new Blob([code], { type: "text/javascript" }));
}

function unsupportedStubUrl(code, spec) {
  const { names } = importedNames(code, spec);
  let body = STUB_CODE + "\nexport default __wbStub;\n";
  for (const name of names) {
    if (name !== "default") {
      body += "export const " + name + " = __wbStub;\n";
    }
  }
  return stubModule(body);
}

async function main() {
  window.__wbLoaderStarted = true;
  let data;
  try {
    const res = await fetch("/__wb_preview/files.json");
    if (!res.ok) throw new Error("files.json HTTP " + res.status);
    data = await res.json();
  } catch (e) {
    report("error", "preview files load failed: " + e.message);
    showOverlay("Phone preview could not start", [
      "প্রিভিউয়ের ফাইলগুলো পড়া যায়নি। (" + e.message + ")",
      "Tap the reload button above to try again.",
    ]);
    return;
  }
  const files = data.files || {};
  const entry = data.entry;
  const lowerMap = new Map();
  for (const path of Object.keys(files)) {
    if (!lowerMap.has(path.toLowerCase())) {
      lowerMap.set(path.toLowerCase(), path);
    }
  }
  report("info", "phone preview start: entry=" + entry +
    " files=" + Object.keys(files).length +
    (data.truncated ? " (truncated at cap)" : ""));
  if (!entry || files[entry] == null) {
    report("error", "phone preview entry missing from files: " + entry);
    showOverlay("Phone preview entry not found", [
      "প্রিভিউয়ের শুরুর ফাইলটা পাওয়া যায়নি: " + (entry || "(none)"),
      "The entry file is missing or was too large to include " +
        "in the phone preview. Ask the agent to check " +
        "src/main.tsx and index.html.",
    ]);
    return;
  }

  // ---- index.html: title, root id, linked CSS, inline styles ----
  let rootId = "root";
  let rootClass = "";
  let bodyClass = "";
  const cssChunks = [];
  const externalCssImports = [];
  let tailwindWanted = false;
  let tailwindV3 = false;
  const notes = [];
  const notedOnce = new Set();
  function noteOnce(key, message) {
    if (notedOnce.has(key)) return;
    notedOnce.add(key);
    notes.push(message);
  }

  // Process one stylesheet: detect Tailwind, inline local
  // @imports (relative to this CSS file, not the host page),
  // hoist external @imports, rewrite relative url() assets to
  // project-root paths the host serves from disk.
  function processCss(path, css, seen) {
    let text = css;
    if (/@import\s+["']tailwindcss(?:\/[^"']*)?["']/.test(text)) {
      tailwindWanted = true;
      text = text.replace(
        /@import\s+["']tailwindcss(?:\/[^"']*)?["'][^;]*;/g, "");
    }
    if (/@tailwind\s+(base|components|utilities)\b/.test(text)) {
      tailwindV3 = true;
      tailwindWanted = true;
      text = text.replace(/@tailwind\s+(base|components|utilities);?/g, "");
    }
    if (/@(plugin|config|reference)\b/.test(text)) {
      noteOnce("tw-plugin",
        "Tailwind @plugin/@config/@reference is not supported " +
        "by the bundled browser build and was skipped.");
    }
    text = text.replace(
      /@import\s+(?:url\(\s*)?["']([^"']+)["']\s*\)?([^;]*);/g,
      (whole, spec) => {
        if (/^(https?:)?\/\//.test(spec) || spec.startsWith("data:")) {
          externalCssImports.push(
            '@import url("' + spec.replace(/"/g, "%22") + '");');
          return "";
        }
        const resolved = spec.startsWith("@/") || spec.startsWith("~/")
          ? resolveAliasOrBareFile(spec, files, lowerMap)
          : resolveRelative(path, spec.split("?")[0], files, lowerMap);
        if (resolved && CSS_EXT.includes(extOf(resolved)) &&
            files[resolved] != null) {
          if (seen.has(resolved)) return "";
          seen.add(resolved);
          return processCss(resolved, files[resolved], seen);
        }
        noteOnce("css-import:" + spec,
          "CSS @import \"" + spec + "\" in " + path +
          " could not be resolved in phone preview and was skipped.");
        return "";
      });
    text = text.replace(/url\(\s*(["']?)([^"')]+)\1\s*\)/g,
      (whole, quote, rawUrl) => {
        const url = rawUrl.trim();
        if (/^(data:|https?:|\/\/|blob:|#|\/)/.test(url)) return whole;
        let resolved = null;
        if (url.startsWith("@/") || url.startsWith("~/")) {
          resolved = "src/" + url.slice(2);
        } else {
          const base = dirOf(path);
          resolved = normalizePath(
            (base ? base + "/" : "") + url.split(/[?#]/)[0]);
        }
        const suffix = url.slice(url.split(/[?#]/)[0].length);
        return 'url("/' +
          resolved.split("/").map(encodeURIComponent).join("/") +
          suffix + '")';
      });
    return text;
  }

  function collectCss(path, css) {
    const seen = new Set([path]);
    const text = processCss(path, css, seen);
    if (text.trim()) cssChunks.push(text);
    if ([".scss", ".sass", ".less"].includes(extOf(path))) {
      noteOnce("preprocessor",
        path + " uses a CSS preprocessor; phone preview applies " +
        "it as plain CSS, so nesting/variables may not work.");
    }
    report("info", "preview css collected: " + path);
  }

  const indexHtml = files["index.html"] || "";
  if (indexHtml) {
    const doc = new DOMParser().parseFromString(indexHtml, "text/html");
    if (doc.title) document.title = doc.title;
    const rootEl = doc.querySelector("#root, #app, [id]");
    if (rootEl && rootEl.id) {
      rootId = rootEl.id;
      rootClass = rootEl.getAttribute("class") || "";
    }
    if (doc.body) bodyClass = doc.body.getAttribute("class") || "";
    for (const style of doc.querySelectorAll("style")) {
      if (!style.textContent.trim()) continue;
      if ((style.getAttribute("type") || "")
          .toLowerCase() === "text/tailwindcss") {
        tailwindWanted = true;
      }
      collectCss("index.html", style.textContent);
    }
    for (const link of doc.querySelectorAll('link[rel="stylesheet"]')) {
      const href = (link.getAttribute("href") || "").trim();
      if (!href) continue;
      if (/cdn\.tailwindcss\.com|@tailwindcss\/browser/.test(href)) {
        tailwindWanted = true;
        continue;
      }
      if (/^(https?:)?\/\//.test(href)) {
        externalCssImports.push(
          '@import url("' + href.replace(/"/g, "%22") + '");');
        continue;
      }
      const resolved = resolveRelative(
        "index.html", href.split(/[?#]/)[0], files, lowerMap);
      if (resolved && files[resolved] != null) {
        collectCss(resolved, files[resolved]);
      } else {
        noteOnce("link-css:" + href,
          "Linked stylesheet \"" + href + "\" was not found in " +
          "the project and was skipped in phone preview.");
      }
    }
    if (/cdn\.tailwindcss\.com|@tailwindcss\/browser/.test(indexHtml)) {
      tailwindWanted = true;
    }
  }
  // Tailwind declared as a dependency / config file means the
  // classes in JSX need the compiler even if no CSS import
  // survived (a common generated-project shape).
  try {
    const pkg = files["package.json"]
      ? JSON.parse(files["package.json"]) : null;
    const deps = Object.assign({}, pkg && pkg.dependencies,
      pkg && pkg.devDependencies);
    if (Object.keys(deps).some((d) =>
        d === "tailwindcss" || d.startsWith("@tailwindcss/"))) {
      tailwindWanted = true;
    }
  } catch (_) { /* malformed package.json: preview still tries */ }
  if (Object.keys(files).some((p) =>
      /(^|\/)tailwind\.config\.[a-z]+$/i.test(p))) {
    tailwindWanted = true;
  }

  const root = document.createElement("div");
  root.id = rootId;
  if (rootClass) root.setAttribute("class", rootClass);
  document.body.appendChild(root);
  if (bodyClass) document.body.setAttribute("class", bodyClass);
  // Entries that look up a different conventional id than
  // index.html declares must not createRoot(null) into a blank
  // page; provide the usual aliases as extra mount points.
  const mountPoints = [root];
  for (const aliasId of ["root", "app"]) {
    if (aliasId !== rootId && !document.getElementById(aliasId)) {
      const extra = document.createElement("div");
      extra.id = aliasId;
      document.body.appendChild(extra);
      mountPoints.push(extra);
    }
  }

  // ---- module graph ----
  const unsupported = new Map(); // spec -> Set of importing files
  const visited = new Map(); // path -> blob URL
  const stack = [];

  function noteUnsupported(spec, from) {
    if (!unsupported.has(spec)) unsupported.set(spec, new Set());
    unsupported.get(spec).add(from);
  }

  function namedStubSuffix(code, spec, valueExpr) {
    const { names } = importedNames(code, spec);
    return names.filter((n) => n !== "default")
      .map((n) => "export const " + n + " = " + valueExpr + ";")
      .join("\n");
  }

  // Blob URL for one resolved non-code (or stub) dependency.
  function dependencyUrl(code, spec, resolved, query) {
    if (query.includes("raw")) {
      const text = files[resolved] != null ? files[resolved] : "";
      return stubModule("export default " + JSON.stringify(text) +
        ";\n" + namedStubSuffix(code, spec, "undefined"));
    }
    if (resolved.endsWith(".module.css") ||
        /\.module\.(scss|sass|less)$/.test(resolved)) {
      // CSS modules approximated as global CSS + identity class
      // map (class name -> itself), so the site renders styled
      // instead of the whole preview being blocked.
      const css = files[resolved] || "";
      collectCss(resolved, css);
      const classes = new Set();
      for (const m of css.matchAll(/\.([A-Za-z_][\w-]*)/g)) {
        classes.add(m[1]);
      }
      const map = {};
      for (const c of classes) map[c] = c;
      let body = "const __wbClasses = " + JSON.stringify(map) +
        ";\nexport default __wbClasses;\n";
      for (const c of classes) {
        if (/^[A-Za-z_$][\w$]*$/.test(c) &&
            !JS_RESERVED.has(c)) {
          body += "export const " + c + " = " +
            JSON.stringify(c) + ";\n";
        }
      }
      return stubModule(body);
    }
    if (CSS_EXT.includes(extOf(resolved))) {
      collectCss(resolved, files[resolved] || "");
      return stubModule("export default {};\n" +
        namedStubSuffix(code, spec, "undefined"));
    }
    if (resolved.endsWith(".json")) {
      let parsed;
      try { parsed = JSON.parse(files[resolved]); }
      catch (e) {
        throw new Error("Invalid JSON in " + resolved +
          ": " + e.message);
      }
      let body = "const __wbJson = " + JSON.stringify(parsed) +
        ";\nexport default __wbJson;\n";
      if (parsed && typeof parsed === "object") {
        for (const key of Object.keys(parsed)) {
          if (/^[A-Za-z_$][\w$]*$/.test(key) &&
              !JS_RESERVED.has(key)) {
            body += "export const " + key + " = __wbJson[" +
              JSON.stringify(key) + "];\n";
          }
        }
      }
      return stubModule(body);
    }
    if (ASSET_EXT.includes(extOf(resolved)) || query.includes("url")) {
      const url = "/" + resolved.split("/")
        .map(encodeURIComponent).join("/");
      if (query.includes("react") && resolved.endsWith(".svg")) {
        // SVGR-style import: an <img> component approximation.
        return stubModule(
          "import React from \"react\";\n" +
          "export default function SvgIcon(props) {\n" +
          "  return React.createElement(\"img\", Object.assign(" +
          "{ src: " + JSON.stringify(url) + ", alt: \"\" }, props));\n" +
          "}\n");
      }
      return stubModule("export default " + JSON.stringify(url) +
        ";\n" + namedStubSuffix(code, spec, JSON.stringify(url)));
    }
    return null; // code module: caller recurses
  }

  // Resolve one specifier to a replacement blob URL, or null to
  // leave it as-is (supported bare react* via the import map).
  function replacementFor(code, path, spec) {
    const qIndex = spec.indexOf("?");
    const clean = qIndex < 0 ? spec : spec.slice(0, qIndex);
    const query = qIndex < 0 ? "" : spec.slice(qIndex + 1);
    if (SUPPORTED_BARE.has(clean)) return null;
    let resolved = null;
    if (clean.startsWith(".") || clean.startsWith("/")) {
      resolved = resolveRelative(path, clean, files, lowerMap);
    } else {
      resolved = resolveAliasOrBareFile(clean, files, lowerMap);
    }
    if (!resolved) {
      noteUnsupported(spec, path);
      return unsupportedStubUrl(code, spec);
    }
    const dep = dependencyUrl(code, spec, resolved, query);
    if (dep) return dep;
    return buildModule(resolved);
  }

  // Depth-first, post-order blob creation. Cycles are a named
  // error in v1 (blob module graphs cannot express live-binding
  // cycles without a real bundler).
  function buildModule(path) {
    if (visited.has(path)) return visited.get(path);
    if (stack.includes(path)) {
      throw new Error("Circular import: " +
        stack.concat(path).join(" -> ") +
        ". Break the cycle (move shared code to a third file) " +
        "so the phone preview can load it.");
    }
    const source = files[path];
    if (source == null) throw new Error("Missing file: " + path);
    stack.push(path);
    try {
      const prepared = source.replace(
        /^\s*export\s*=\s*([^;]+);?\s*$/m, "export default $1;");
      let code;
      try {
        code = transform(prepared, {
          transforms: ["typescript", "jsx"],
          jsxRuntime: "automatic",
          production: true,
          filePath: path,
        }).code;
      } catch (e) {
        throw new Error("Transform failed in " + path + ": " + e.message);
      }
      // Vite / Node env shims (textual; documented approximation).
      code = code
        .replace(/\bimport\.meta\.env\b/g,
          "({MODE:'preview',DEV:true,PROD:false,BASE_URL:'/'})")
        .replace(/\bimport\.meta\.url\b/g,
          "(location.origin + " + JSON.stringify("/" + path) + ")")
        .replace(/\bprocess\.env\.NODE_ENV\b/g, '"production"')
        .replace(/\bprocess\.env\b/g, "({NODE_ENV:'production'})");
      if (!/(?:const|let|var|function)\s+__dirname\b/.test(code)) {
        code = code.replace(/\b__dirname\b/g,
          JSON.stringify("/" + dirOf(path)));
      }
      if (!/(?:const|let|var|function)\s+__filename\b/.test(code)) {
        code = code.replace(/\b__filename\b/g,
          JSON.stringify("/" + path));
      }
      // Import assertions on blob stubs would be a syntax/runtime
      // error; the stub already carries the parsed value.
      code = code.replace(
        /(\bfrom\s*["'][^"']+["'])\s*(?:with|assert)\s*\{[^}]*\}/g,
        "$1");

      const replacements = new Map();
      for (const spec of specifiersOf(code)) {
        if (replacements.has(spec)) continue;
        const url = replacementFor(code, path, spec);
        if (url) replacements.set(spec, url);
      }
      if (replacements.size) {
        code = code.replace(SPEC_RE, (whole, pre, quote, spec) =>
          replacements.has(spec)
            ? pre + quote + replacements.get(spec) + quote
            : whole);
      }

      // require("...") rewritten to a hoisted static import of
      // the same resolved/stubbed module (CJS interop: default
      // export when that is all the module provides).
      const requireDeclared =
        /(?:const|let|var|function)\s+require\b/.test(code);
      const requireSpecs = requireDeclared
        ? [] : [...code.matchAll(REQUIRE_RE)].map((m) => m[2]);
      if (requireSpecs.length) {
        const header = [];
        const requireValues = new Map();
        let index = 0;
        for (const spec of requireSpecs) {
          if (requireValues.has(spec)) continue;
          const clean = spec.split("?")[0];
          const binding = "__wbRequire" + index++;
          if (SUPPORTED_BARE.has(clean)) {
            header.push("import * as " + binding + "Ns from " +
              JSON.stringify(clean) + ";");
            header.push("const " + binding + " = " + binding +
              "Ns.default !== undefined ? " + binding +
              "Ns.default : " + binding + "Ns;");
          } else {
            const url = replacementFor(code, path, spec);
            // Namespace-only import: a default import binding
            // would link-error on modules with no default export.
            header.push("import * as " + binding + "Ns from " +
              JSON.stringify(url) + ";");
            header.push("const " + binding + " = " +
              "(Object.keys(" + binding + "Ns).length <= 1 && " +
              binding + "Ns.default !== undefined) ? " + binding +
              "Ns.default : " + binding + "Ns;");
          }
          requireValues.set(spec, binding);
        }
        code = header.join("\n") + "\n" + code.replace(REQUIRE_RE,
          (whole, quote, spec) => requireValues.get(spec) || whole);
      }

      // CommonJS exports in an otherwise ESM graph.
      if (/\bmodule\s*\.\s*exports\b|\bexports\s*\./.test(code) &&
          !/\bexport\s+default\b/.test(code) &&
          !/(?:const|let|var)\s+module\b/.test(code)) {
        code = "const module = { exports: {} };\n" +
          "const exports = module.exports;\n" + code +
          "\nexport default module.exports;\n";
      }

      const url = stubModule(code);
      visited.set(path, url);
      return url;
    } finally {
      stack.pop();
    }
  }

  let entryUrl;
  try {
    entryUrl = buildModule(entry);
  } catch (e) {
    report("error", "phone preview build failed: " + e.message);
    showOverlay("Phone preview could not build this site", [
      "এই সাইটটা ফোন প্রিভিউতে তৈরি করা যায়নি।",
      e.message,
      "This is an approximate phone preview, not a full Vite build. " +
        "The error above is also in the preview log for the agent.",
    ]);
    return;
  }
  for (const n of notes) report("warn", n);
  if (unsupported.size) {
    const specs = [...unsupported.keys()];
    report("error", "unsupported imports in phone preview " +
      "(stubbed so the site still renders): " + specs.join(", "));
    showBanner("Phone preview: unsupported package(s) " +
      specs.join(", ") + " — shown as placeholders so the rest " +
      "of the site renders. Use inline SVG icons instead of " +
      "icon packages for an exact preview.");
  }

  // ---- CSS + Tailwind ----
  // Plain CSS ALWAYS applies as text/css (B6: it used to be
  // emitted only as text/tailwindcss, which the browser ignores
  // when Tailwind is not wanted or fails to load). When Tailwind
  // is wanted, a second sanitized copy goes to the compiler:
  // explicit @import "tailwindcss" first (any other @import in
  // the sheet stops the browser build prepending it and then
  // throws), external @imports and @plugin/@config/@reference
  // stripped (the compiler cannot load them).
  if (externalCssImports.length && !data.internetAllowed) {
    report("warn", "external CSS skipped (internet off): " +
      externalCssImports.join(" "));
  }
  const plainCss = (data.internetAllowed
      ? externalCssImports.join("\n") + "\n" : "") +
    cssChunks.join("\n");
  if (plainCss.trim()) {
    const style = document.createElement("style");
    style.setAttribute("type", "text/css");
    style.textContent = plainCss;
    document.head.appendChild(style);
  }
  if (tailwindV3) {
    report("warn", "Tailwind v3 @tailwind directives compiled " +
      "with the bundled Tailwind v4 browser build; some v3 " +
      "config/theme values may differ.");
    showBanner("Tailwind v3 syntax (@tailwind …) is compiled " +
      "with Tailwind v4 in phone preview — colours/theme from " +
      "tailwind.config may differ.");
  }
  if (tailwindWanted) {
    const tailwindCss = cssChunks.join("\n")
      .replace(/@import\s+(?:url\(\s*)?["'][^"']+["']\s*\)?[^;]*;/g, "")
      .replace(/@(plugin|config|reference)\b[^;{]*;/g, "");
    tailwindStyleEl = document.createElement("style");
    tailwindStyleEl.setAttribute("type", "text/tailwindcss");
    tailwindStyleEl.textContent =
      '@import "tailwindcss";\n' + tailwindCss;
    document.head.appendChild(tailwindStyleEl);
    const loaded = await loadScript("/__wb_preview/tailwind-browser.js");
    if (!loaded) {
      if (data.internetAllowed) {
        report("warn", "bundled Tailwind failed; trying CDN " +
          "(internet opt-in is on)");
        const cdn = await loadScript(TAILWIND_CDN);
        if (!cdn) {
          showBanner("Tailwind could not load (bundled copy and " +
            "CDN both failed) — the site is shown with its plain " +
            "CSS only, without Tailwind utilities.");
          report("error", "tailwind load failed: bundle + CDN");
        }
      } else {
        // Honest offline state: never silently fetch a CDN.
        showBanner("Tailwind utilities are unavailable in this " +
          "preview and internet is off, so no CDN was loaded. " +
          "The site is shown with its plain CSS only. Turn " +
          "internet on in the preview label to allow the " +
          "Tailwind CDN, or rebuild the app with the bundled copy.");
        report("error", "tailwind bundle missing and internet " +
          "off; CDN not attempted");
      }
    } else {
      report("info", "tailwind v4 browser build loaded (bundled, offline)");
    }
  }

  // ---- mount ----
  const loadingEl = document.getElementById("__wb_loading");
  let entryExecuted = false;
  const slowTimer = setTimeout(() => {
    if (!entryExecuted) {
      report("warn", "phone preview entry still loading after 10s: " +
        entry);
      showBanner("Phone preview is still loading " + entry +
        " — it may be waiting on network/data. Console errors " +
        "will appear here.");
    }
  }, 10000);
  try {
    // Stubs render placeholder elements through the real React.
    try {
      globalThis.__wbReact = (await import("react")).default;
    } catch (_) { /* entry import below reports the real error */ }
    const mod = await import(entryUrl);
    entryExecuted = true;
    clearTimeout(slowTimer);
    if (loadingEl) loadingEl.remove();
    report("info", "phone preview entry executed: " + entry);
    // Fallback: entry only exports a component (or element) and
    // never rendered (non-standard main.tsx). Render it ourselves.
    const rendered = () => mountPoints.some((el) =>
      el.hasChildNodes());
    if (!rendered() && mod) {
      const candidate = typeof mod.default === "function" ||
          (mod.default && typeof mod.default === "object" &&
            mod.default.$$typeof)
        ? mod.default
        : (typeof mod.App === "function" ? mod.App : null);
      if (candidate) {
        const React = (await import("react")).default;
        const { createRoot } = await import("react-dom/client");
        createRoot(root).render(
          typeof candidate === "function"
            ? React.createElement(candidate)
            : candidate);
        report("info",
          "phone preview rendered exported component from entry");
      }
    }
    // Anti-blank check: an entry that executed but rendered
    // nothing (wrong root id, early return, swallowed error)
    // must say so, and clear itself if content arrives late.
    let emptyReported = false;
    const checkEmpty = () => {
      if (rendered()) {
        hideBanner("empty");
        return;
      }
      if (!emptyReported) {
        emptyReported = true;
        report("error", "phone preview rendered nothing: entry " +
          entry + " executed but #" + rootId + " is empty");
      }
      showBanner("Phone preview: " + entry + " ran but rendered " +
        "nothing into #" + rootId + ". Check the entry file and " +
        "console errors above / in the preview log.", "empty");
    };
    setTimeout(checkEmpty, 1200);
    setTimeout(checkEmpty, 4000);
  } catch (e) {
    entryExecuted = true;
    clearTimeout(slowTimer);
    if (loadingEl) loadingEl.remove();
    report("error", "phone preview runtime error: " +
      (e && e.stack ? e.stack : e));
    const message = String(e && e.message ? e.message : e);
    if (mountPoints.some((el) => el.hasChildNodes())) {
      // Something rendered before the failure: keep it visible.
      showBanner("Preview error: " + message);
    } else {
      showOverlay("Phone preview runtime error", [
        "সাইটটা চলতে গিয়ে থেমে গেছে।",
        message,
        "Entry: " + entry + ". This error is also in the " +
          "preview log for the agent to fix.",
      ]);
    }
  }
}

function loadScript(src) {
  return new Promise((resolve) => {
    const s = document.createElement("script");
    s.src = src;
    s.onload = () => resolve(true);
    s.onerror = () => resolve(false);
    document.head.appendChild(s);
  });
}

main();
