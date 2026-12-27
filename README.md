<img src="assets/banner-backend.svg" alt="Quipu backend" width="100%">

# Quipu Metrics Backend

The service behind `api.quipumetrics.org`. It receives submissions that follow
the [Quipu protocol](https://github.com/quipumetrics/protocol), aggregates them
every 30 minutes and serves the results to the website.

Built with Java 21, Spring Boot and MariaDB.

## How data moves

1. `POST /v1/data/{platform}` checks the size, the JSON Schema and the rate
   limits, then stores the raw payload. The country comes from the
   `CF-IPCountry` header. The IP address is only used in memory for the rate
   limit.
2. A job aggregates each closed 30 minute window into the rollup tables.
3. The read API answers from the rollups. Raw payloads live in daily partitions
   and are dropped after 7 days, once their rollups exist.

## Running

You need JDK 21 and a MariaDB database. The service is tested on MariaDB 11.8.
The backend creates its tables on startup, so its user needs `SELECT`, `INSERT`,
`UPDATE`, `DELETE`, `CREATE`, `ALTER` and `DROP`.

```sh
./gradlew bootJar
QUIPU_DB_PASSWORD=secret java -jar build/libs/backend-0.1.0.jar
```

It listens on port 9090.

| Variable | Default | Purpose |
|----------|---------|---------|
| `QUIPU_BIND` | `127.0.0.1` | Address to listen on |
| `QUIPU_DB_URL` | `jdbc:mariadb://127.0.0.1:3306/quipu` | JDBC URL |
| `QUIPU_DB_USER` | `quipu` | Database user |
| `QUIPU_DB_PASSWORD` | blank | Database password |
| `QUIPU_PANEL_TOKEN` | blank | Token shared with the web server. Blank disables the panel API |
| `QUIPU_ADMINS` | blank | GitHub user ids of the administrators, comma separated |

### Behind a reverse proxy

The backend trusts `X-Forwarded-For` only from the address in
`server.tomcat.remoteip.internal-proxies`, in `application.yml`. That proxy must
replace the header with the real client address and pass `CF-IPCountry` through.
Otherwise a client could choose its own address and avoid the rate limit.

## API

### Public

| Request | Returns |
|---------|---------|
| `GET /v1/services?q=&page=` | Public services, 50 per page, most hosts first |
| `GET /v1/services/{id}` | Current figures, peaks and chart definitions |
| `GET /v1/services/{id}/history?range=` | Hosts and players over time |
| `GET /v1/services/{id}/charts` | Current values of each chart |
| `GET /v1/services/{id}/charts/{chartId}/history?range=` | One chart over time |

`range` is `24h`, `7d`, `30d` (the default) or `1y`. The last three requests also
accept `platform` or `family` to narrow the data.

### Panel

Only the web server calls `/v1/panel`. It sends `Authorization: Bearer <token>`
with the shared token and the GitHub id of the signed in user in `X-Quipu-User`.

| Request | Purpose |
|---------|---------|
| `PUT /user` | Save the login of the user |
| `GET /user` | Tell whether the user is an administrator |
| `GET /services` | List the services of the user |
| `POST /services` | Create a service |
| `PUT /services/{id}` | Change its name or visibility |
| `PUT /services/{id}/charts` | Replace its chart definitions |
| `GET /services/{id}/submissions` | Show its latest submissions |
| `PUT`, `DELETE /services/{id}/bstats/{bstatsId}` | Ask to link a bStats plugin id, or remove the link |
| `POST`, `DELETE /services/{id}/deletion-request` | Ask for its deletion, or cancel the request |
| `GET /admin/deletion-requests` | List the pending requests |
| `POST /admin/deletion-requests/{id}/approve` | Delete the service |
| `DELETE /admin/deletion-requests/{id}` | Reject the request |
| `GET /admin/bstats-links` | List the pending bStats links |
| `POST /admin/bstats-links/{serviceId}/{bstatsId}/approve` | Approve a link |
| `DELETE /admin/bstats-links/{serviceId}/{bstatsId}` | Reject a pending link |

Owners cannot delete a service themselves. An administrator has to approve the
request.

A service can link the bStats plugin ids that hold its older versions, once an
administrator approves them. The backend stores only those ids and their approval
state: it never calls bStats, and the browser reads the figures from bStats.

## Tests

```sh
./gradlew test
```

The integration tests are skipped unless `QUIPU_TEST_DB_URL`,
`QUIPU_TEST_DB_USER` and `QUIPU_TEST_DB_PASSWORD` point to a MariaDB database.
Use an empty one: the tests refuse to run if it already has Quipu tables, and
drop their own when they finish.

```sh
docker run -d --rm --name quipu-test-db --tmpfs /var/lib/mysql \
  -e MARIADB_ROOT_PASSWORD=root -e MARIADB_DATABASE=quipu_test \
  -p 127.0.0.1:33307:3306 mariadb:11.8
```

`src/main/resources/submission.schema.json` is a copy of the schema in the
protocol repository. Update both together.

## License

Released under the [GNU AGPL v3](LICENSE). If you run a modified version as a
network service, you must offer its source code to its users.
