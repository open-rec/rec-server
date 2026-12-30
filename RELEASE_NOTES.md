# OpenRec Recommendation Server v0.2.7

- Expose item and user component templates, typed graph ports and a validation endpoint for editable Runtime graphs.
- Support multiple instances of a recall component with distinct channel names. Reject ambiguous sources, missing dependencies, incompatible connections and cycles before publication.
- Restore published topologies on restart and retain support for earlier graph snapshots. Keep recommendation API and Kafka event formats unchanged.

## Upgrade and rollback

Upgrade every serving replica before publishing graphs from the new console.
Use the [graph API](https://github.com/open-rec/rec-server/blob/v0.2.7/docs/graphs.md)
to validate the complete graph, publish with the current revision and check
synchronization and readiness on all replicas.

Build the operation plugin and server together. Back up runtime storage and
pending experiment outboxes before switching. For rollback, restore a graph
that the earlier version supports before downgrading the server and plugin.
