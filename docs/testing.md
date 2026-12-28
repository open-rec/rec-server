# Testing

[OpenRec Recommendation Server](../README.md)

Run the following from the `rec-server` root with JDK 21 and Maven.

```shell
mvn -pl graph test
mvn -pl server -am test
mvn -pl server -am -Dtest=RecallStoreUnitTest test
```

To exercise live stores, start the Standalone storage services on an isolated
test host. Confirm that the application profile points to those services.
Run the following opt-in tests. They use unique keys and indexes and clean
up their writes.

```shell
mvn -pl server -am -Dopenrec.live.stores=true -Dtest=EsServiceTest,RedisServiceTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

An Elasticsearch bulk response can mix accepted and rejected operations.
`EsService.bulk` throws `IOException` for partial failures. Inspect the
stored records before retrying a batch.

Built-in operation rules are available on the classpath.
Additional operation rules must be loaded before activating graphs that reference them.

See [`server`](../server) for implementation conventions, [`graph`](../graph) for node development, and
[`contrib`](../contrib) for operation-rule development.
