# OpenRec Recommendation Server

[![CI](https://github.com/open-rec/rec-server/actions/workflows/ci.yml/badge.svg)](https://github.com/open-rec/rec-server/actions/workflows/ci.yml)
![Java](https://img.shields.io/badge/Java-21-ED8B00?logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring_Boot-4.1.1-6DB33F?logo=springboot&logoColor=white)
![Maven](https://img.shields.io/badge/build-Maven-C71A36?logo=apachemaven&logoColor=white)

Serve item and user recommendations and accept feedback through one HTTP API.
Each target runs its own graph of retrieval, filtering, merging, ranking and
post-processing nodes. Use `debug` to see which channels contributed candidates.

## API

Once the [sample environment](https://github.com/open-rec/openrec#quick-start) is running,
[send a recommendation](docs/api.md#quick-check) to `POST /api/recommend/item` or
`POST /api/recommend/user` on port `13579`. See the [Java, Go and Python SDKs](https://github.com/open-rec/sdk).

## Recommendation readiness

Check `GET /ready` before sending traffic. [Warmup and readiness](docs/readiness.md)
cover each target and route. `GET /health` checks process liveness.

## Recall store

Both modes read [retrieval tables](docs/recall.md#recall-store) from Elasticsearch.
Redis holds online entities, behavior and filter state. Cluster adds Kafka ingestion
and model scoring.

| Guide | What you can do |
|---|---|
| [Build and run](docs/running.md) | Build the server and plugin, configure Java 21 and select a deployment. |
| [Recommendation readiness](docs/readiness.md) | Configure warmup samples, admission control and readiness probes. |
| [HTTP API](docs/api.md) | Send requests, check push semantics and inspect recommendation diagnostics. |
| [Serving graphs and modules](docs/graphs.md) | Follow item and user requests through their default graphs. |
| [Serving graph and recall](docs/recall.md) | Map retrieval channels to aliases and inspect live item updates. |
| [Experiments and replay](docs/experiments.md) | Route live requests and replay the item graph at a fixed cutoff. |
| [Profiles and configuration](docs/configuration.md) | Set runtime budgets and diagnose slow nodes, fallbacks and logs. |
| [Testing](docs/testing.md) | Run module tests and find integration dependencies. |

[Graph engine](graph) · [Protocol](proto) · [Server](server) · [Operation plugins](contrib)

[OpenRec quick start](https://github.com/open-rec/openrec#quick-start) · [Release notes](RELEASE_NOTES.md) · [Changelog](CHANGELOG.md) · [Q&A](https://github.com/open-rec/openrec/discussions/categories/q-a)
