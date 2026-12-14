---
name: cloudsql-update-schema
description: Updates and validates database schema in src/db/schema.ts and ensures type safety across queries.
triggers: update schema, drizzle schema, db migration, drizzle push, schema update
---

# Cloud SQL Update Schema Skill
1. Keep table definitions synchronized in 'src/db/schema.ts'.
2. Export all tables and relation schemas with strict TypeScript infer types.
3. Re-verify the app build with compile_applet and lint_applet, plus run_build and run_tests for the project's own scripts, after schema updates.
