---
name: apache-spark
description: Process large-scale data with Apache Spark: DataFrames, SQL, joins, partitioning, and optimization. Use for big data and ETL.
triggers: apache spark, apache, spark, dataframes, sql, etl
---

> **Source:** ssrjkk/agent-skills — `.claude/skills/data/apache-spark/SKILL.md`
> **License:** MIT (Copyright (c) 2026 ssrjkk)
> **Original Claude Code skill:** `apache-spark` (tools: not stated; model: inherit)
> **Adapted for Website Builder:** website-builder site (TypeScript/Node/Express on port 3000) + Kotlin/Android app.

## Website Builder adaptation notes

- **Website Builder role:** this skill's prompt maps to the Website Builder multi-agent team. The **Planner** owns requirements and the checklist below; the **Coder** implements; the **Reviewer** checks correctness and safety; the **Tester** validates behaviour and failure modes. Read this file with `view_file` before following it.
- **Tools:** Claude Code tools map to Website Builder tools — Read/Glob/Grep → `view_file`, Write/Edit → `replace_file_content`, Bash → `run_command`, plus `read_skill`, `compile_applet`, `lint_applet`, `generate_image`.
- **Models — free only:** use `gemini-3.8-flash`, `gemini-3.5-flash-lite`, Groq, or OpenRouter free models. Never use paid models, paid APIs, or paid inference endpoints. Model choice follows the existing Website Builder `gemini-api` skill (`@google/genai` SDK, server-side keys behind `/api/*` Express routes).
- **No hooks, no plugins, no MCP servers.** Any upstream hook/plugin/MCP reference is dropped. Where the original text says "hook" or "MCP server", use the equivalent Website Builder tool call or ask the Website Builder Planner instead.
- **Verification:** `npx tsc --noEmit`, `npm run build`, `npm run lint` (site) / `ktlint`, Android Lint (app). No keys or secrets in code, logs, or chat.

# Apache Spark

> Large-scale distributed data processing with Spark.

## Quick Start
```bash
pip install pyspark
pyspark  # interactive shell
```

## When to Use
- Processing datasets too big for a single machine
- Distributed ETL and analytics
- Streaming (Structured Streaming)
- Machine learning at scale (MLlib)

## Best Practices

### DataFrames & SQL
- Prefer DataFrames over RDDs for most work
- Use Spark SQL for familiar declarative queries
- Cache intermediate DataFrames when reused
- Use `broadcast` for small join tables

### Optimization
- Avoid shuffles; use partitioning and bucketing
- Filter and select early to reduce data
- Use `repartition`/`coalesce` deliberately
- Monitor stages and shuffle in the UI

### Joins & Aggregations
- Broadcast small tables with `broadcast()`
- Join on bucketed/partitioned keys
- Use `groupBy` with aggregation functions
- Prefer window functions carefully

### Resource Tuning
- Set `spark.executor.memory` and cores
- Tune `spark.sql.shuffle.partitions`
- Use dynamic allocation
- Balance partitions to avoid skew

## Dependencies
```bash
pip install pyspark
```

## Examples
```python
from pyspark.sql import SparkSession
from pyspark.sql import functions as F

spark = SparkSession.builder.appName("etl").getOrCreate()

df = spark.read.parquet("s3://bucket/events")
print(df.printSchema())
```
```python
# ETL with filters and aggregations
result = (
    df.filter(F.col("status") == "paid")
      .groupBy("region")
      .agg(F.sum("amount").alias("total"), F.count("*").alias("orders"))
      .orderBy(F.desc("total"))
)
result.show()
```
```python
# Broadcast join
from pyspark.sql.functions import broadcast

users = spark.read.parquet("users.parquet").cache()
joined = df.join(broadcast(users), "user_id")
```
```sql
-- Spark SQL
SELECT region, sum(amount) AS total
FROM events
WHERE status = 'paid'
GROUP BY region
ORDER BY total DESC
```

## Step-by-Step
1. Start a SparkSession with tuned config.
2. Load data (parquet/json/table).
3. Transform with DataFrames/SQL.
4. Optimize: broadcast, partitioning, caching.
5. Write results in a columnar format.
6. Monitor the Spark UI for skew and shuffles.
7. Tune executors and partitions.
8. Schedule jobs (Airflow/spark-submit).

## Validation
1. Results match a small reference computation
2. Shuffles are minimized
3. No task skew (balanced partitions)
4. Caching speeds up reused data
5. Job completes within the budget

## Troubleshooting
- OOM: reduce executor memory or partition data.
- Skew: salt keys or repartition.
- Slow shuffles: tune shuffle.partitions and bucketing.
