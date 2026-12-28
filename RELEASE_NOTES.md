# rec-server v0.2.3

Part of the OpenRec v0.2.3 source distribution.

- The server selects Parsson for JSON-P unless you set `-Djakarta.json.provider`. Spring's Jackson mapper reuses buffers per thread during Redis batch reads.
- Cluster starts with 768 graph probes at concurrency eight. Allow additional startup time when sizing health checks. Tune `RECOMMEND_WARMUP_REQUESTS` to adjust initial work and the admission ramp.
- Rebuild the container image to pick up the launcher that prepares the Linux descriptor table before JVM startup.
- Warm Cluster graphs in bounded batches, reject rank fallbacks during verification and increase recommendation concurrency gradually at the start of each burst. Inspect the current limit at `/ready`.
- Run the two constant-time item feature preparation nodes on the graph caller with the existing publication deadlines.
- Read Hot and New from Elasticsearch. Merge the Cluster live index with the published New snapshot and apply visibility rules at request time. Standalone reads only the published snapshot.
- Keep entity writes independent of board indexing. Kafka remains a Cluster dependency. Redis still serves exposure filters, behavior and entity state.
- Expose recall normalization and fusion options through the serving graph. Reduce graph tracing and logging work on the request path.
- Build the server, protocol and operation plug-in together with JDK 21. Replace the old plug-in JAR when upgrading.

See the [component guide](README.md) for setup and configuration.
