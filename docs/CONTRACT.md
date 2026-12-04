# SirixDB Kotlin client — wire contract

This is the specification this client is built and tested against. Requirements
have stable IDs, and tests name those IDs in their display names. The mapping
below is maintained as documentation; it is not an automated coverage guarantee.

**Oracle.** `bundles/sirix-rest-api/src/main/resources/openapi.yaml` in the
[`sirixdb/sirix`](https://github.com/sirixdb/sirix) repository, the route table
in `io.sirix.rest.SirixVerticle` and the handlers under `io.sirix.rest.crud`.
Where the two disagree, the handlers win and the divergence is recorded below as
a server-side follow-up rather than copied into the client.

The original contract was measured against `sirixdb/sirix:latest` in
`auth.mode=none`, with authentication also checked against Keycloak. Revert is
specified by the [current upstream OpenAPI contract](https://github.com/sirixdb/sirix/blob/4bd039a7efa4e8ae5b22c83843afae1cced4a6ed/bundles/sirix-rest-api/src/main/resources/openapi.yaml),
not by the older pinned image. Its live-server verification remains pending.
The regression scenarios added during review have not yet been re-measured
against either authentication mode; see [review verification evidence](REVIEW-VERIFICATION.md).

---

## 1. Transport and authentication

| ID | Requirement |
|---|---|
| **KC-TRN-01** | Every request body is one-shot. Once transmission begins, OkHttp must not replay it after a lost response, retry response or redirect. This covers JSON/XML updates, query POSTs (including every store mutation), token and logout bodies, creation bodies and multipart uploads. Resource GET requests carrying a query also execute at most once: a per-invocation network guard rejects any second transmission attempt with an IOException, including retry/redirect/authentication follow-ups. Query text is not classified for retry safety, including empty or read-only text. Ordinary resource reads without a query retain their supplied transport behavior. After an ambiguous failure, inspect server state before explicitly retrying. |
| **KC-AUTH-01** | `POST /token` sends a JSON body with exactly `username` and `password`. `grant_type` is not part of `TokenRequest` and is not sent. |
| **KC-AUTH-02** | The token response is Keycloak's, so its fields are **snake_case**: `access_token`, `token_type`, `expires_in`, `refresh_token`, `refresh_expires_in`, `scope`. The client retains `access_token`, `expires_in` and `refresh_token`; unrelated response fields are ignored. |
| **KC-AUTH-03** | Only `access_token` is always present, so every other field is optional. Measured: `auth.mode=none` answers `access_token`, `token_type`, `sub`, `preferred_username` — no `expires_in`, no `refresh_token`; Keycloak answers `access_token`, `token_type`, `expires_in`, `refresh_token`, `refresh_expires_in`, `scope`, `session_state`, `not-before-policy` — no `sub`, no `preferred_username`. Neither mode is a subset of the other, so a required field in either place makes the client unusable in the other. A token without `expires_in` is treated as non-expiring; one without `refresh_token` is renewed by re-authenticating. |
| **KC-AUTH-04** | Token renewal posts `{"refresh_token": "<token>"}` to `POST /token`. |
| **KC-AUTH-05** | Every data request carries `Authorization: Bearer <access_token>`. |
| **KC-AUTH-06** | A server in `auth.mode=none` needs no credentials: an anonymous client sends **no** `Authorization` header and never calls `/token`. |
| **KC-AUTH-07** | A cached, unexpired token is reused without a network call; an expired one is refreshed once. |
| **KC-AUTH-08** | `POST /logout` sends `{"principal": {…}}` — a Vert.x `User` envelope — whose object carries the tokens under the hyphenated names `access-token` and `refresh-token`. Posting the token object itself, as `openapi.yaml` instructs, answers `400 "Invalid logout payload."`, and omitting the refresh token answers `500 "Cannot revoke null token"` (divergence S11). A token with no refresh token is therefore not revocable, and the client ends such a session locally without a request. |

## 2. Server-level endpoints

| ID | Requirement |
|---|---|
| **KC-SRV-01** | `GET /` returns `{"databases":[{"name":…,"type":…}]}`; `type` is the **lowercase** string `json` or `xml`, not a media type. |
| **KC-SRV-02** | `resources` is present only with `withResources=true`; the field is therefore optional on the client type. |
| **KC-SRV-03** | `POST /` executes a query. The body is `{"query":…}` plus optional `startResultSeqIndex`, `endResultSeqIndex`, `commitMessage`, `commitTimestamp`, `plan`, `planStage`. Absent fields are omitted, never sent as `null`. |
| **KC-SRV-04** | A read query answers `{"rest":[…]}`; with `plan=true` the envelope is `{"results":{"rest":[…]},"plan":{…}}`. |
| **KC-SRV-05** | `DELETE /` removes every database (204). |
| **KC-SRV-06** | `GET /health`, `GET /metrics` and `GET /openapi.yaml` are unauthenticated and must be callable without a token. |

## 3. Database-level endpoints

| ID | Requirement |
|---|---|
| **KC-DB-01** | `PUT /{database}` creates a database. The `Content-Type` (`application/json` or `application/xml`) selects the type, the body is ignored and must still be a valid empty body, and the response is **201**. |
| **KC-DB-02** | `GET /{database}` returns `{"resources":["…"]}` — a resource-name list, **not** a database-info object. |
| **KC-DB-03** | `DELETE /{database}` returns 204. |
| **KC-DB-04** | `POST /{database}` with `multipart/form-data` bulk-creates resources, one per part, each named after its part filename (extension included). `hashType` and `useDeweyIDs` apply to all parts. |

## 4. Resource-level endpoints

Every resource URL is `/{database}/{resource}` — the database segment is part of
the path for reads, writes, deletes and `HEAD` alike.

| ID | Requirement |
|---|---|
| **KC-RES-01** | `PUT /{database}/{resource}` stores the body as revision 1. Optional parameters: `hashType` (`NONE`\|`ROLLING`\|`POSTORDER`), `useDeweyIDs`, `commitMessage`, `commitTimestamp`. The server default is `NONE`; the client sends `hashType` only when asked to. |
| **KC-RES-02** | `HEAD /{database}/{resource}` returns the target node's hash in `ETag`. `Accept` selects the JSON or XML pipeline and is required. |
| **KC-RES-03** | The `ETag` is a **decimal** `Long` and may be negative. On a resource stored with `hashType=NONE` the header is empty or absent; either is reported as "no hash", distinct from "not found" (404). |
| **KC-RES-04** | Read parameters, JSON unless noted: `nodeId` (int64), `maxLevel` (int64), `maxChildren` (int64), `numberOfNodes` (int64), `prettyPrint`, `withMetaData`, `nextTopLevelNodes` (int32), `startNodeKey` (int64), and the revision selectors `revision`, `revision-timestamp`, `start-revision`+`end-revision`, `start-revision-timestamp`+`end-revision-timestamp`. |
| **KC-RES-05** | The pagination cursor parameter is **`startNodeKey`**. `lastTopLevelNodeKey` is never sent: the server rejects it with `400 "Query parameter 'lastTopLevelNodeKey' is no longer supported; use 'startNodeKey' instead."` |
| **KC-RES-06** | The client sends the canonical `withMetaData` values `true`, `nodeKey` or `nodeKeyAndChildCount`. The handler matches the two partial-mode values case-sensitively and otherwise falls back to full metadata, so the former `True` value was harmless. Parameter names are case-insensitive, so the former `withMetadata` spelling was harmless too. |
| **KC-RES-07** | `POST /{database}/{resource}` updates. `insert` is **required** for JSON (`400 "Insertion mode must be given."` otherwise) and is one of `asFirstChild`, `asLeftSibling`, `asRightSibling`. JSON has **no** `replace` mode (`400 "No enum constant …JsonInsertionMode.REPLACE"`); XML adds `replace` and defaults to it. |
| **KC-RES-08** | Optimistic concurrency uses the **`If-Match`** request header (a request `ETag` header is the legacy form). It is required when the resource stores hashes and the target is not the document root. |
| **KC-RES-09** | `DELETE /{database}/{resource}` removes the resource, or the `nodeId` subtree, under the same `If-Match` precondition. |
| **KC-RES-10** | Selecting more than one revision wraps the body as `{"sirix":[{"revisionNumber":…,"revision":…}]}`. `revisionTimestamp` is **not** emitted inside that envelope, so it is optional on the client type. A range resolving to one revision returns the bare document. `readRevisions` resolves timestamp bounds through the server context, pins the resulting integer range, and wraps single-revision data with its resolved number; document field names never determine the response shape. |
| **KC-RES-11** | A paginated read returns a bare array for the first page (`startNodeKey` absent or `0`) and `{"value":[…]}` once `startNodeKey` is greater than 0. Both shapes decode to a list of records. `readRecordPage` requests full metadata so `values()` preserves empty objects and arrays. |
| **KC-RES-12** | `GET /{database}/{resource}?query=…` runs a resource-scoped query with `startResultSeqIndex`/`endResultSeqIndex`. Such queries can commit updates; both Resource.query and direct ReadOptions.query calls use the same replay prevention without changing the GET method or selectors. |

## 5. Versioning endpoints

`history`, `diff` and `pathSummary` are registered with
`produces("application/json")` only. Requesting them with
`Accept: application/xml` matches no route and yields **404** — including for an
XML database.

| ID | Requirement |
|---|---|
| **KC-HIS-01** | `GET /{database}/{resource}/history` is always requested with `Accept: application/json`, whatever the database type. |
| **KC-HIS-02** | History items are `{"revision":int,"revisionTimestamp":"<ISO-8601 instant>","author":string,"commitMessage":string}`, newest first. The field is `revision`, not `revisionNumber`. |
| **KC-HIS-03** | History pagination is either `revisions=N` or `startRevision`+`endRevision` (both required together) — camelCase, unlike the hyphenated read-path revision parameters. |
| **KC-DIF-01** | `GET /{database}/{resource}/diff` requires `first-revision` and `second-revision`, both **integers**, with `1 ≤ first < second`. `end-revision`, `first-revision-timestamp` and `end-revision-timestamp` are not diff parameters; sending them yields `400 "First and second revision must be specified."` |
| **KC-DIF-02** | Optional diff parameters: `startNodeKey` (int64), `maxDepth` (int64), `include-data` (boolean). |
| **KC-DIF-03** | The diff envelope is `{"database","resource","old-revision","new-revision","diffs":[…]}`; each entry holds exactly one of `insert`, `delete`, `update`, `replace`. An `update` can carry `name` alone, `type` and `value` alone, or both name and value changes; `type` is optional for a rename. |
| **KC-REV-01** | `POST /{database}/{resource}/revert` appends a whole-resource restoration for JSON or XML. Its JSON body requires positive `targetRevision`, with optional positive `expectedHead` and `message`. It returns 201 with `revision` and `previousHead`; stale heads return 409 and pruned targets 410. Replay prevention follows KC-TRN-01. |
| **KC-PS-01** | `GET /{database}/{resource}/pathSummary` takes an optional `revision` and returns `{"pathSummary":[{"nodeKey","path","references","level"}]}`. |

## 6. Errors

| ID | Requirement |
|---|---|
| **KC-ERR-01** | HTTP error responses normally contain `{"statusCode":<int>,"message":"<reason>"}` with `Content-Type: application/json`; some have empty or non-JSON bodies. For operations that raise HTTP errors, the exception carries the status, optional server message and raw body. Existence checks return `false` for unsuccessful HTTP responses. Transport failures propagate as `IOException` without an HTTP status. |
| **KC-ERR-02** | 400/401/403/404 map to distinguishable exception types so callers can branch without string matching. |
| **KC-ERR-03** | A 404 body is sometimes empty rather than the error envelope (`GET /{unknown-database}`), so decoding the envelope must be optional. |

Server versions may return the whole document for an invalid `nodeId`, or 500
for a missing node or precondition. The client preserves the received status
and body rather than synthesizing a 404 from a successful read. A successful
response therefore does not by itself prove that the requested node exists.

## 7. Types

| ID | Requirement |
|---|---|
| **KC-TYP-01** | Node keys are `int64` on the wire and `Long` in the client. |
| **KC-TYP-02** | A current server emits the node kinds `OBJECT`, `ARRAY`, the **fused** object members `OBJECT_NAMED_{OBJECT,ARRAY,STRING,NUMBER,BOOLEAN,NULL}`, and the values `STRING_VALUE`, `NUMBER_VALUE`, `BOOLEAN_VALUE`, `NULL_VALUE`. `openapi.yaml` also lists the legacy `OBJECT_KEY` and `OBJECT_*_VALUE` kinds, so the client models both sets, and rejects unknown kinds and case variants. |
| **KC-TYP-03** | `metadata.hash` is a **16-character hex** string while the `ETag` header is the **same number in decimal**; they are not interchangeable as `If-Match` values. The hex form is unsigned, so it does not always fit a signed `Long` parse (`fb116d9324ebd299`), and the decimal `ETag` can be negative. The client exposes the conversion rather than letting callers guess. Zero-hash metadata omits `hash` and `descendantCount`; these fields remain optional even in full-metadata mode. |
| **KC-TYP-05** | In `withMetaData` output a fused member whose value is an object or array carries a **bare array** of child nodes as its `value` — there is no inner wrapper node for the container. An empty fused object member uses `value:[{}]`; the bare object is a marker, not a child metadata node. `children()` excludes it and `toDocument()` preserves the empty object even without type metadata. |
| **KC-TYP-04** | `diff` operation types are `jsonFragment`, `boolean`, `string`, `null`, `number`; `insertPosition` is `asFirstChild` or `asRightSibling`. |

## 8. JSONiq store helpers

`JsonStore` builds JSONiq by interpolation, so literals need escaping.

| ID | Requirement |
|---|---|
| **KC-STO-01** | Database names, resource names and JSON payloads interpolated into a JSONiq string literal are escaped by replacing `&` with `&amp;` before doubling `'`, preserving entity-like text and preventing a single quote from terminating the literal. |
| **KC-STO-02** | `deleteFieldsByKey` and `deleteFields` iterate the field list they declare; neither references an undeclared variable. |
| **KC-STO-03** | Each store operation uses the endpoint its effect requires: existence is `HEAD /{db}/{res}`, creation `PUT /{db}/{res}`, the store's history `GET /{db}/{res}/history`, a key lookup a `nodeId` read, a match query a `query` read, and every insert, update or delete an updating query on `POST /`. Mutation helpers return the raw response, including an empty body or `{"rest":[]}`. Record lookups return an empty list for no body or an empty `rest` array. |
| **KC-STO-04** | `findMany` searches the selected revision, including timestamp selectors, using the resource context plus the configured root path. Stored matches arrive inside revision-result wrappers; `findMany` removes exactly one wrapper to return each record. Generic query APIs preserve their original results. |
| **KC-STO-05** | Both subtree-history helpers include the first state and subsequent value changes, excluding unchanged states even when `hashType=NONE` yields zero hashes. |

Resource query GETs use automatic commits in the server's
[query handler](https://github.com/sirixdb/sirix/blob/4bd039a7efa4e8ae5b22c83843afae1cced4a6ed/bundles/sirix-rest-api/src/main/kotlin/io/sirix/rest/crud/AbstractGetHandler.kt#L130).
OkHttp's [retry and follow-up interceptor](https://github.com/lysine-dev/okhttp/blob/parent-5.5.1/okhttp/src/commonJvmAndroid/kotlin/okhttp3/internal/http/RetryAndFollowUpInterceptor.kt)
can repeat bodyless requests, including response-driven retries independent of
the connection-retry option. The SDK's resource-query network guard therefore
applies before any second query transmission, rather than relying on that option
or rewriting server responses.

The stored-result wrapper follows [JsonDBSerializer](https://github.com/sirixdb/sirix/blob/4bd039a7efa4e8ae5b22c83843afae1cced4a6ed/bundles/sirix-query/src/main/java/io/sirix/query/JsonDBSerializer.java#L140).
Computed query values remain unwrapped by the serializer. The conditional name
and value fields follow [JsonDiffSerializer](https://github.com/sirixdb/sirix/blob/4bd039a7efa4e8ae5b22c83843afae1cced4a6ed/bundles/sirix-core/src/main/java/io/sirix/diff/JsonDiffSerializer.java#L246).
The single/multiple response distinction follows [JsonSerializer](https://github.com/sirixdb/sirix/blob/4bd039a7efa4e8ae5b22c83843afae1cced4a6ed/bundles/sirix-core/src/main/java/io/sirix/service/json/serialize/JsonSerializer.java#L750).
Timestamp coordinates come from the server's selected query context via
`sdb:revision($$)`, as implemented by [AbstractGetHandler](https://github.com/sirixdb/sirix/blob/4bd039a7efa4e8ae5b22c83843afae1cced4a6ed/bundles/sirix-rest-api/src/main/kotlin/io/sirix/rest/crud/AbstractGetHandler.kt#L71)
and [GetRevision](https://github.com/sirixdb/sirix/blob/4bd039a7efa4e8ae5b22c83843afae1cced4a6ed/bundles/sirix-query/src/main/java/io/sirix/query/function/sdb/trx/GetRevision.java#L36).
This avoids duplicating the server's timestamp-selection algorithm. The typed
range helper may make up to two coordinate queries before fetching the pinned
range; raw read and generic query methods keep their existing wire behavior.

## Requirement to test

These names identify executable scenarios; the table does not establish that
those scenarios ran or exhaust every edge case.

| Requirement | Contract test | Integration test |
| --- | --- | --- |
| KC-TRN-01 | resourceUpdatesDoNotReplay, queryPostsDoNotReplay, resourceQueryGetsDoNotReplay, queryGetHelpersDoNotReplay, resourceQueryGetFollowUpsDoNotReplay, storeMutationsDoNotReplay, siblingBodiesDoNotReplay | — |
| KC-AUTH-01 | tokenRequestBody, hostNormalisation, emptyHostMessage | authenticatedSession |
| KC-AUTH-02 | tokenResponseIsSnakeCase | authenticatedSession |
| KC-AUTH-03 | tokenResponseWithoutKeycloakFields, tokenWithoutExpiryIsNotRenewed, expiredTokenWithoutRefreshTokenReauthenticates | authenticatedSession |
| KC-AUTH-04 | expiredTokenIsRefreshed | — |
| KC-AUTH-05 | bearerHeader | authenticatedSession |
| KC-AUTH-06 | anonymousSessionSendsNoCredentials, anonymousManager, logoutWithoutASession, anonymousOperationsSendNoHeader | — |
| KC-AUTH-07 | tokenIsCached, renewalLeewayBoundary | — |
| KC-AUTH-08 | logoutSendsPrincipalEnvelope, logoutWithoutRefreshTokenSendsNothing, logoutPayloadFields | authenticatedSession |
| KC-SRV-01 | databaseListingType, databaseListingXmlType, databaseTypeMapping, databaseTypeFromWire, enumSpellingsAreExact | databaseListing |
| KC-SRV-02 | databaseListingWithoutResources | databaseListing |
| KC-SRV-03 | queryBodyOmitsAbsentFields, queryBodyWithOptionalFields | queries |
| KC-SRV-04 | queryResultEnvelope, queryResultWithPlan, planStages | queries, queryPlan |
| KC-SRV-05 | deleteAll | emptyListingDecodes |
| KC-SRV-06 | observabilityEndpoints | observability |
| KC-DB-01 | createDatabase, createXmlDatabase | — |
| KC-DB-02 | listResources, jsonStoreNeedsJsonDatabase | resourceListing |
| KC-DB-03 | deleteDatabase | — |
| KC-DB-04 | bulkCreate, bulkCreateNeedsParts | bulkCreate |
| KC-RES-01 | createResource, createResourceWithOptions, writesReturnTheServerBody | — |
| KC-RES-02 | headPathIncludesDatabase, headOfXmlResource, resourceExists, resourceDoesNotExist, headCoordinates | existence |
| KC-RES-03 | negativeEtag, quotedEtag, absentEtag, emptyEtag, missingResourceOnHead | nodeHashes |
| KC-RES-04 | readParameters, readWithoutParameters, readSingleRevision, readRevisionRange, readTimestampRange, noParametersMeansNoQueryString, ordinaryReadsRetainTransportBehavior | plainRead |
| KC-RES-05 | paginationCursorIsStartNodeKey | paginationAdvances, legacyCursorNameIsRejected |
| KC-RES-06 | metadataParameter | metadataModes |
| KC-RES-07 | updatePathAndPrecondition, insertionModes, jsonHasNoReplaceMode, xmlAcceptsReplaceMode, updateCommitMetadata, updateWithoutPrecondition, clientLevelOptionalHeaders | updateWithPrecondition, commitMetadata |
| KC-RES-08 | updateFetchesHash, updateWithoutHash | updateWithPrecondition, staleprecondition |
| KC-RES-09 | deleteSubtree, deleteResource, deleteCoordinates, clientLevelOptionalHeaders | deletes |
| KC-RES-10 | multiRevisionEnvelope, singleRevisionRanges, timestampRangesResolveToSingleRevision, resolvedMultiRevisionRanges, invalidRevisionRanges, historyHelpersDecode | multiRevisionRead, singleRevisionRanges, storeHistoryHelpers |
| KC-RES-11 | paginatedShapes, recordPageCursor, recordPageValues, recordPageEdges, recordPageContainers | paginationAdvances, pagingVisitsEveryRecordOnce, pagingPreservesContainers |
| KC-RES-12 | resourceScopedQuery, nestedRoot, resourceQueryGuardIsPerInvocation | — |
| KC-HIS-01 | historyAcceptHeader | xmlHistory |
| KC-HIS-02 | historyItemFields | history |
| KC-HIS-03 | historyPagination, historyRangeNeedsBothBounds | history |
| KC-DIF-01 | diffRevisionParameters, diffRevisionConstraint | diff |
| KC-DIF-02 | diffOptionalParameters | diff |
| KC-DIF-03 | diffEnvelope, diffOperationKinds, diffPartialUpdates | diff |
| KC-REV-01 | revertResource, revertFailures, revertDoesNotReplayAfterLostResponse, revertDoesNotReplayFollowUps | Pending compatible server image |
| KC-PS-01 | pathSummary, pathSummaryWithoutRevision | pathSummary |
| KC-ERR-01 | errorEnvelope, undecodableBody, errorWithoutAMessage | invalidQuery |
| KC-ERR-02 | statusTypes | unknownNodeKey |
| KC-ERR-03 | emptyNotFoundBody, nonJsonErrorBody, emptyBodyWhereOneIsRequired, observabilityWithoutABody | — |
| KC-TYP-01 | nodeKeysAreLongs | — |
| KC-TYP-02 | nodeKinds, enumSpellingsAreExact | fusedMemberKinds |
| KC-TYP-03 | hashEncodings, invalidHash | hashEncodingsAgree |
| KC-TYP-04 | diffOperationKinds, diffValueTypes, enumSpellingsAreExact | — |
| KC-TYP-05 | metadataUnwraps, metadataUnwrapsEachContainerKind, metadataUnwrapsWithoutTypes, metadataTree, scalarHasNoChildren | — |
| KC-STO-01 | fieldListIsEscaped, quotesAreEscaped, namesAreEscaped, literalEscaping, ampersandsAreEscaped, insertGoesThroughQueryEndpoint, subtreeRevisionQueryIsComplete | quoteRoundTrip, quotedNames, ampersandRoundTrip |
| KC-STO-02 | deleteFieldsUsesDeclaredVariable, deleteFieldsByQueryUsesDeclaredVariable | deleteFields |
| KC-STO-03 | storeOperationsReturnTheServerBody, storeDoesNotExist, endpoints, updatingQueries, upsertSelectsItsOwnFunction, recordQueriesDecode, revisionQueriesDecode | deleteMatchingRecords |
| KC-STO-04 | findManyUsesRevisionContext, storedQueryRecordsUnwrapOnce, recordQueriesDecode | findManyAtRevision |
| KC-STO-05 | — | subtreeHistoryWithAndWithoutHashes |

---

## Known server-side divergences (not fixed here)

Measured against the image pinned by `SIRIX_IMAGE` in
[the build workflow](../.github/workflows/build.yml), pulled 2026-12-04 as
`sirixdb/sirix:latest`. These are reported upstream, not worked
around in the client, because a workaround would outlive the defect.

| # | Observation |
|---|---|
| S1 | `POST /{db}/{res}` on a hash-storing resource **without** `If-Match` answers `500 {"message":"Internal server error"}`. A *stale* `If-Match` correctly answers 400. The missing-header branch throws `IllegalStateException`, which the router's failure handler does not map. |
| S2 | `insert=replace` on a JSON resource answers `400 "No enum constant io.sirix.rest.crud.json.JsonInsertionMode.REPLACE"` — the right status with an internal class name in the message. |
| S3 | `GET /{db}/{unknown-resource}` answers `500 {"message":"Internal server error"}`; `openapi.yaml` documents 404 (`HEAD` on the same path does answer 404). |
| S4 | `GET /{unknown-database}` answers 404 with an **empty** body instead of the documented error envelope. |
| S5 | An updating query answers `{"rest":[]}`; `openapi.yaml` says updating queries return an empty body. |
| S6 | `diff` entries carry a `path` field that `openapi.yaml`'s `DiffOperation` does not declare. |
| S7 | `PUT /{db}/{res}` answers **201**; `openapi.yaml` documents 200. |
| S8 | `openapi.yaml` advertises `info.version: 1.0.0-alpha22` while the served build is past beta7 (upstream `X2`). |
| S9 | `openapi.yaml`'s `NodeMetadata.type` still lists the legacy `OBJECT_KEY`/`OBJECT_*_VALUE` kinds alongside the fused `OBJECT_NAMED_*` ones, without saying which a current server emits. |
| S10 | `POST /token` with a wrong password answers `500 {"message":"Internal server error"}`; `openapi.yaml` documents 401. Measured against the Keycloak-backed stack. A client cannot tell a bad credential from a broken server, so it cannot sensibly decide whether to retry. |
| S11 | `POST /logout` does not accept the body `openapi.yaml` documents. The description says to post "the JSON object previously returned by `POST /token`"; the handler runs it through Vert.x's `UserConverter.decode`, so it must be `{"principal":{…}}`, and `OAuth2Auth.revoke` then reads `access-token` and `refresh-token` — hyphenated, not the snake_case names the token actually has. Measured: the documented body answers 400, `{"principal":<token>}` answers `500 "Cannot revoke null token"`, and `{"principal":{"access-token":…,"refresh-token":…}}` answers 200. A client cannot derive the working shape from the specification. |
