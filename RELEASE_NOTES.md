# rec-server v0.2.5

- Surface partial Elasticsearch bulk failures and add opt-in live Redis and Elasticsearch tests.
- Route eligible item requests to pinned experiment graphs and return the actual assignment and trace context. Separate manual previews from ordinary traffic.
- Record decisions and outcomes in a bounded Standalone buffer or the Cluster experiment topic. Preserve existing recommendation and mutation API versions.

For deployment and rollback, follow the [OpenRec v0.2.5 release notes](https://github.com/open-rec/openrec/blob/v0.2.5/RELEASE_NOTES.md).
