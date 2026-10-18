# rec-server v0.2.0

Released: 2026-10-18

Part of the coordinated OpenRec v0.2.0 source release.

## Changes since v0.1.0

- Unify recall inputs under requestTrigger and align item/user graph channels and Elasticsearch serving tables.
- Add optional online title embedding search and configurable virtual-thread graph execution.
- Improve graph controls, recommendation fallbacks and event deletion contracts.

## Installation and compatibility

Requires Java 21. Maven artifacts and the PF4J plugin are versioned 0.2.0 together. Rebuild SDK and data-processor consumers with rec-proto 0.2.0. Custom nodes must migrate old trigger ports to requestTrigger. Standalone may bypass ranking; cluster uses rank-engine.

See the [distribution upgrade and rollback instructions](https://github.com/open-rec/openrec/blob/v0.2.0/RELEASE_NOTES.md) for the complete compatible component set and persisted configuration migrations.

## Validation and publication

The [validation record](https://github.com/open-rec/openrec/blob/v0.2.0/release/VALIDATION.md) distinguishes release checks from maintainer-reported prior CI and integration results. GitHub Actions publishes source archives and SHA-256 checksums; Maven Central, PyPI and versioned container registries are not populated by this workflow.
