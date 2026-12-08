# Deploying on Railway

The full step-by-step guide (database, backend, frontend, variables, volume, data migration) is in the
**office-chat-frontend** repo: `DEPLOY-RAILWAY.md`.

This repo's part: `Dockerfile` + `railway.json` (Railway builds the image and health-checks `/api/health`).
All settings come from environment variables; see `src/main/resources/application.properties`.

## Database backups (R2)

With `R2_BACKUP_BUCKET` set, the backend runs `pg_dump` every night at 03:00 (Pakistan time) and uploads it to that
R2 bucket: `daily/office-chat-YYYY-MM-DD.dump` every day and `monthly/office-chat-YYYY-MM.dump` once a month. After
each deploy it also makes today's copy if it is missing. The logs say `Database backup saved: ...`, or
`DATABASE BACKUP FAILED: ...`. How long copies are kept is set by the bucket's lifecycle rules (daily/ 30 days,
monthly/ 365 days).

To restore: download a `.dump` from Cloudflare (R2 > bucket > object > Download), then, with PostgreSQL 18 installed,

    pg_restore --clean --if-exists --no-owner --no-acl -h <PGHOST> -p <PGPORT> -U <PGUSER> -d <PGDATABASE> office-chat-YYYY-MM-DD.dump

using the Postgres service's public connection details from Railway (Postgres > Variables / Connect). Practise it
on a local database first: `createdb test_restore` then the same command with `-h localhost -d test_restore`.

**Check it any time:** Admin Panel → Backups → *Check latest backup*. The server downloads the newest backup and
reads it with `pg_restore --list` (what a restore uses), so a cut-off or damaged file shows up red. The live
database isn't touched.

**Monthly restore drill (10 minutes, first Monday of the month).** A backup you have never restored is a guess:

1. Download yesterday's `daily/....dump` from Cloudflare R2.
2. `createdb -h localhost -U postgres drill`
3. `pg_restore --no-owner --no-acl -h localhost -U postgres -d drill office-chat-YYYY-MM-DD.dump`
4. `psql -h localhost -U postgres -d drill -c "select count(*) from messages"`. The number should be close to
   the live app's.
5. `dropdb -h localhost -U postgres drill`

## Database changes (Flyway)

The schema lives in `src/main/resources/db/migration`. On startup Flyway runs any new `V<n>__name.sql` file once,
in order, and records it in the `flyway_schema_history` table. Hibernate then only *checks* that the entities
match (`ddl-auto=validate`); if they don't, the new version refuses to start, the health check fails, and Railway
keeps the old version running. The log names the missing column.

To change the schema: add the next file, for example `V3__add_user_timezone.sql` with the `ALTER TABLE`, together
with the entity change. Never edit a file that has already run (Flyway would refuse to start because the checksum
changed). `V1__baseline.sql` is the schema as it was when Flyway was added. Databases that already existed were
marked as V1 without running it.

## Error alerts and uptime

- **Sentry** (free): create a project for *Java / Spring Boot* and one for *JavaScript / Browser*. Put the first
  DSN in Railway → office-chat-backend → Variables as `SENTRY_DSN`, and the second in Vercel → Settings →
  Environment Variables as `NEXT_PUBLIC_SENTRY_DSN` (then redeploy Vercel, since it's read at build time). Crashes,
  server errors and every `log.error` (including a failed backup) are emailed to you. Message text is never sent.
- **UptimeRobot** (free): an *HTTPS* monitor on `https://<backend-domain>/api/health` every 5 minutes. That URL
  also checks the database, so you're emailed if either is down.
