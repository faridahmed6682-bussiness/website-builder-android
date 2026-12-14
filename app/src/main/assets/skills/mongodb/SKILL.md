---
name: mongodb
description: Design and operate MongoDB: document modeling, queries, indexes, aggregation, replication, and sharding. Use for flexible NoSQL data.
triggers: mongodb, nosql
---

> **Source:** ssrjkk/agent-skills — `.claude/skills/database/mongodb/SKILL.md`
> **License:** MIT (Copyright (c) 2026 ssrjkk)
> **Original Claude Code skill:** `mongodb` (tools: not stated; model: inherit)
> **Adapted for Website Builder:** website-builder site (TypeScript/Node/Express on port 3000) + Kotlin/Android app.

## Website Builder adaptation notes

- **Website Builder role:** this skill's prompt maps to the Website Builder multi-agent team. The **Planner** owns requirements and the checklist below; the **Coder** implements; the **Reviewer** checks correctness and safety; the **Tester** validates behaviour and failure modes. Read this file with `view_file` before following it.
- **Tools:** Claude Code tools map to Website Builder tools — Read/Glob/Grep → `view_file`, Write/Edit → `replace_file_content`, Bash → `run_command`, plus `read_skill`, `compile_applet`, `lint_applet`, `generate_image`.
- **Models — free only:** use `gemini-3.8-flash`, `gemini-3.5-flash-lite`, Groq, or OpenRouter free models. Never use paid models, paid APIs, or paid inference endpoints. Model choice follows the existing Website Builder `gemini-api` skill (`@google/genai` SDK, server-side keys behind `/api/*` Express routes).
- **No hooks, no plugins, no MCP servers.** Any upstream hook/plugin/MCP reference is dropped. Where the original text says "hook" or "MCP server", use the equivalent Website Builder tool call or ask the Website Builder Planner instead.
- **Verification:** `npx tsc --noEmit`, `npm run build`, `npm run lint` (site) / `ktlint`, Android Lint (app). No keys or secrets in code, logs, or chat.

# MongoDB

> Designing and operating flexible document databases with MongoDB.

## Quick Start
```bash
docker run --name mongo -p 27017:27017 -d mongo:8
mongosh
use app
db.users.insertOne({ name: "Alice", role: "admin" })
```

## When to Use
- Flexible or evolving document schemas
- High write throughput and horizontal scale
- Denormalized data with rich queries
- Prototyping where schema changes fast

## Best Practices

### Document Modeling
- Embed data read together; reference rarely-changed data
- Avoid unbounded arrays (prefer separate collections)
- Design for access patterns, not normalization
- Use `_id` or a unique index as the primary key

### Queries & Indexes
- Create indexes matching filter/sort patterns
- Use compound indexes with correct field order
- Prefer equality filters before range filters
- Monitor with `explain("executionStats")`

### Aggregation
- Use the aggregation pipeline for complex transforms
- Match/filter early, then group/project
- `$lookup` sparingly; prefer embedded data
- Cap stages and memory per pipeline

### Operations
- Use replica sets for HA; shard for scale
- Set `writeConcern` and `readPreference` deliberately
- Enable auth and TLS; never expose without auth
- Back up with mongodump or Atlas cloud backup

## Dependencies
```bash
docker run --name mongo -p 27017:27017 -d mongo:8
# Python driver
pip install pymongo
```

## Examples
```python
from pymongo import MongoClient

client = MongoClient("mongodb://localhost:27017")
db = client.app
users = db.users

# Create with unique index
users.create_index("email", unique=True)
users.insert_one({"name": "Alice", "email": "alice@example.com", "role": "admin"})
```
```python
# Query with filter and sort
result = users.find({"role": "admin"}).sort("created_at", -1).limit(10)
for user in result:
    print(user["name"])
```
```python
# Aggregation pipeline
pipeline = [
    {"$match": {"status": "paid"}},
    {"$group": {"_id": "$region", "total": {"$sum": "$amount"}}},
    {"$sort": {"total": -1}},
]
for row in db.orders.aggregate(pipeline):
    print(row)
```
```js
// mongosh: explain to verify index use
db.users.find({ email: "alice@example.com" }).explain("executionStats");
```

## Step-by-Step
1. Model documents around your read access patterns.
2. Decide embed vs reference for each relation.
3. Create indexes for the hot queries.
4. Write queries and aggregation pipelines.
5. Verify with `explain()` that indexes are used.
6. Set up a replica set for production.
7. Enable auth and TLS; restrict network exposure.
8. Configure backups and monitor metrics.

## Validation
1. Hot queries use indexes (explain shows IXSCAN)
2. Document model matches the access patterns
3. Aggregation results are correct
4. Replica set has a healthy primary
5. Backup/restore tested in staging

## Troubleshooting
- Slow queries: add/compound indexes; check sort order.
- Unbounded growth: split embedded arrays into collections.
- Connection drops: use connection pooling and retry writes.
