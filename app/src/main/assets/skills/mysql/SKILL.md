---
name: mysql
description: Design and operate MySQL: schema, InnoDB tuning, indexing, transactions, replication, and query optimization. Use for relational workloads.
triggers: mysql, innodb
---

> **Source:** ssrjkk/agent-skills — `.claude/skills/database/mysql/SKILL.md`
> **License:** MIT (Copyright (c) 2026 ssrjkk)
> **Original Claude Code skill:** `mysql` (tools: not stated; model: inherit)
> **Adapted for Website Builder:** website-builder site (TypeScript/Node/Express on port 3000) + Kotlin/Android app.

## Website Builder adaptation notes

- **Website Builder role:** this skill's prompt maps to the Website Builder multi-agent team. The **Planner** owns requirements and the checklist below; the **Coder** implements; the **Reviewer** checks correctness and safety; the **Tester** validates behaviour and failure modes. Read this file with `view_file` before following it.
- **Tools:** Claude Code tools map to Website Builder tools — Read/Glob/Grep → `view_file`, Write/Edit → `replace_file_content`, Bash → `run_command`, plus `read_skill`, `compile_applet`, `lint_applet`, `generate_image`.
- **Models — free only:** use `gemini-3.8-flash`, `gemini-3.5-flash-lite`, Groq, or OpenRouter free models. Never use paid models, paid APIs, or paid inference endpoints. Model choice follows the existing Website Builder `gemini-api` skill (`@google/genai` SDK, server-side keys behind `/api/*` Express routes).
- **No hooks, no plugins, no MCP servers.** Any upstream hook/plugin/MCP reference is dropped. Where the original text says "hook" or "MCP server", use the equivalent Website Builder tool call or ask the Website Builder Planner instead.
- **Verification:** `npx tsc --noEmit`, `npm run build`, `npm run lint` (site) / `ktlint`, Android Lint (app). No keys or secrets in code, logs, or chat.

# MySQL

> Designing and operating MySQL databases.

## Quick Start
```bash
docker run --name mysql -e MYSQL_ROOT_PASSWORD=secret -p 3306:3306 -d mysql:8
mysql -h 127.0.0.1 -u root -p
```

## When to Use
- Relational data with strong consistency
- Web application backends (read-heavy)
- Transactions and standard SQL
- Proven operational tooling

## Best Practices

### Schema
- Use InnoDB (default) for transactions and FK
- Choose column types deliberately (INT, VARCHAR, DATETIME)
- Use utf8mb4 for full Unicode
- Normalize core; denormalize for hot reads

### Indexing
- Index columns used in WHERE/JOIN/ORDER BY
- Leftmost-prefix rule for composite indexes
- Cover frequently used columns to avoid lookups
- Avoid functions on indexed columns in WHERE

### Performance
- Use `EXPLAIN` to read query plans
- Batch inserts; avoid row-by-row in loops
- Set `innodb_buffer_pool_size` for cache
- Use connection pooling in apps

### Operations
- Enable binary logging for replication/backup
- Use a replica for reads when needed
- Set `max_connections` and monitor slow queries
- Back up with mysqldump or Percona tools

## Dependencies
```bash
docker run --name mysql -e MYSQL_ROOT_PASSWORD=secret -p 3306:3306 -d mysql:8
# client: mysql -h 127.0.0.1 -u root -p
```

## Examples
```sql
-- Schema with types and indexes
CREATE TABLE users (
  id INT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
  email VARCHAR(255) NOT NULL,
  role VARCHAR(20) NOT NULL DEFAULT 'member',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE KEY uq_email (email),
  KEY idx_created (created_at)
) ENGINE=InnoDB;
```
```sql
-- Transaction with rollback safety
START TRANSACTION;
INSERT INTO orders (user_id, amount) VALUES (1, 99.99);
UPDATE users SET balance = balance - 99.99 WHERE id = 1;
COMMIT; -- or ROLLBACK on error
```
```sql
-- EXPLAIN to verify index usage
EXPLAIN SELECT id, email FROM users
WHERE created_at >= '2026-01-01' ORDER BY created_at LIMIT 50;
```
```sql
-- Batch insert
INSERT INTO logs (ts, level, msg) VALUES
  ('2026-09-01', 'info', 'a'),
  ('2026-09-01', 'warn', 'b');
```

## Step-by-Step
1. Model entities; choose column types and charset.
2. Write DDL with keys, indexes, and constraints.
3. Migrate with a versioned tool (Flyway/Alembic).
4. Add indexes for real query patterns.
5. Run `EXPLAIN` on hot queries.
6. Tune InnoDB and connection pooling.
7. Set up replication and backups.
8. Monitor slow queries and lock waits.

## Validation
1. Schema applies cleanly via migrations
2. `EXPLAIN` shows index usage
3. Transactions roll back on failure
4. Replica is in sync (for read scaling)
5. Backup/restore tested

## Troubleshooting
- Slow query: check EXPLAIN and composite index order.
- Deadlocks: keep transactions short; consistent lock order.
- High load: buffer pool, connection pool, read replicas.
