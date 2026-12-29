# rec-server v0.2.6

- Persist serving graphs, routing and experiment plans in SQLite or PostgreSQL. Verify revisions locally and reject stale publications.
- Recover pending Cluster experiment decisions and outcomes from a per-instance SQLite outbox after a restart.
- Separate runtime and recommendation readiness. Add optional per-target concurrency limits, failure protection and metrics. Existing recommendation policies stay in place.

For deployment and rollback, follow the [OpenRec v0.2.6 release notes](https://github.com/open-rec/openrec/blob/v0.2.6/RELEASE_NOTES.md).
