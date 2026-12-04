# Review verification evidence

This review fixes the selected literal, pagination, history, revision, revert,
release, caching, test-oracle, enum and token findings. The earlier verification
plan's counts and mutation scores describe an earlier tree and do not establish
results for these fixes. Requirement traceability is documentation only; the
source-scanning checker has been removed.

The focused check compiled the integration scenarios and ran only the changed
contract scenarios and their immediate caller tests. All 51 selected tests
passed (zero failures, errors or skips). `actionlint .github/workflows/release.yml`
also passed. An initial run exposed a strict standalone mapper in the revised
logout test; that test now authenticates through the actual client interface. The outer pipeline
owns full test, lint, CI and publication phases.

Live-server regressions cover ampersands across literal consumers, empty
containers across pages, integer/timestamp historical matches and changed versus
unchanged subtrees under NONE, ROLLING and POSTORDER. They have not been run in
this review. Revert's request/response contract is covered by fixture tests;
a compatible image and live verification for that endpoint remain outstanding.

No release, staging upload, Portal transfer, published-artifact smoke test or
new mutation run has been performed. Publication and authenticated CI work
remain open. The release workflow changes still need a configured dry run and
an eventual tag-push staging handoff to establish external-service behavior.

Focused command (2026-12-04):

```bash
./gradlew --no-daemon compileIntegrationTestKotlin test \
  --tests '*WireContractTest$Auth' \
  --tests '*WireContractTest$TypeMapping' \
  --tests '*WireContractTest$Store' \
  --tests '*WireContractTest$StoreOperations' \
  --tests '*WireContractTest$ResourceEndpoints.recordPage*' \
  --tests '*WireContractTest$ResourceEndpoints.metadataUnwrap*' \
  --tests '*WireContractTest$Versioning.revert*' \
  --tests '*WireContractTest$Plumbing.planStages' \
  --tests '*WireContractTest$Plumbing.databaseTypeFromWire'
```

The local JUnit XML and HTML reports are under `build/test-results/test` and
`build/reports/tests/test`. No complete repository test or lint suite ran in
this review phase.

## Follow-up review: replay and Gradle execution

The existing integration-test policy already disables up-to-date and build-cache
reuse. The source-scanning checker remains removed, and the requirement table
is still documentation only. PIT remains a non-blocking optional target.

Revert now marks its JSON body one-shot. The regression exercises both direct
and Resource callers, with and without expectedHead, and verifies that the
same transport can replay an ordinary body on an eligible retry route. It also
checks 408/503 responses and 307/308 redirects. JDK selection is now explicit
through `-PtestJavaVersion`; CI supplies the matrix value and checks the actual
JVM independently, while class-file major version 65 proves Java 21 output.

Focused verification for this follow-up runs those scenarios on JDK 21 and 25.
A temporary probe substitutes only the integration task's test classes, keeping
its actual execution and caching policy. It requests a local HTTP endpoint,
then observes changed live state at the same URL on a second invocation, and
runs again after deleting outputs with the build cache enabled. This verifies
task behavior without claiming a run against SirixDB. Results are recorded
under `build/review-verification`; live SirixDB and publication work above remain
pending.

Follow-up result (2026-12-04): all six selected tests passed on each of JDK 21
and 25, with zero failures, errors or skips. This includes the successful revert
path, validation/error path, ambiguous lost response, retry/redirect responses,
actual runtime and Java 21 class-file target.

The integration task probe made exactly three HTTP requests across three
invocations with the same URL: 200 passed, changed live state (503) failed as
expected, then 200 passed after deleting outputs with `--build-cache` enabled.
The final invocation executed the probe rather than restoring the previous
result. This confirms fresh task execution; it does not establish server API
compatibility. The unchanged R6 and R10 source fixes were retained.

`actionlint -shellcheck= .github/workflows/build.yml` passed workflow structure
and expressions. Default actionlint additionally reported existing ShellCheck
SC2016 informational findings in the unchanged drift-watch prose; the focused
check excluded that unrelated shell scan. The outer lint gate remains the
authoritative check.

Reproduction harness and logs are under `build/review-verification/check.py`,
`jdk-21.log`, `jdk-25.log`, `integration-first.log`,
`integration-live-state-changed.log`, `integration-outputs-deleted.log` and
`result.json` in that directory. The harness changes only the integration task's
probe classpath/test selection, leaving its cache and up-to-date policy intact.
No release, full repository suite, live SirixDB run or timed benchmark ran in
this follow-up.

## Follow-up review: shared mutation transport

R17 exposed the same replay defect in update and query POST bodies. The
existing one-shot wrapper now lives at the shared execution boundary rather
than only in revert. This also covers authentication, logout, resource creation
and multipart uploads without parsing query text or adding retry state.
Bodyless GET/HEAD paths retain their existing transport behavior.

The lost-response scenarios count simulated commits after the fixture receives
the complete request, then close the connection before response headers. A
replayable control body still uses the available alternate route. The regression
expects one commit and an ambiguous transport failure for JSON/XML updates,
direct and Sirix query calls, every store mutation (including both upsert modes),
authentication, logout and creation bodies. Existing successful request tests
check the same callers' wire bytes, headers and return values. Revert's
previous replay tests and the original requirement mapping remain intact;
KC-TRN-01 records the shared invariant. PIT remains unchanged.

The focused check for this round selects these transport regressions and the
ordinary caller tests in WireContractTest, without running the complete suite.
Live-server evidence, publication and benchmarks remain outside this check.

R17 result (2026-12-04): all 62 selected contract tests passed, with
0 failures, 0 errors and 0 skips. The four transport regression
methods exercise 28 caller/input combinations, each observing exactly one
simulated commit after losing the response. The existing replayable control
still observed two transmissions, while protected revert remained one-shot.
The focused success-path tests also passed for every body representation.

```bash
./gradlew --no-daemon test \
  --tests '*WireContractTest$MutationTransport' \
  --tests '*WireContractTest$Auth' \
  --tests '*WireContractTest$Server' \
  --tests '*WireContractTest$DatabaseEndpoints' \
  --tests '*WireContractTest$ResourceEndpoints.create*' \
  --tests '*WireContractTest$ResourceEndpoints.update*' \
  --tests '*WireContractTest$ResourceEndpoints.xmlAcceptsReplaceMode' \
  --tests '*WireContractTest$StoreOperations' \
  --tests '*WireContractTest$Store' \
  --tests '*WireContractTest$Versioning.revert*'
```

JUnit evidence is under `build/test-results/test` and the HTML report under
`build/reports/tests/test`. No full test/lint suite, live SirixDB run, release
publication or timed benchmark ran in this round.

## Follow-up review: stored records, diff updates and revision ranges

R18 is fixed at JsonStore's record-decoding boundary: only findMany removes the
stored-result revision wrapper, once. Generic query results and history helpers
retain their shapes. The old plain-record fixtures have been replaced with the
upstream serializer's revision wrappers, including record fields whose names
look like transport metadata.

R19 makes the update type optional, matching the serializer's independent name
and scalar-value changes. The regression decodes name-only, value-only and
combined operations through both Resource and SyncClient.

R20 determines single versus multiple revision results from resolved bounds.
Numeric bounds require no extra queries; timestamp bounds are resolved through
`sdb:revision($$)` in the requested server context, then fetched as a pinned
numeric range. The regression includes equal numeric bounds, equal/distinct
timestamps selecting one revision, mixed selectors, multi-revision ranges,
scalar/null/array/object documents and a document containing a compatible sirix
field. Invalid selectors/ranges are rejected. The generic read path is retained.

Independent serializer and context-resolution sources are linked next to the
requirements in CONTRACT.md. The new live-server single-range scenario and the
existing findMany live expectation remain pending the outer integration phase.
The focused check compiles those integration scenarios and runs the changed
contract scenarios and their immediate caller tests. It does not publish a
release, run a timed benchmark, or run the full repository test/lint suites.

R18–R20 result (2026-12-04): all 23 selected contract tests passed,
with 0 failures, 0 errors and 0 skips. Integration-test Kotlin
compilation also passed. This includes the corrected stored-result fixtures,
one-level record unwrapping with generic results preserved, partial diff
updates, numeric/timestamp/mixed revision ranges and envelope-like user data.

```bash
./gradlew --no-daemon compileIntegrationTestKotlin test \
  --tests '*WireContractTest$Versioning.diff*' \
  --tests '*WireContractTest$ResourceEndpoints.*Revision*' \
  --tests '*WireContractTest$ResourceEndpoints.readTimestampRange' \
  --tests '*WireContractTest$StoreOperations.recordQueriesDecode' \
  --tests '*WireContractTest$StoreOperations.storedQueryRecordsUnwrapOnce' \
  --tests '*WireContractTest$StoreOperations.revisionQueriesDecode' \
  --tests '*WireContractTest$Store.findManyUsesRevisionContext' \
  --tests '*WireContractTest$Store.historyHelpersDecode' \
  --tests '*WireContractTest$Server.queryResult*' \
  --tests '*WireContractTest$TypeMapping.diffValueTypes' \
  --tests '*WireContractTest$Plumbing.emptyBodyWhereOneIsRequired'
```

JUnit evidence is under `build/test-results/test` and the HTML report under
`build/reports/tests/test`. The live SirixDB scenarios have been compiled but
not executed in this round; publication remains outstanding.

## Follow-up review: resource query GET replay

R21 extends replay prevention to the shared readResource boundary whenever
ReadOptions.query is present. The GET method, URL parameters, credentials and
raw response behavior are retained. The per-call network guard prevents a
second query transmission after lost responses, retry responses, redirects or
authentication challenges; refusal is an IOException. It does not parse query
text, rewrite responses, or reuse guard state across explicit invocations.
The supplied client's other settings are retained by its builder. Non-query
reads continue using that original client.

The regression checks JSON/XML Resource.query and direct ReadOptions.query,
read-only/empty query text, store query/history helpers and timestamp-coordinate
queries. It counts server executions after a lost response. Separate cases
exercise 408/503, 301/302/303/307/308 and a configured 401 authenticator, observing
one request each. Ordinary-read controls require two requests and a successful
result for recovery, retry and redirect cases. Two explicit query invocations
must both succeed. Existing request-body/revert replay checks are retained.

The focused check for this round selects these transport regressions and the
ordinary resource-query/read caller scenarios. The requirement table retains
its earlier entries and adds these named regressions. PIT and publication
configuration remain unchanged; no release or timed benchmark is performed.

R21 result (2026-12-04): all 26 selected contract tests passed,
with 0 failures, 0 errors and 0 skips. Eleven query-GET lost-response
caller/input combinations each produced one server execution. Sixteen
retry/redirect/authentication follow-up combinations each produced one request.
The four ordinary-read controls each recovered with two requests and a
successful result, and both explicit query invocations succeeded. Existing
request-body and revert replay tests also passed.

```bash
./gradlew --no-daemon test \
  --tests '*WireContractTest$MutationTransport' \
  --tests '*WireContractTest$Versioning.revert*' \
  --tests '*WireContractTest$ResourceEndpoints.read*' \
  --tests '*WireContractTest$ResourceEndpoints.resourceScopedQuery' \
  --tests '*WireContractTest$ResourceEndpoints.timestampRangesResolveToSingleRevision' \
  --tests '*WireContractTest$ResourceEndpoints.resolvedMultiRevisionRanges' \
  --tests '*WireContractTest$Store.findManyUsesRevisionContext' \
  --tests '*WireContractTest$Store.historyHelpersDecode' \
  --tests '*WireContractTest$StoreOperations.recordQueriesDecode' \
  --tests '*WireContractTest$StoreOperations.revisionQueriesDecode' \
  --tests '*WireContractTest$Server.queryBodyWithOptionalFields'
```

JUnit evidence is under `build/test-results/test` and the HTML report under
`build/reports/tests/test`. No full test/lint suite, live-server run, release
publication or timed benchmark ran in this round.
