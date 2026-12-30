# Build and run

[OpenRec Recommendation Server](../README.md)

Run these commands in the `rec-server` directory. For a complete demo with data, use the [distribution quick start](https://github.com/open-rec/openrec#quick-start).

Use a JDK 21 installation for Maven and the online server (`JAVA_HOME` must point to it).
The Docker build and runtime stages both use Temurin 21. All modules, including `proto`,
`graph`, and `contrib`, compile with `--release 21`. Their consumers (SDK, openrec/init and
data-processor) must use Java 21. Spring Boot's BOM is imported only by `server`.

Application JSON uses Jackson 3. The Spring-managed mapper reuses parser buffers on the
current thread while Combine decodes a Redis MGET batch. Each request still reads Redis
and uses the existing JSON representation. No decoded items are shared between requests.

The Elasticsearch 8.5 transport uses Jackson 2 and JSON-P. The server selects the bundled
Parsson provider at startup to avoid repeated service discovery inside the executable JAR.
An explicit `-Djakarta.json.provider=<provider-class>` takes precedence.
OpenAPI is available at `/v3/api-docs` and Swagger UI at `/swagger-ui.html`.


```shell
mvn clean package -DskipTests
mkdir -p server/plugins
cp contrib/target/rec-contrib-0.2.7.jar server/plugins/
(cd server && java -jar target/rec-server-0.2.7.jar \
  --spring.profiles.active=standalone)
```

Use `mvn clean install -DskipTests` when the Java SDK or example loader needs the local
`rec-proto` artifact.

The default item graph uses the `rec-contrib` plugin. Before launching the jar directly, place it
under the server working directory:

```shell
mkdir -p server/plugins
cp contrib/target/rec-contrib-0.2.7.jar server/plugins/
```

Alternatively, set an explicit path:

```shell
java -Dopenrec.operation.plugin=/path/to/rec-contrib.jar \
  -jar server/target/rec-server-0.2.7.jar \
  --spring.profiles.active=standalone
```

The container build includes both the server and plugin. Start the corresponding
`bigdata-platform` mode first, then run one deployment:

```shell
docker compose -f docker-compose.standalone.yml up -d --build --wait
docker compose -f docker-compose.cluster.yml up -d --build --wait
```

- Standalone writes entities and behavior to Redis and bypasses rank-engine by default.
  `application-standalone.properties` explicitly disables online query embedding by default
  (`embedding.enabled=${EMBEDDING_ENABLED:false}`), so query text does not call vLLM.
  Enable it explicitly only when the inference service and title-vector index are available.
- Cluster publishes push mutations to Kafka, calls rank-engine, and expects clients to report real
  exposures.

The complete initialization and acceptance flows live in `openrec/deploy/standalone` and
`openrec/deploy/cluster`.

The Linux container launcher prepares space for 1,024 file descriptors before
starting the JVM. This keeps the first few waves of new connections from
growing the table while application threads are opening sockets and files.
The temporary descriptor closes immediately. The launcher leaves the process
limit unchanged and skips this step if the soft limit is below 1,024.
When diagnosing a burst, compare `FDSize` in `/proc/1/status` with the open
descriptors under `/proc/1/fd` in the container. A direct `java -jar` command
bypasses the launcher.
