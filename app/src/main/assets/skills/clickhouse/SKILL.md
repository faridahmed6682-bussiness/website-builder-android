---
name: clickhouse
description: Design and operate ClickHouse for OLAP analytics: columnar tables, engines, aggregations, partitioning, and performance. Use for analytics workloads.
triggers: clickhouse, olap
---

> **Source:** ssrjkk/agent-skills — `.claude/skills/database/clickhouse/SKILL.md`
> **License:** MIT (Copyright (c) 2026 ssrjkk)
> **Original Claude Code skill:** `clickhouse` (tools: not stated; model: inherit)
> **Adapted for Website Builder:** website-builder site (TypeScript/Node/Express on port 3000) + Kotlin/Android app.

## Website Builder adaptation notes

- **Website Builder role:** this skill's prompt maps to the Website Builder multi-agent team. The **Planner** owns requirements and the checklist below; the **Coder** implements; the **Reviewer** checks correctness and safety; the **Tester** validates behaviour and failure modes. Read this file with `view_file` before following it.
- **Tools:** Claude Code tools map to Website Builder tools — Read/Glob/Grep → `view_file`, Write/Edit → `replace_file_content`, Bash → `run_command`, plus `read_skill`, `compile_applet`, `lint_applet`, `generate_image`.
- **Models — free only:** use `gemini-3.8-flash`, `gemini-3.5-flash-lite`, Groq, or OpenRouter free models. Never use paid models, paid APIs, or paid inference endpoints. Model choice follows the existing Website Builder `gemini-api` skill (`@google/genai` SDK, server-side keys behind `/api/*` Express routes).
- **No hooks, no plugins, no MCP servers.** Any upstream hook/plugin/MCP reference is dropped. Where the original text says "hook" or "MCP server", use the equivalent Website Builder tool call or ask the Website Builder Planner instead.
- **Verification:** `npx tsc --noEmit`, `npm run build`, `npm run lint` (site) / `ktlint`, Android Lint (app). No keys or secrets in code, logs, or chat.

# ClickHouse

> Columnar OLAP analytics with ClickHouse.

## Quick Start
```bash
docker run -p 8123:8123 -d clickhouse/clickhouse-server
clickhouse-client
```

## When to Use
- High-volume analytics and reporting
- Aggregations over large event datasets
- Timeseries and log analysis
- Dashboards and BI backends

## Best Practices

### Schema
- Use columnar MergeTree engines
- Choose the right engine (MergeTree, Replacing, Summing)
- Use LowCardinality for low-cardinality strings
- Pick types deliberately (DateTime, UInt, Float64)

### Partitioning & Order
- Partition by time for retention and scans
- Set ORDER BY to match filter/sort patterns
- Use TTL for data lifecycle
- Keep partitions balanced in size

### Querying
- Aggregate with GROUP BY; use materialized views
- Filter early; avoid SELECT * on wide tables
- Use sampling for very large results
- Leverage `argMax`, `uniq`, and `quantile` functions

### Operations
- Monitor disk, CPU, and query performance
- Use `system.query_log` for diagnostics
- Back up parts and metadata
- Distribute with Distributed tables when needed

## Dependencies
```bash
docker run -p 8123:8123 -d clickhouse/clickhouse-server
# Python: pip install clickhouse-connect
```

## Examples
```sql
-- Columnar table with TTL and partition
CREATE TABLE events (
  ts DateTime,
  user_id UInt64,
  action LowCardinality(String),
  value Float64
) ENGINE = MergeTree
PARTITION BY toYYYYMM(ts)
ORDER BY (user_id, ts)
TTL toDateTime(ts) + INTERVAL 90 DAY;
```
```sql
-- Aggregation query
SELECT
  toDate(ts) AS day,
  uniq(user_id) AS active_users,
  sum(value) AS total
FROM events
WHERE ts >= now() - INTERVAL 7 DAY
GROUP BY day
ORDER BY day;
```
```sql
-- Quantiles and argMax
SELECT
  quantile(0.95)(value) AS p95,
  argMax(action, ts) AS last_action
FROM events;
```
```python
import clickhouse_connect

client = clickhouse_connect.get_client(host="localhost", port=8123)
rows = client.query("SELECT count() FROM events").result_rows
print(rows)
```

## Step-by-Step
1. Choose the MergeTree engine and table layout.
2. Set partitioning and ORDER BY for access patterns.
3. Add TTL for retention.
4. Write aggregations with the right functions.
5. Add materialized views for hot aggregations.
6. Monitor query_log and disk.
7. Tune max_threads and memory.
8. Back up and plan scaling.

## Validation
1. Aggregations return correct results
2. Queries scan minimal partitions
3. TTL removes expired data
4. Query latency within budget at scale
5. Backups restore correctly

## Troubleshooting
- Slow queries: check partitions scanned and ORDER BY.
- High disk: adjust TTL and partition size.
- Memory errors: lower max_memory_usage or optimize queries.
