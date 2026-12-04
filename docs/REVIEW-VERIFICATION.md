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
