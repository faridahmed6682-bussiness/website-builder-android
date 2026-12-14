#!/usr/bin/env python3
"""Bundle the website's skills into the Android app assets.

Sources (website repo):
  1. File skills:  <src>/<category>/<name>/SKILL.md
                   (a few skills sit directly in <src>/<name>/)
  2. Inline-only skills: entries in the website registry
     (skillsRegistry.ts, next to <src>) whose full instructions
     live only in that TypeScript file — they have no SKILL.md.
     Registry entries for file skills carry only a stub pointing
     at the verbatim SKILL.md ("Full verbatim text: ..."), so an
     entry without that pointer is inline-only by definition.
     At the time of writing: 629 file + 41 inline-only = the
     website's 670 registry skills. 4 of the 41 (frontend-design,
     code-review, testing, accessibility) already exist in the app
     as hand-written core skills and are NOT overwritten; the
     other 37 are extracted here. Catalog total is therefore
     5 core + 629 file + 37 inline = 671 (the 670 website skills
     plus the app-only core `security`).

App layout (flattened):        app/src/main/assets/skills/<id>/SKILL.md
                               app/src/main/assets/skills/catalog.tsv

Flattening / id rules (ids must be unique and must not shadow the
app's 5 hand-written core skills, which stay first in the catalog):
  - pocock/<name>   -> pocock-<name>   (matches the website registry
    names; also resolves the duplicate diagnosing-bugs /
    domain-modeling / improve-codebase-architecture pairs and the
    clash with the core code-review skill)
  - everything else -> the frontmatter `name` as-is
    (shadcn-admin/SKILL.md already names itself
    shadcn-admin-dashboard, as on the website)
  - inline-only skills -> the registry `name` as-is

Each bundled SKILL.md gets regenerated frontmatter:
  name: <id>
  description: <cleaned, single line, capped>
  triggers: <comma-separated>
File skills get derived triggers (their frontmatter has none);
inline-only skills keep the registry's curated description and
triggers verbatim (cleaned/lowercased for the catalog format).
Bodies are the original text — for inline skills, the registry
`instructions` template literal, unescaped exactly as TypeScript
would evaluate it — with "Nexus" wording replaced by
"Website Builder" and website tool names (view_file,
replace_file_content, run_command, compile_applet, ...) rewritten
to the Android app's real tool names (read_file, edit_file,
verify_build, ...; run_command has no equivalent — the app has
no shell — and becomes an explicit note saying so). SkillStore
applies the same map at read time for assets bundled before
this and for the hand-written core skills. Companion files
(references/, scripts/, ...)
are NOT bundled: read_skill serves only SKILL.md, so they would be
dead APK weight.

catalog.tsv is the generated catalog ids file the app loads at
runtime (id<TAB>description<TAB>triggers, core skills first), so
list_skills / trigger matching never parse 600+ bodies; read_skill
opens exactly one SKILL.md. The core skills' catalog rows are read
from their existing hand-written assets, which this script never
overwrites.

When a registry is supplied (the default), generation also
cross-checks it against the file skills and fails closed on
drift: a stub pointing at a missing/mismatched SKILL.md, a file
skill with no registry entry, an inline entry shadowing a file
skill, duplicate names, or a non-static (interpolated) template
literal all abort instead of bundling the wrong playbook.

Usage:
  python3 tools/bundle_skills.py <website-skills-dir> [--check]
      [--registry <skillsRegistry.ts> | --no-registry]

The registry defaults to <website-skills-dir>/../skillsRegistry.ts
and generation fails if it is missing, so a bare skills-dir copy
cannot silently drop the inline-only skills from the catalog;
pass --no-registry only for a deliberate file-only bundle.

--check regenerates in memory and fails if assets differ (CI/audit).
"""

import re
import sys
from pathlib import Path

CORE_IDS = ["frontend-design", "code-review", "testing", "security",
            "accessibility"]
DESC_CAP = 260
TRIGGER_CAP = 12
# SkillCatalog.parse/parseCatalog keep at most 40 triggers; cap
# registry triggers there so the asset never promises more.
APP_TRIGGER_CAP = 40
VERBATIM_POINTER = re.compile(
    r"Full verbatim text: server/agent/skills/(\S+/SKILL\.md)")

# Single-word triggers too generic to inject a skill for.
GENERIC = {
    "agent", "agents", "skill", "skills", "pro", "expert",
    "specialist", "the", "and", "for", "with", "using", "use",
    "this", "when", "your", "you", "that", "from", "into",
    "helps", "help", "build", "building", "create", "creating",
    "design", "website", "websites", "app", "apps", "code",
    "coding", "development", "developer", "engineer", "system",
    "systems", "tool", "tools", "work", "works", "working",
    "advanced", "modern", "complete", "comprehensive",
    "professional", "production", "best", "practices",
    # Brand prefixes and role words: the spaced-id phrase trigger
    # still distinguishes these skills; alone they match dozens.
    "pocock", "voltagent", "architect", "manager", "designer",
    "writer", "builder", "generator", "patterns", "better",
    "web", "api", "apis", "proactively",
}


# Website tool name -> Android app tool name (ToolDefs /
# ExtraBuildTools canonical names). The bundled playbooks were
# written for the website's tool set; serving them verbatim
# sends the model after tools that do not exist in the app
# (view_file appears in ~600 bodies). run_command has no
# equivalent — the app has no shell — so it becomes an explicit
# statement of that plus the build-check tools, never a bare
# rename to run_check (which takes no command). Keep in sync
# with TOOL_PHRASES / TOOL_TOKENS in
# app/src/main/java/com/farid/websitebuilder/skills/SkillStore.kt,
# which applies the same map at read time.
TOOL_PHRASES = [
    ("Read/Glob/Grep → `view_file`",
     "Read → `read_file`, Glob → `list_files`, "
     "Grep → `search_files`"),
    ("Write/Edit → `replace_file_content`",
     "Write → `write_file`, Edit → `edit_file`"),
    ("Bash → `run_command`",
     "Bash → no shell tool in this app (build checks: "
     "`verify_build` / `run_check`)"),
]
TOOL_NAME_REWRITES = [
    (re.compile(r"\b" + re.escape(name) + r"\b"), replacement)
    for name, replacement in [
        ("view_file", "read_file"),
        ("replace_file_content", "edit_file"),
        ("multi_replace_file_content", "multi_replace"),
        ("write_to_file", "write_file"),
        ("list_dir", "list_files"),
        ("grep_search", "search_files"),
        ("compile_applet", "verify_build"),
        ("lint_applet", "run_check"),
        ("search_web", "web_search"),
        ("generate_image_pollinations", "generate_image"),
        ("run_command",
         "the on-device build check (verify_build / run_check "
         "— this app has no shell tool, so shell commands "
         "cannot be run)"),
    ]
]


def rewrite_tool_names(text: str) -> str:
    """Rewrite website tool names to the app's real ones.
    Word-boundary matches only, so identifiers that merely
    contain a tool name and already-real names (read_file,
    read_skill, generate_image) are untouched."""
    for phrase, replacement in TOOL_PHRASES:
        text = text.replace(phrase, replacement)
    for pattern, replacement in TOOL_NAME_REWRITES:
        text = pattern.sub(replacement, text)
    return text


def clean_text(text: str) -> str:
    text = text.replace("\\n", " ").replace('\\"', '"')
    text = re.sub(r"\bNexus\b", "Website Builder", text)
    return re.sub(r"\s+", " ", text).strip()


def cap_description(desc: str) -> str:
    desc = clean_text(desc)
    if len(desc) <= DESC_CAP:
        return desc
    cut = desc[:DESC_CAP].rsplit(" ", 1)[0].rstrip(" ,;:")
    return cut + "…"


def parse_frontmatter(text: str):
    """Return (fields dict, body) or (None, None). Handles quoted
    values and YAML folded (>) / indented continuation lines."""
    text = text.replace("\r\n", "\n")
    if not text.startswith("---\n"):
        return None, None
    end = text.find("\n---\n", 4)
    if end < 0:
        return None, None
    fields = {}
    key = None
    for line in text[4:end].splitlines():
        m = re.match(r"^([A-Za-z][\w-]*):\s*(.*)$", line)
        if m:
            key = m.group(1).lower()
            value = m.group(2).strip()
            fields[key] = "" if value in (">", "|", ">-", "|-") else value
        elif key and line.strip():
            fields[key] = (fields[key] + " " + line.strip()).strip()
    for k, v in fields.items():
        if len(v) >= 2 and v[0] == v[-1] and v[0] in "\"'":
            fields[k] = v[1:-1]
    return fields, text[end + 5:].strip("\n")


def derive_triggers(skill_id: str, description: str):
    triggers = []

    def add(t: str):
        t = clean_text(t).lower().strip(" .,;:!?\"'`()[]")
        if (t and t not in triggers and "," not in t
                and len(t) <= 48 and len(triggers) < TRIGGER_CAP):
            triggers.append(t)

    # The id itself, spaced, plus its distinctive tokens.
    spaced = skill_id.replace("-", " ")
    if " " in spaced:
        add(spaced)
    for token in skill_id.split("-"):
        if len(token) >= 3 and token not in GENERIC:
            add(token)
    # Quoted example phrases in the description ("user asks to
    # 'test for SQL injection'") are ready-made triggers.
    for phrase in re.findall(r"'([^']{3,48})'", description):
        if 1 <= len(phrase.split()) <= 5:
            add(phrase)
    # Capitalised / dotted tech terms (React, PostgreSQL, ASP.NET,
    # CI/CD): specific enough to inject on.
    for term in re.findall(r"[A-Za-z][A-Za-z0-9]*(?:[./+#][A-Za-z0-9]+)+"
                           r"|[A-Z][a-z]+(?:[A-Z][a-z]*)+"
                           r"|[A-Z]{2,}[A-Za-z0-9]*", description):
        t = term.lower()
        if len(t) >= 3 and t not in GENERIC:
            add(t)
    if not triggers:
        add(spaced)
    return triggers


def skill_id_for(src_root: Path, path: Path, name: str) -> str:
    rel = path.relative_to(src_root)
    category = rel.parts[0] if len(rel.parts) > 2 else None
    if category == "pocock":
        return "pocock-" + name
    return name


class RegistryParser:
    """Minimal static parser for CODING_SKILLS_REGISTRY in
    skillsRegistry.ts: an array of object literals whose values
    are strings, template literals, or string arrays. Anything
    dynamic (interpolation, identifiers, numbers, spreads) fails
    closed — extracting a body we cannot evaluate exactly would
    bundle the wrong instructions."""

    ESCAPES = {"n": "\n", "r": "\r", "t": "\t", "b": "\b",
               "f": "\f", "v": "\v"}

    def __init__(self, text: str, label: str):
        self.text = text
        self.label = label
        self.pos = 0

    def fail(self, message: str):
        line = self.text.count("\n", 0, self.pos) + 1
        raise SystemExit(f"{self.label}:{line}: {message}")

    def skip(self):
        while self.pos < len(self.text):
            if self.text[self.pos].isspace():
                self.pos += 1
            elif self.text.startswith("//", self.pos):
                end = self.text.find("\n", self.pos)
                self.pos = len(self.text) if end < 0 else end
            elif self.text.startswith("/*", self.pos):
                end = self.text.find("*/", self.pos + 2)
                if end < 0:
                    self.fail("unterminated block comment")
                self.pos = end + 2
            else:
                return

    def expect(self, char: str):
        self.skip()
        if self.pos >= len(self.text) or self.text[self.pos] != char:
            self.fail(f"expected {char!r}")
        self.pos += 1

    def parse_escape(self) -> str:
        # self.pos is just past the backslash.
        if self.pos >= len(self.text):
            self.fail("dangling backslash in string")
        char = self.text[self.pos]
        self.pos += 1
        if char in self.ESCAPES:
            return self.ESCAPES[char]
        if char == "0" and not (
                self.pos < len(self.text)
                and self.text[self.pos].isdigit()):
            return "\0"
        if char == "x":
            digits = self.text[self.pos:self.pos + 2]
            if not re.fullmatch(r"[0-9a-fA-F]{2}", digits):
                self.fail("bad \\x escape")
            self.pos += 2
            return chr(int(digits, 16))
        if char == "u":
            if self.pos < len(self.text) \
                    and self.text[self.pos] == "{":
                end = self.text.find("}", self.pos)
                if end < 0:
                    self.fail("bad \\u{...} escape")
                digits = self.text[self.pos + 1:end]
                self.pos = end + 1
            else:
                digits = self.text[self.pos:self.pos + 4]
                self.pos += 4
            if not re.fullmatch(r"[0-9a-fA-F]+", digits):
                self.fail("bad \\u escape")
            return chr(int(digits, 16))
        if char in "\r\n":
            # Line continuation; swallow a following \n of \r\n.
            if char == "\r" and self.pos < len(self.text) \
                    and self.text[self.pos] == "\n":
                self.pos += 1
            return ""
        # \\, \', \", \`, \$ and any other escaped char: itself.
        return char

    def parse_string(self) -> str:
        self.skip()
        if self.pos >= len(self.text) \
                or self.text[self.pos] not in "'\"`":
            self.fail("expected a string literal")
        quote = self.text[self.pos]
        self.pos += 1
        out = []
        while True:
            if self.pos >= len(self.text):
                self.fail("unterminated string literal")
            char = self.text[self.pos]
            if char == quote:
                self.pos += 1
                return "".join(out)
            if char == "\\":
                self.pos += 1
                out.append(self.parse_escape())
            elif quote == "`" and self.text.startswith("${", self.pos):
                self.fail("template interpolation ${...} is not "
                          "static; cannot extract this skill body")
            elif quote != "`" and char in "\r\n":
                self.fail("unterminated string literal")
            elif quote == "`" and char == "\r":
                # JS normalises template line terminators to \n.
                self.pos += 1
                if self.pos < len(self.text) \
                        and self.text[self.pos] == "\n":
                    self.pos += 1
                out.append("\n")
            else:
                out.append(char)
                self.pos += 1

    def parse_value(self):
        self.skip()
        if self.pos < len(self.text) and self.text[self.pos] == "[":
            self.pos += 1
            items = []
            while True:
                self.skip()
                if self.pos < len(self.text) \
                        and self.text[self.pos] == "]":
                    self.pos += 1
                    return items
                items.append(self.parse_string())
                self.skip()
                if self.pos < len(self.text) \
                        and self.text[self.pos] == ",":
                    self.pos += 1
        return self.parse_string()

    def parse_entries(self):
        anchor = self.text.find("CODING_SKILLS_REGISTRY")
        if anchor < 0:
            self.fail("CODING_SKILLS_REGISTRY not found")
        equals = self.text.find("=", anchor)
        if equals < 0:
            self.fail("CODING_SKILLS_REGISTRY has no initializer")
        self.pos = equals + 1
        self.expect("[")
        entries = []
        while True:
            self.skip()
            if self.pos < len(self.text) \
                    and self.text[self.pos] == "]":
                self.pos += 1
                return entries
            self.expect("{")
            entry = {}
            while True:
                self.skip()
                if self.pos < len(self.text) \
                        and self.text[self.pos] == "}":
                    self.pos += 1
                    break
                match = re.match(r"[A-Za-z_$][\w$]*",
                                 self.text[self.pos:])
                if not match:
                    self.fail("expected a field name")
                key = match.group(0)
                self.pos += len(key)
                self.expect(":")
                if key in entry:
                    self.fail(f"duplicate field {key!r} in entry")
                entry[key] = self.parse_value()
                self.skip()
                if self.pos < len(self.text) \
                        and self.text[self.pos] == ",":
                    self.pos += 1
            entries.append(entry)
            self.skip()
            if self.pos < len(self.text) \
                    and self.text[self.pos] == ",":
                self.pos += 1


def parse_registry(registry_path: Path):
    """Return the validated registry entries (list of dicts)."""
    entries = RegistryParser(
        registry_path.read_text(encoding="utf-8"),
        str(registry_path)).parse_entries()
    if not entries:
        raise SystemExit(f"no registry entries in {registry_path}")
    seen = set()
    for entry in entries:
        for key in ("name", "description", "triggers", "instructions"):
            if key not in entry:
                raise SystemExit(
                    f"registry entry {entry.get('name')!r} in "
                    f"{registry_path} has no {key!r}")
        name = entry["name"]
        if not isinstance(name, str) \
                or not re.fullmatch(r"[a-z0-9][a-z0-9-]*", name):
            raise SystemExit(f"bad registry skill name {name!r}")
        if name in seen:
            raise SystemExit(f"duplicate registry skill {name}")
        seen.add(name)
        if not isinstance(entry["description"], str) \
                or not entry["description"].strip():
            raise SystemExit(f"registry skill {name}: bad description")
        if not isinstance(entry["triggers"], list) or not all(
                isinstance(t, str) for t in entry["triggers"]):
            raise SystemExit(f"registry skill {name}: bad triggers")
        if not isinstance(entry["instructions"], str) \
                or not entry["instructions"].strip():
            raise SystemExit(f"registry skill {name}: empty instructions")
    return entries


def registry_triggers(entry) -> list:
    """Registry triggers in catalog form: cleaned, lowercased,
    deduped. A comma would split into two triggers in the app's
    comma-separated format, so it fails closed instead."""
    triggers = []
    for raw in entry["triggers"]:
        trigger = clean_text(raw).lower()
        if not trigger:
            continue
        if "," in trigger or "\t" in trigger:
            raise SystemExit(
                f"registry skill {entry['name']}: trigger "
                f"{raw!r} cannot be represented in the catalog")
        if trigger not in triggers:
            triggers.append(trigger)
    return triggers[:APP_TRIGGER_CAP]


def generate(src_root: Path, assets_skills: Path, registry_path=None):
    """Return ({relative asset path: content}, counts dict) for
    every generated file, core assets excluded (read-only inputs
    to the catalog)."""
    sources = sorted(src_root.rglob("SKILL.md"))
    if not sources:
        raise SystemExit(f"no SKILL.md under {src_root}")

    rows = []          # (id, description, triggers)
    files = {}         # "<id>/SKILL.md" -> content
    seen = {}          # id -> source label
    file_id_by_rel = {}  # "category/name/SKILL.md" -> id

    def emit(skill_id, description, triggers, body, source):
        if skill_id in seen:
            raise SystemExit(
                f"duplicate id {skill_id}: {seen[skill_id]} and {source}")
        seen[skill_id] = source
        description = rewrite_tool_names(description)
        body = rewrite_tool_names(
            re.sub(r"\bNexus\b", "Website Builder", body)).strip()
        if not body:
            raise SystemExit(f"empty skill body: {source}")
        content = (
            f"---\nname: {skill_id}\n"
            f"description: {description}\n"
            f"triggers: {', '.join(triggers)}\n---\n\n{body}\n")
        if "Nexus" in content:
            raise SystemExit(
                f"Nexus wording remains in {skill_id} ({source})")
        files[f"{skill_id}/SKILL.md"] = content
        rows.append((skill_id, description, triggers))

    for path in sources:
        fields, body = parse_frontmatter(
            path.read_text(encoding="utf-8", errors="replace"))
        if not fields or not fields.get("name") \
                or not fields.get("description") or not body.strip():
            raise SystemExit(f"unparseable skill: {path}")
        skill_id = skill_id_for(src_root, path, fields["name"].strip())
        if not re.fullmatch(r"[a-z0-9][a-z0-9-]*", skill_id):
            raise SystemExit(f"bad skill id {skill_id!r} from {path}")
        if skill_id in CORE_IDS:
            raise SystemExit(f"{path} shadows core skill {skill_id}")
        description = cap_description(fields["description"])
        emit(skill_id, description,
             derive_triggers(skill_id, description), body, str(path))
        file_id_by_rel[path.relative_to(src_root).as_posix()] = skill_id
    file_count = len(rows)

    inline_total = inline_new = core_overlap = 0
    if registry_path is not None:
        entries = parse_registry(registry_path)
        file_backed = set()
        inline = []
        for entry in entries:
            pointer = VERBATIM_POINTER.search(entry["instructions"])
            if pointer:
                rel = pointer.group(1)
                if rel not in file_id_by_rel:
                    raise SystemExit(
                        f"registry skill {entry['name']} points at "
                        f"missing file skills/{rel}")
                if file_id_by_rel[rel] != entry["name"]:
                    raise SystemExit(
                        f"registry skill {entry['name']} points at "
                        f"skills/{rel}, which bundles as "
                        f"{file_id_by_rel[rel]}")
                file_backed.add(entry["name"])
            else:
                inline.append(entry)
        orphan_files = sorted(set(file_id_by_rel.values()) - file_backed)
        if orphan_files:
            raise SystemExit(
                "file skills with no registry entry (not website "
                f"skills): {orphan_files}")
        inline_total = len(inline)
        for entry in inline:
            skill_id = entry["name"]
            if skill_id in CORE_IDS:
                # Already in the app as a hand-written core skill;
                # its asset and catalog row stay untouched.
                core_overlap += 1
                continue
            if skill_id in seen:
                raise SystemExit(
                    f"inline registry skill {skill_id} shadows the "
                    f"file skill from {seen[skill_id]}")
            description = cap_description(entry["description"])
            triggers = registry_triggers(entry)
            if not triggers:
                triggers = derive_triggers(skill_id, description)
            emit(skill_id, description, triggers,
                 entry["instructions"],
                 f"{registry_path} (inline {skill_id})")
            inline_new += 1

    rows.sort(key=lambda r: r[0])

    # Core rows first, from the hand-written assets (never rewritten).
    catalog = ["# Bundled skill catalog: id<TAB>description<TAB>triggers"
               " (comma-separated). Generated by tools/bundle_skills.py;"
               " do not edit by hand."]
    for core_id in CORE_IDS:
        core_path = assets_skills / core_id / "SKILL.md"
        fields, _ = parse_frontmatter(core_path.read_text("utf-8"))
        if not fields or fields.get("name") != core_id:
            raise SystemExit(f"core skill asset broken: {core_path}")
        catalog.append("\t".join([
            core_id,
            clean_text(fields["description"]),
            fields.get("triggers", ""),
        ]))
    for skill_id, description, triggers in rows:
        catalog.append("\t".join(
            [skill_id, description, ", ".join(triggers)]))
    files["catalog.tsv"] = "\n".join(catalog) + "\n"
    counts = {
        "file": file_count,
        "inline_total": inline_total,
        "inline_new": inline_new,
        "core_overlap": core_overlap,
        "rows": len(rows),
    }
    return files, counts


def main(argv):
    check = False
    no_registry = False
    registry_arg = None
    positional = []
    args = argv[1:]
    index = 0
    while index < len(args):
        arg = args[index]
        if arg == "--check":
            check = True
        elif arg == "--no-registry":
            no_registry = True
        elif arg == "--registry":
            index += 1
            if index >= len(args):
                raise SystemExit("--registry needs a path")
            registry_arg = args[index]
        elif arg.startswith("--registry="):
            registry_arg = arg[len("--registry="):]
        elif arg.startswith("--"):
            raise SystemExit(f"unknown option {arg}\n{__doc__}")
        else:
            positional.append(arg)
        index += 1
    if len(positional) != 1 or (no_registry and registry_arg):
        raise SystemExit(__doc__)
    src_root = Path(positional[0]).expanduser()
    if registry_arg:
        registry_path = Path(registry_arg).expanduser()
        if not registry_path.is_file():
            raise SystemExit(f"registry not found: {registry_path}")
    elif no_registry:
        registry_path = None
    else:
        registry_path = src_root.parent / "skillsRegistry.ts"
        if not registry_path.is_file():
            raise SystemExit(
                f"registry not found: {registry_path} (pass "
                "--registry <skillsRegistry.ts>, or --no-registry "
                "for a deliberate file-only bundle without the "
                "inline-only skills)")
    repo = Path(__file__).resolve().parent.parent
    assets_skills = repo / "app/src/main/assets/skills"
    files, counts = generate(src_root, assets_skills, registry_path)

    stale = []
    for rel, content in files.items():
        target = assets_skills / rel
        if check:
            if not target.is_file() \
                    or target.read_text("utf-8") != content:
                stale.append(rel)
        else:
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(content, encoding="utf-8")
    # Generated dirs that no longer correspond to a source skill.
    extra = []
    if assets_skills.is_dir():
        for child in sorted(assets_skills.iterdir()):
            if child.is_dir() and child.name not in CORE_IDS \
                    and f"{child.name}/SKILL.md" not in files:
                extra.append(child.name)
    total_bytes = sum(len(c.encode("utf-8")) for c in files.values())
    if registry_path is None:
        source_summary = (
            f"{counts['file']} file (registry skipped: inline-only "
            "skills NOT bundled)")
    else:
        source_summary = (
            f"{counts['file']} file + {counts['inline_new']} "
            f"inline-only generated ({counts['inline_total']} "
            f"inline-only in registry, {counts['core_overlap']} "
            "already core)")
    print(f"source skills: {source_summary}; catalog rows: "
          f"{counts['rows'] + len(CORE_IDS)} (core {len(CORE_IDS)} "
          f"first); generated bytes: {total_bytes}")
    if stale:
        print("STALE (regenerate):", *stale[:20], sep="\n  ")
        if len(stale) > 20:
            print(f"  ... and {len(stale) - 20} more")
    if extra:
        print("EXTRA dirs not in source (remove by hand):", extra)
    if check and (stale or extra):
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
