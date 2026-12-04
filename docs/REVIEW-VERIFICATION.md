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
