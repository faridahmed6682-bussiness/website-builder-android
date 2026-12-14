---
name: loki
description: Operate log aggregation with Grafana Loki: agents, labels, queries (LogQL), retention, and dashboards. Use for log observability.
triggers: loki, logql
---

> **Source:** ssrjkk/agent-skills — `.claude/skills/devops/loki/SKILL.md`
> **License:** MIT (Copyright (c) 2026 ssrjkk)
> **Original Claude Code skill:** `loki` (tools: not stated; model: inherit)
> **Adapted for Website Builder:** website-builder site (TypeScript/Node/Express on port 3000) + Kotlin/Android app.

## Website Builder adaptation notes

- **Website Builder role:** this skill's prompt maps to the Website Builder multi-agent team. The **Planner** owns requirements and the checklist below; the **Coder** implements; the **Reviewer** checks correctness and safety; the **Tester** validates behaviour and failure modes. Read this file with `view_file` before following it.
- **Tools:** Claude Code tools map to Website Builder tools — Read/Glob/Grep → `view_file`, Write/Edit → `replace_file_content`, Bash → `run_command`, plus `read_skill`, `compile_applet`, `lint_applet`, `generate_image`.
- **Models — free only:** use `gemini-3.8-flash`, `gemini-3.5-flash-lite`, Groq, or OpenRouter free models. Never use paid models, paid APIs, or paid inference endpoints. Model choice follows the existing Website Builder `gemini-api` skill (`@google/genai` SDK, server-side keys behind `/api/*` Express routes).
- **No hooks, no plugins, no MCP servers.** Any upstream hook/plugin/MCP reference is dropped. Where the original text says "hook" or "MCP server", use the equivalent Website Builder tool call or ask the Website Builder Planner instead.
- **Verification:** `npx tsc --noEmit`, `npm run build`, `npm run lint` (site) / `ktlint`, Android Lint (app). No keys or secrets in code, logs, or chat.

# Grafana Loki

> Log aggregation and querying with Loki.

## Quick Start
```bash
# single binary or docker compose with promtail + loki
docker run -p 3100:3100 -d grafana/loki:latest -config.file=/etc/loki/local-config.yaml
```

## When to Use
- Centralized log storage and querying
- Correlation with Prometheus metrics
- Log-based alerting
- Kubernetes pod logs at scale

## Best Practices

### Agents & Shipping
- Use Promtail or Alloy to ship logs
- Add structured labels (app, namespace, level)
- Keep label cardinality low
- Parse log lines into fields with pipelines

### Labels & Indexing
- Label by identifiers, not values (avoid explosion)
- Store high-cardinality fields as log content
- Use structured parsing (json, logfmt) in pipelines
- Streams keyed by label sets

### Querying (LogQL)
- Filter with `|=`, `|~`, `|json`, `|logfmt`
- Aggregate with range functions (`rate`, `count_over_time`)
- Use `{app="api"} |= "error" | json`
- Combine with PromQL metrics for correlation

### Operations
- Set retention and enforce limits
- Monitor ingestion and query latency
- Configure storage (filesystem/object store)
- Back up configuration and dashboards

## Dependencies
```bash
docker run -p 3100:3100 -d grafana/loki:latest -config.file=/etc/loki/local-config.yaml
# agent: promtail / alloy
```

## Examples
```yaml
# Promtail config
scrape_configs:
  - job_name: app
    static_configs:
      - targets: [localhost]
        labels:
          job: app
          __path__: /var/log/app/*.log
```
```logql
# Filter and count errors per minute
sum(rate({job="app"} |= "error" [1m])) by (level)
```
```logql
# Parse JSON and filter by field
{job="api"} | json | level="error" | message=~"timeout.*"
```
```yaml
# Loki limits
limits_config:
  retention_period: 720h
  max_query_lookback: 720h
  ingestion_rate_mb: 8
```

## Step-by-Step
1. Deploy Loki (single binary or HA).
2. Configure Promtail/Alloy to ship logs.
3. Set low-cardinality labels.
4. Add structured parsing pipelines.
5. Write LogQL queries for debugging and dashboards.
6. Add log-based alerts.
7. Set retention and limits.
8. Correlate logs with metrics in Grafana.

## Validation
1. Logs appear in Loki within expected latency
2. LogQL returns correct filtered results
3. Label cardinality stays low
4. Retention enforces the policy
5. Dashboards render logs with metrics

## Troubleshooting
- No logs: check Promtail targets and paths.
- Cardinality explosion: move high-cardinality values into log content.
- Slow queries: narrow label sets and time ranges.
