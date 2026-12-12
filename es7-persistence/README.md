# Elasticsearch 7.x Persistence -- REMOVED in 4.0.0

This module is a stub. It only fails startup with a migration message when a deployment still selects Elasticsearch 7.

## What happened?

The Elasticsearch 7 client carries [CVE-2025-37731](https://nvd.nist.gov/vuln/detail/CVE-2025-37731) and ES 7.x is near the end of its support life. Conductor 3.34 made Elasticsearch 8 the default and deprecated ES7; 4.0.0 removes it. See [#1725](https://github.com/conductor-oss/conductor/issues/1725).

The stub activates on:

```properties
conductor.indexing.type=elasticsearch
conductor.elasticsearch.version=7
```

`conductor.indexing.type=elasticsearch` without `conductor.elasticsearch.version=7` keeps working and resolves to Elasticsearch 8.

## Migration

```properties
conductor.indexing.type=elasticsearch8
conductor.elasticsearch.url=http://localhost:9200
```

All other `conductor.elasticsearch.*` properties remain the same. OpenSearch is also available via `conductor.indexing.type=opensearch2` or `opensearch3`.

If you need ES7 for now, stay on Conductor 3.x.

## Legacy code

The Elasticsearch 7.x implementation (with its git history) is archived at [conductor-oss/conductor-es7-persistence](https://github.com/conductor-oss/conductor-es7-persistence).
