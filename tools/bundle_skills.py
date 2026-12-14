#!/usr/bin/env python3
"""Bundle the website's skills into the Android app assets.

Source layout (website repo):  <src>/<category>/<name>/SKILL.md
                               (a few skills sit directly in <src>/<name>/)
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

Each bundled SKILL.md gets regenerated frontmatter:
  name: <id>
  description: <cleaned, single line, capped>
  triggers: <derived, comma-separated>
and the original body with "Nexus" wording replaced by
"Website Builder". Companion files (references/, scripts/, ...)
are NOT bundled: read_skill serves only SKILL.md, so they would be
dead APK weight.

catalog.tsv is the generated catalog ids file the app loads at
runtime (id<TAB>description<TAB>triggers, core skills first), so
list_skills / trigger matching never parse 600+ bodies; read_skill
opens exactly one SKILL.md. The core skills' catalog rows are read
from their existing hand-written assets, which this script never
overwrites.

Usage:
  python3 tools/bundle_skills.py <website-skills-dir> [--check]

--check regenerates in memory and fails if assets differ (CI/audit).
"""

import re
import sys
from pathlib import Path

CORE_IDS = ["frontend-design", "code-review", "testing", "security",
            "accessibility"]
DESC_CAP = 260
TRIGGER_CAP = 12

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


def generate(src_root: Path, assets_skills: Path):
    """Return {relative asset path: content} for every generated
    file, core assets excluded (read-only inputs to the catalog)."""
    sources = sorted(src_root.rglob("SKILL.md"))
    if not sources:
        raise SystemExit(f"no SKILL.md under {src_root}")

    rows = []          # (id, description, triggers)
    files = {}         # "skills/<id>/SKILL.md" -> content
    seen = {}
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
        if skill_id in seen:
            raise SystemExit(
                f"duplicate id {skill_id}: {seen[skill_id]} and {path}")
        seen[skill_id] = path
        description = cap_description(fields["description"])
        triggers = derive_triggers(skill_id, description)
        body = re.sub(r"\bNexus\b", "Website Builder", body).strip()
        files[f"{skill_id}/SKILL.md"] = (
            f"---\nname: {skill_id}\n"
            f"description: {description}\n"
            f"triggers: {', '.join(triggers)}\n---\n\n{body}\n")
        rows.append((skill_id, description, triggers))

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
    return files, len(rows)


def main(argv):
    check = "--check" in argv
    args = [a for a in argv[1:] if a != "--check"]
    if len(args) != 1:
        raise SystemExit(__doc__)
    src_root = Path(args[0]).expanduser()
    repo = Path(__file__).resolve().parent.parent
    assets_skills = repo / "app/src/main/assets/skills"
    files, count = generate(src_root, assets_skills)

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
    print(f"source skills: {count}; catalog rows: {count + len(CORE_IDS)}"
          f" (core {len(CORE_IDS)} first); generated bytes: {total_bytes}")
    if stale:
        print("STALE (regenerate):", *stale[:20], sep="\n  ")
    if extra:
        print("EXTRA dirs not in source (remove by hand):", extra)
    if check and (stale or extra):
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
