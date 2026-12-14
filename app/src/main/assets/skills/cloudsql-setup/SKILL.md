---
name: cloudsql-setup
description: PostgreSQL / Drizzle ORM schema design (src/db/schema.ts), relational modeling, and parameterized queries.
triggers: postgres, postgresql, sql, drizzle, relational, database, schema
---

# Cloud SQL / PostgreSQL & Drizzle Skill
1. Define normalized tables and foreign keys in 'src/db/schema.ts' using 'drizzle-orm/pg-core'.
2. Keep all DB connections and queries strictly on the server ('server.ts' / 'server/*'), never in browser code.
3. Always use parameterized Drizzle queries or prepared statements to prevent SQL injection.
