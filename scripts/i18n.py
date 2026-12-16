#!/usr/bin/env python3
"""Lanterna translations.

  python3 scripts/i18n.py extract   → i18n/source.json: every English string the app can show
  python3 scripts/i18n.py build     → app assets/i18n/<code>.json from i18n/<code>.json (checked)
  python3 scripts/i18n.py missing   → per language, how many source strings have no translation

The app looks text up by its English (see Lang.kt). Text built with values uses {0}, {1}…:
Kotlin "Pinned (${n})" becomes the key "Pinned ({0})". Translators keep every {n}.
"""
import json, os, re, sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(ROOT, "app/helper/src/main")
KT = os.path.join(SRC, "java/app/lanterna")
OUT = os.path.join(ROOT, "i18n")
LANGS = ["de", "fr", "es", "it", "pt", "nl", "pl"]

def kotlin_strings(text):
    """Yield (string with {n} placeholders, line) for every normal "…" literal (raw strings skipped)."""
    i, n = 0, len(text)
    while i < n:
        ch = text[i]
        if text.startswith("//", i):
            i = text.find("\n", i); i = n if i < 0 else i; continue
        if text.startswith("/*", i):
            i = text.find("*/", i + 2); i = n if i < 0 else i + 2; continue
        if text.startswith('"""', i):
            j = text.find('"""', i + 3); i = n if j < 0 else j + 3; continue
        if ch == "'":  # char literal
            m = re.match(r"'(\\.|[^'\\])'", text[i:]); i += len(m.group(0)) if m else 1; continue
        if ch != '"':
            i += 1; continue
        line = text.count("\n", 0, i) + 1
        j, out, k, ok = i + 1, [], 0, True
        while j < n:
            c = text[j]
            if c == "\\":
                e = text[j + 1]
                out.append({"n": "\n", "t": "\t", '"': '"', "\\": "\\", "$": "$", "'": "'"}.get(e, e)); j += 2; continue
            if c == '"':
                # "first part " +\n "second part" is shown as one text: keep reading into the same string.
                m = re.match(r'"[ \t]*\+[ \t]*\n[ \t]*"', text[j:j + 200])
                if m: j += len(m.group(0)); continue
                break
            if c == "\n": ok = False; break
            if c == "$" and j + 1 < n and text[j + 1] == "{":
                depth, j = 1, j + 2
                while j < n and depth:
                    if text[j] == "{": depth += 1
                    elif text[j] == "}": depth -= 1
                    elif text[j] == '"':  # string inside the expression
                        j += 1
                        while j < n and text[j] != '"':
                            j += 2 if text[j] == "\\" else 1
                    j += 1
                out.append("{%d}" % k); k += 1; continue
            if c == "$" and j + 1 < n and (text[j + 1].isalpha() or text[j + 1] == "_"):
                m = re.match(r"\$[A-Za-z_][A-Za-z0-9_]*", text[j:])
                out.append("{%d}" % k); k += 1; j += len(m.group(0)); continue
            out.append(c); j += 1
        if ok: yield "".join(out), line
        i = j + 1

IDENT = re.compile(r"^[A-Za-z0-9_.:/\-#@%=&?,+*|\[\]()^${}\\<>!~;']*$")
def is_ui(s, ctx):
    t = s.strip()
    if len(re.sub(r"\{\d\}", "", t)) < 2: return False
    letters = re.sub(r"\{\d\}", "", t)
    if sum(ch.isalpha() for ch in letters) < 2: return False
    if re.search(r"[\u4e00-\u9fff]", t) and not re.search(r"[A-Za-z]{3}", t): return False
    if "://" in t or t.startswith(("com.", "android.", "app.lanterna", "/", "content:", "package:", "KEYCODE", "ACTION_")): return False
    if re.search(r"(trace|Log\.[dewi]|log)\(", ctx) and "toast" not in ctx.lower(): return False
    if re.search(r"\b(putString|getString|getBoolean|putBoolean|getInt|putInt|getLong|putLong|optString|optInt|optJSONArray|optJSONObject|getJSONArray|getJSONObject|has|optBoolean|optLong|optDouble|getDouble|remove|contains|startsWith|endsWith|exec|Regex|split|matches|setRequestProperty|header|field)\(\s*\"" + re.escape(s[:20]), ctx) and " " not in t:
        return False
    if " " not in t:
        if IDENT.match(t) and not re.match(r"^[A-Z][a-z]+[a-z.!?…]*$|^[A-Z][a-z]+(-[a-z]+)*$|^[A-Z]{2,5}$|^OK$", t): return False
        if re.match(r"^[A-Z]{2,}$", t) and t not in ("OK",): return False
    if re.match(r"^[a-z_]+(\.[a-z_]+)+$", t): return False
    if re.search(r"yyyy|HH:mm|h:mm|boundary=|Content-|Bearer|^HTTP|%[-0-9.]*[dsf%]|\||^chip:", t): return False
    if re.search(r"\\[dswb]|\[\^|\(\?", t): return False  # regex
    if t.lower().startswith(("am start", "pm ", "cmd ", "settings put", "settings get", "dumpsys", "getprop", "setprop", "input ", "content ", "wm ", "appops", "logcat", "cat ", "ls ", "rm ", "cp ", "mkdir")): return False
    if re.match(r"^[\w.-]+\.(json|txt|zip|apk|jpg|png|kl|log|html|js|mp4|onnx|bin)$", t): return False
    return True

def extract():
    found = {}
    def add(s, where):
        s = s.strip()
        if s and s not in found: found[s] = where
    for f in sorted(os.listdir(KT)):
        if not f.endswith(".kt") or f in ("Lang.kt", "DeviceReport.kt", "Diagnostics.kt", "CloudSpeech.kt"): continue
        text = open(os.path.join(KT, f), encoding="utf-8").read()
        lines = text.split("\n")
        for s, ln in kotlin_strings(text):
            ctx = lines[ln - 1]
            # Voice commands are spoken in English: their phrases (and the examples shown) stay English.
            if f == "Commands.kt" and not s.strip()[:1].isupper(): continue
            if is_ui(s, ctx): add(s, f"{f}:{ln}")
    # Settings menus in English and the XGIMI Chinese → English table.
    def walk(o):
        if isinstance(o, dict):
            for k, v in o.items():
                if k in ("en", "tip") and isinstance(v, str): add(v, "settings_en.json")
                else: walk(v)
        elif isinstance(o, list):
            for x in o: walk(x)
    walk(json.load(open(os.path.join(SRC, "assets/settings_en.json"), encoding="utf-8")))
    for v in json.load(open(os.path.join(SRC, "assets/xgimi_zh_en.json"), encoding="utf-8")).values():
        add(v, "xgimi_zh_en.json")
    # Phone remote page: text between tags, attributes, quoted strings in its script.
    html = open(os.path.join(SRC, "assets/remote.html"), encoding="utf-8").read()
    body = re.sub(r"<style.*?</style>", "", html, flags=re.S)
    script = "\n".join(re.findall(r"<script>(.*?)</script>", body, flags=re.S))
    markup = re.sub(r"<script>.*?</script>", "", body, flags=re.S)
    for m in re.findall(r">([^<>]+)<", markup):
        if re.search(r"[A-Za-z]{2}", m) and not m.strip().startswith(("{", "&")): add(re.sub(r"\s+", " ", m), "remote.html")
    for m in re.findall(r'(?:placeholder|title|aria-label)="([^"]+)"', markup): add(m, "remote.html")
    for q in re.findall(r"'((?:[^'\\\n]|\\.)*)'", script):
        q = q.replace("\\'", "'")
        if " " in q and re.search(r"[a-z]{3}", q) and not re.search(r"[#.]\w+\s|[{};=]|^/|\$\(", q): add(q, "remote.html")
    # Words the app builds at run time (not literals in the code), one per line.
    extra = os.path.join(OUT, "extra-keys.txt")
    if os.path.exists(extra):
        for line in open(extra, encoding="utf-8"):
            if line.strip(): add(line.rstrip("\n"), "extra-keys.txt")
    os.makedirs(OUT, exist_ok=True)
    notes = json.load(open(os.path.join(OUT, "notes.json"), encoding="utf-8")) if os.path.exists(os.path.join(OUT, "notes.json")) else {}
    data = [{"en": s, "from": w, **({"note": notes[s]} if s in notes else {})} for s, w in found.items()]
    json.dump(data, open(os.path.join(OUT, "source.json"), "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    print(len(data), "strings →", os.path.relpath(os.path.join(OUT, "source.json"), ROOT))

def placeholders(s): return sorted(set(re.findall(r"\{\d\}", s)))

def build():
    src = {d["en"] for d in json.load(open(os.path.join(OUT, "source.json"), encoding="utf-8"))}
    dest = os.path.join(SRC, "assets/i18n"); os.makedirs(dest, exist_ok=True)
    bad = 0
    for lang in LANGS:
        p = os.path.join(OUT, f"{lang}.json")
        tr = json.load(open(p, encoding="utf-8")) if os.path.exists(p) else {}
        # New parts from translators (i18n/parts/<lang>-<n>.json) are merged into i18n/<lang>.json.
        parts = os.path.join(OUT, "parts")
        for f in sorted(os.listdir(parts)) if os.path.isdir(parts) else []:
            if f.startswith(lang + "-") and f.endswith(".json"):
                tr.update(json.load(open(os.path.join(parts, f), encoding="utf-8")))
        if not tr: print(lang, "no translations"); continue
        json.dump(dict(sorted(tr.items())), open(p, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
        out = {}
        for en, v in tr.items():
            if en not in src or not isinstance(v, str) or not v.strip(): continue
            if placeholders(en) != placeholders(v):
                print(f"{lang}: placeholders differ: {en!r} → {v!r}"); bad += 1; continue
            if v != en: out[en] = v
        json.dump(out, open(os.path.join(dest, f"{lang}.json"), "w", encoding="utf-8"), ensure_ascii=False, separators=(",", ":"), sort_keys=True)
        print(f"{lang}: {len(out)}/{len(src)}")
    if bad: print(bad, "dropped")

def missing():
    src = [d["en"] for d in json.load(open(os.path.join(OUT, "source.json"), encoding="utf-8"))]
    for lang in LANGS:
        p = os.path.join(OUT, f"{lang}.json")
        tr = json.load(open(p, encoding="utf-8")) if os.path.exists(p) else {}
        print(lang, sum(1 for s in src if s not in tr), "missing")

if __name__ == "__main__":
    {"extract": extract, "build": build, "missing": missing}[sys.argv[1] if len(sys.argv) > 1 else "extract"]()
