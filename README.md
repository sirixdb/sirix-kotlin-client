# sirix-kotlin-client

A synchronous Kotlin/JVM client for the [SirixDB](https://github.com/sirixdb/sirix)
REST API: a temporal, versioned JSON and XML store that keeps every revision of
every resource and lets you read, diff and query any of them.

```kotlin
val sirix = Sirix.connect("http://localhost:9443", "admin", "admin")

val database = sirix.database("library", DbType.JSON)
database.create()

val books = database.getResource("books")
books.create("""[{"title":"Moby Dick"}]""", hashType = HashType.ROLLING)

// A write creates a revision; nothing is overwritten.
books.update(nodeId = 2, data = """{"title":"Hamlet"}""", insert = InsertPosition.AS_RIGHT_SIBLING)

println(books.readTree())                       // both books, current revision
println(books.read(revision = Revision.of(1)))  // only Moby Dick, as of revision 1
println(books.diff(firstRevision = 1, secondRevision = 2).diffs)
```

Against a server started for local use without authentication
(`SIRIX_AUTH_MODE=none`), connect anonymously instead:

```kotlin
val sirix = Sirix.connectAnonymously("http://localhost:9443")
```

## Installing

For publication status, see [release readiness](RELEASING.md#readiness).
To use the current source checkout locally, run `./gradlew publishToMavenLocal`
and add the snapshot to your application:

```kotlin
repositories {
    mavenLocal()
    mavenCentral()
}

dependencies {
    implementation("io.sirix:sirix-kotlin-client:1.0.0-SNAPSHOT")
}
```

Requires Java 21 or newer. OkHttp and Jackson are `api` dependencies: the client
exposes `OkHttpClient` so you can supply your own (timeouts, proxy,
interceptors, connection pool) and `JsonNode` so document content stays a
Jackson tree rather than a second representation you have to convert.

## What it covers

| | |
|---|---|
| Databases | create, list (with or without resources), delete, delete all |
| Resources | create (single or multipart bulk), read, update, delete, existence check |
| Time travel | read any revision by number or timestamp, a range of revisions, the commit history, the path summary, revert |
| Diffs | between two revisions, optionally with the inserted data |
| Queries | JSONiq/XQuery with sequence windows, commit metadata and query plans |
| Concurrency | `If-Match` preconditions, with the node hash fetched for you when you do not pass one |
| Auth | Keycloak username/password with automatic refresh, logout, and anonymous for `auth.mode=none` |
| Convenience | `JsonStore`, a record-collection view built on JSONiq |

Reads take the server's parameters directly — `nodeId`, `revision`,
`maxLevel`, `maxChildren`, `numberOfNodes`, `nextTopLevelNodes`, `startNodeKey`,
`withMetaData`, `prettyPrint` — so anything the REST API can express, the client
can express.

### Paging a large resource

`nextTopLevelNodes` caps the records returned and `startNodeKey` is the cursor:
the node key of the last record you received. `readRecordPage` asks for the keys
alongside the records and hands you the next cursor, so the loop is the obvious
one:

```kotlin
var cursor: Long? = null
do {
    val page = books.readRecordPage(nextTopLevelNodes = 100, startNodeKey = cursor)
    page.values().forEach { handle(it) }
    cursor = page.nextStartNodeKey
} while (cursor != null)
```

`readRecords` is the untyped form, if you want the records and not their keys.
Either way the response shape is handled for you: the first page arrives as a
bare array and later pages wrapped in `{"value":[…]}`.

Do not send `lastTopLevelNodeKey`, whatever older documentation says. A current
server rejects it with a 400, and before it did, it quietly re-served page one
for ever.

### Errors

HTTP errors raise `SirixHttpClientException` with the status, the server's
message when available and the raw body. Specific subtypes cover 400, 401,
403, 404 and 5xx; other HTTP statuses use the base type. Existence checks
return `false` for unsuccessful HTTP responses.

```kotlin
try {
    books.update(nodeId = 2, data = """{"title":"Hamlet"}""", insert = InsertPosition.AS_RIGHT_SIBLING, ifMatch = staleHash)
} catch (e: SirixBadRequestException) {
    // Inspect e.serverMessage: 400 can mean a stale hash or invalid input.
}
```

`SirixNotFoundException`, `SirixUnauthorizedException`, `SirixForbiddenException`,
`SirixServerException` distinguish those HTTP errors.
`SirixResponseDecodingException` reports invalid responses detected by the
transport decoder; helpers that decode Jackson trees can propagate Jackson
exceptions. Transport failures, including refusal to replay a resource query,
propagate as `java.io.IOException`. After an ambiguous write or query failure,
follow the [transport retry contract](docs/CONTRACT.md#1-transport-and-authentication)
before retrying explicitly.

## Which server does it speak to?

The wire contract is written down, requirement by requirement, in
[`docs/CONTRACT.md`](docs/CONTRACT.md), with the server-side oracle cited for
each rule and the server defects found while measuring it listed at the end.
The requirement-to-test table is maintained as documentation; it does not
claim automated coverage enforcement.

Two suites prove it:

* `./gradlew test` — contract tests against a fake server. They assert the
  exact bytes the client puts on the wire, and run anywhere, offline.
* `./gradlew integrationTest` — tests against a real SirixDB. Skipped unless
  `SIRIX_IT_URL` is set.

```bash
docker run -d --name sirix -e SIRIX_AUTH_MODE=none -p 9443:9443 sirixdb/sirix:latest
SIRIX_IT_URL=http://localhost:9443 ./gradlew integrationTest
```

Add `SIRIX_IT_USER` and `SIRIX_IT_PASSWORD` to exercise the authenticated path
against a Keycloak-backed server instead.

CI passes `-PtestJavaVersion=21` or `25` to run the contract suite on each
selected JDK, while compilation still targets Java 21. `BuildRuntimeTest` checks
the actual test runtime and the library class-file version. CI runs the
integration suite against the
server image the contract was measured against (pinned by digest), and the same
integration suite against `sirixdb/sirix:latest` as an advisory drift watch — so
the next time the REST API moves, a build says so.

## Releasing

See [`RELEASING.md`](RELEASING.md).

## Licence

[MIT](LICENSE).
