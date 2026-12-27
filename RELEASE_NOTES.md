# rec-server v0.2.2

Part of the OpenRec v0.2.2 source distribution.

- Fetch Elasticsearch vector IDs from keyword doc values and decode Redis item batches directly.
- Negotiate compact score requests with rank-engine while retaining full input for models that use per-candidate context.
- Cancel completed graph timers promptly. Compose defaults to 20 blocking API threads with a 256-entry queue. Standalone accepts `OPENREC_STANDALONE_CPUSET` for the serving JVM.
- Use JDK 21 and rebuild the server and matching operation plugin together. Custom vector indexes must expose the ID keyword through doc values.

Use the [pinned component set](https://github.com/open-rec/openrec/blob/v0.2.2/release/openrec.json)
and the [upgrade and rollback guide](https://github.com/open-rec/openrec/blob/v0.2.2/RELEASE_NOTES.md).
See the [changelog](https://github.com/open-rec/rec-server/blob/v0.2.2/CHANGELOG.md).
