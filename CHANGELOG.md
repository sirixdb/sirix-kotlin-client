# Changelog

This project follows [Semantic Versioning](https://semver.org/). Because the
client's job is to speak a protocol it does not own, each entry says which
server behaviour it tracks; `docs/CONTRACT.md` holds the requirement it came
from.

## [Unreleased]

### Added

* A contract specification with stable requirement IDs (`docs/CONTRACT.md`),
  executable contract tests naming them, and a documented requirement-to-test
  table.
* `src/integrationTest`: the contract suite against a real SirixDB, run by CI
  against the server image the contract was measured against and, as an
  advisory drift watch, against `sirixdb/sirix:latest`.
* `docs/CONTRACT.md`: the wire contract, requirement by requirement, with the
  server-side oracle cited for each and the server defects found while
  measuring it recorded at the end.
* Endpoints and parameters that the REST API has and the client did not:
  multipart bulk resource creation, whole-resource revert, the path summary, commit messages and
  commit timestamps on writes and queries, query plans, history ranges,
  `include-data` on diffs, `numberOfNodes`, `maxChildren` and `prettyPrint` on
  reads, logout, and the unauthenticated `health`, `metrics` and
  `openapi.yaml`.
* `Sirix.connectAnonymously` for a server started with `auth.mode=none`, which
  returns a token with neither an expiry nor a refresh token and needs no
  `Authorization` header.
* `NodeHash`, to convert between the hexadecimal `metadata.hash` and the
  decimal `ETag` — the same 64 bits in two bases.
* `readRecordPage`, which returns a page of records together with the cursor
  for the next one, and `MetadataNode.toDocument()`, which strips a
  `withMetaData` tree back to the document it describes. Node keys only come
  from a metadata read, and the pagination cursor is a node key, so paging was
  not expressible without them.
* Typed failures: `SirixBadRequestException`, `SirixUnauthorizedException`,
  `SirixForbiddenException`, `SirixNotFoundException`, `SirixServerException`
  and `SirixResponseDecodingException`, each carrying the status, the server's
  message and the raw body.

### Fixed

* The client could not authenticate at all: the token response binds
  Keycloak's snake_case field names, and only `access_token` is required.
  Every operation went through the failing decode, so the whole client was
  unusable.
* `Database.create()` never reached the network (`PUT` with a null body).
* The node-hash read, the update and the resource delete addressed
  `/{resource}` without the database segment.
* Pagination sends `startNodeKey`; the pre-1.0 `lastTopLevelNodeKey` re-served
  page one and is now refused by the server outright.
* `diff` sends integer `first-revision` and `second-revision`; it used to send
  `end-revision` and a timestamp parameter the endpoint does not have, so every
  diff was a 400.
* Metadata reads use the canonical spellings documented by KC-RES-06 in
  `docs/CONTRACT.md`; the former full-metadata spelling remains accepted by
  the server.
* Optimistic concurrency uses `If-Match`, not a request `ETag` header.
* `history`, `diff` and `pathSummary` always ask for JSON, because they are
  registered as JSON-only and an XML `Accept` answered 404.
* The database listing decodes: `type` is lowercase and `resources` is absent
  unless asked for.
* Node keys are `Long`; `Int` could not represent them.
* `NodeType` knows the fused `OBJECT_NAMED_*` kinds a current server emits.
  Enum decoding accepts only the documented wire spellings.
* `logout` sends the body the server accepts — a `principal` envelope whose
  tokens are named `access-token` and `refresh-token` — instead of the token
  object `openapi.yaml` documents, which the server answers with a 400. A
  token with no refresh token is not revocable and is now dropped locally
  rather than sent.
* `JsonStore` escapes values interpolated into JSONiq string literals, so a
  record containing a single quote no longer terminates the literal early;
  `deleteFieldsByKey` and the subtree-history helper were also syntactically
  broken.
* JSONiq literals preserve ampersands and entity-like text, historical match
  queries respect revision selectors, and subtree history compares values even
  when node hashes are disabled.
* Record pages request type metadata to preserve empty objects and arrays.
* Integration tests always contact the live server rather than reusing cached
  results. Release tags transfer staging uploads to the Central Portal; manual
  dispatch only builds artifacts, including the POM and signatures.

### Changed

* `Database.getInfo()` is `Database.listResources()`: `GET /{database}`
  answers `{"resources":[…]}`, not a database-info object.
* The artifact is a library: the `Hello World` entry point and the application
  and shadow plugins are gone, logback is no longer a compile dependency, and
  the public API is explicit (`explicitApi()`).
