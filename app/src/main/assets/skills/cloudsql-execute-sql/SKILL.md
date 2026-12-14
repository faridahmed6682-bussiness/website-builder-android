---
name: cloudsql-execute-sql
description: Executes SQL statements on the database instance for DQL/DML operations, seeding, data queries, and debugging.
triggers: execute sql, sql query, seed database, run query, query data, sql statement
---

# Cloud SQL Execute SQL Skill
1. Use 'cloudsql_execute_sql' for DQL/DML operations (SELECT, INSERT, UPDATE, DELETE).
2. Do not use for destructive DROP TABLE or DROP DATABASE operations.
3. Always verify table schema with 'src/db/schema.ts' before writing complex joins.
