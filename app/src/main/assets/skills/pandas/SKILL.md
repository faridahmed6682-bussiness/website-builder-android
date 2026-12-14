---
name: pandas
description: Analyze and transform tabular data with pandas: dataframes, cleaning, aggregation, joins, and time series. Use for any data analysis or ETL task.
triggers: pandas, etl
---

> **Source:** ssrjkk/agent-skills — `.claude/skills/data/pandas/SKILL.md`
> **License:** MIT (Copyright (c) 2026 ssrjkk)
> **Original Claude Code skill:** `pandas` (tools: not stated; model: inherit)
> **Adapted for Website Builder:** website-builder site (TypeScript/Node/Express on port 3000) + Kotlin/Android app.

## Website Builder adaptation notes

- **Website Builder role:** this skill's prompt maps to the Website Builder multi-agent team. The **Planner** owns requirements and the checklist below; the **Coder** implements; the **Reviewer** checks correctness and safety; the **Tester** validates behaviour and failure modes. Read this file with `view_file` before following it.
- **Tools:** Claude Code tools map to Website Builder tools — Read/Glob/Grep → `view_file`, Write/Edit → `replace_file_content`, Bash → `run_command`, plus `read_skill`, `compile_applet`, `lint_applet`, `generate_image`.
- **Models — free only:** use `gemini-3.8-flash`, `gemini-3.5-flash-lite`, Groq, or OpenRouter free models. Never use paid models, paid APIs, or paid inference endpoints. Model choice follows the existing Website Builder `gemini-api` skill (`@google/genai` SDK, server-side keys behind `/api/*` Express routes).
- **No hooks, no plugins, no MCP servers.** Any upstream hook/plugin/MCP reference is dropped. Where the original text says "hook" or "MCP server", use the equivalent Website Builder tool call or ask the Website Builder Planner instead.
- **Verification:** `npx tsc --noEmit`, `npm run build`, `npm run lint` (site) / `ktlint`, Android Lint (app). No keys or secrets in code, logs, or chat.

# Pandas

> Analyzing and transforming tabular data with pandas.

## Quick Start
```bash
pip install pandas
python -c "import pandas as pd; print(pd.read_csv('data.csv').head())"
```

## When to Use
- Cleaning and reshaping tabular datasets
- Aggregations, joins, and pivots
- Time series analysis and resampling
- ETL steps before machine learning

## Best Practices

### Data Loading
- Specify `dtype`, `parse_dates`, and `usecols` to avoid surprises
- Use `read_parquet`/`read_csv` with explicit schema
- Chunk large files with `chunksize` or use Dask/Polars for scale
- Validate shape and nulls right after loading

### Cleaning
- Use vectorized ops; avoid row-wise loops
- Handle missing data deliberately (`fillna` vs `dropna`)
- Normalize types: datetime, categorical, numeric
- Keep an audit trail of transformations

### Performance
- Prefer vectorized operations over `.apply`/`.iterrows`
- Use `groupby` aggregations instead of loops
- Convert object columns to categorical for speed
- Set indexes for joins; avoid merge on object columns

## Dependencies
```bash
pip install pandas numpy
# scale: polars, dask, pyarrow
```

## Examples
```python
import pandas as pd

df = pd.read_csv("sales.csv", parse_dates=["date"], dtype={"qty": "int32"})
df.info()
print(df.isna().sum())
```
```python
# Cleaning
df["price"] = df["price"].str.replace("$", "").astype(float)
df = df.dropna(subset=["order_id"])
df["date"] = pd.to_datetime(df["date"], errors="coerce")
df = df[df["qty"] > 0]
```
```python
# Aggregation
by_region = (
    df.groupby("region", as_index=False)
      .agg(total=("amount", "sum"), orders=("order_id", "nunique"))
      .sort_values("total", ascending=False)
)
print(by_region.head())
```
```python
# Time series resampling
daily = df.set_index("date")["amount"].resample("D").sum()
monthly = daily.resample("ME").mean()
print(monthly.head())
```

## Step-by-Step
1. Load data with explicit dtypes and date parsing.
2. Profile: shape, columns, nulls, and unique counts.
3. Clean types and missing values deliberately.
4. Filter and transform with vectorized operations.
5. Aggregate with `groupby`; reshape with pivot/merge.
6. For time series, resample and window correctly.
7. Export with explicit schema (parquet preferred).
8. Verify outputs against the source invariants.

## Validation
1. No unexpected nulls or type errors after cleaning
2. Aggregations match manually computed totals
3. Joins don't multiply rows unexpectedly
4. Date ranges and resampling are correct
5. Results reproducible with a fixed seed (if sampling)

## Troubleshooting
- MemoryError: use dtypes, chunking, or Polars.
- Wrong joins: check key types and duplicates before merge.
- Slow loops: convert to vectorized or `groupby` operations.
