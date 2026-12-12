
# Conductor Docker Builds

## Pre-built docker images

Conductor server with support for the following backend:
1. Redis
2. Postgres
3. Mysql
4. Cassandra

### Docker File for Server and UI

[Docker Image Source for Server with UI](server/Dockerfile)

### Configuration Guide for Conductor Server
Conductor uses a persistent store for managing state.  
The choice of backend is quite flexible and can be configured at runtime using `conductor.db.type` property.

Refer to the table below for various supported backend and required configurations to enable each of them.

> [!IMPORTANT]
> 
> See [config.properties](docker/server/config/config.properties) for the required properties for each of the backends.
>
> | Backend    | Property                           |
> |------------|------------------------------------|
> | postgres   | conductor.db.type=postgres         |
> | redis      | conductor.db.type=redis_standalone |
> | mysql      | conductor.db.type=mysql            |
> | cassandra  | conductor.db.type=cassandra        |    
>

Conductor is using Elasticsearch or OpenSearch for indexing the workflow data.
Currently, Elasticsearch 8 and OpenSearch 2.x/3.x are supported. Elasticsearch 7 is deprecated and removed in 4.0.0.

We welcome community contributions for other indexing backends.

**Note:** Docker images use Elasticsearch 8 by default. Elasticsearch 7 is deprecated (removed in 4.0.0), Elasticsearch 6 is no longer supported, and OpenSearch 1.x is deprecated.

## Helm Charts
TODO: Link to the helm charts

## Run Docker Compose Locally
### Use the docker-compose to bring up the local conductor server.

| Docker Compose                                               | Description                |
|--------------------------------------------------------------|----------------------------|
| [docker-compose.yaml](docker-compose.yaml)                   | Redis + Elasticsearch 8    |
| [docker-compose-postgres.yaml](docker-compose-postgres.yaml) | Postgres (Postgres indexing) |
| [docker-compose-mysql.yaml](docker-compose-mysql.yaml)    | Mysql + Elasticsearch 8    |
| [docker-compose-redis-os.yaml](docker-compose-redis-os.yaml) | Redis + OpenSearch 2.x (legacy - use os2) |
| [docker-compose-redis-os2.yaml](docker-compose-redis-os2.yaml) | Redis + OpenSearch 2.x    |
| [docker-compose-redis-os3.yaml](docker-compose-redis-os3.yaml) | Redis + OpenSearch 3.x    |
