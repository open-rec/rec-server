# Testing

[OpenRec Recommendation Server](../README.md)

Run the following from the `rec-server` root with JDK 21 and Maven.

```shell
mvn -pl graph test
mvn -pl server -am test
mvn -pl server -am -Dtest=RecallStoreUnitTest test
```

Most tests are isolated units. Integration tests such as `EsServiceTest` and `RedisServiceTest`
require their backing services. Built-in operation rules are available on the classpath.
Additional operation rules must be loaded before activating graphs that reference them.

See [`server`](../server) for implementation conventions, [`graph`](../graph) for node development, and
[`contrib`](../contrib) for operation-rule development.
