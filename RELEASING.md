# Releasing

The artifact is `io.sirix:sirix-kotlin-client`, published to Maven Central from
the `release` workflow when a `v*` tag is pushed. Nothing is published by hand.

## Once, before the first release

Four repository secrets:

| Secret | What it is |
|---|---|
| `CENTRAL_USERNAME` | Central Portal user token name |
| `CENTRAL_PASSWORD` | Central Portal user token password |
| `SIGNING_KEY` | ASCII-armoured PGP private key (`gpg --armor --export-secret-keys <id>`) |
| `SIGNING_PASSWORD` | its passphrase |

The signing key's public half must be on a keyserver Central checks, and the
`io.sirix` namespace must be verified in the Central Portal.

Then prove the pipeline without publishing: run the `release` workflow by hand
with `publish` left false. It builds, signs and uploads the artifacts to the
run's own artifact store, so you can inspect the jar, the sources jar, the
javadoc jar, the POM and the `.asc` signatures before anything leaves the
repository.

## Each release

1. Decide the version. The REST API this client speaks is recorded in
   `docs/CONTRACT.md`; a change the server made that forces a client change is
   a reason to raise the minor or major version, not to patch quietly.
2. Move the `Unreleased` section of `CHANGELOG.md` under the new version with
   today's date, and write the entries in terms of what a caller has to change.
3. Check that `docs/CONTRACT.md`'s pinned server digest and
   `.github/workflows/build.yml`'s `SIRIX_IMAGE` still name the server the
   release was verified against, and that the `drift-watch` job on the last
   build was green. A red drift watch means the server has moved: re-measure
   first, because releasing against a stale contract is how this client spent
   four years broken.
4. Tag and push the tag:

   ```bash
   git tag -a v1.0.0 -m 'sirix-kotlin-client 1.0.0'
   git push origin v1.0.0
   ```

5. The workflow verifies, signs and publishes. A non-snapshot version goes to
   the Central Portal's staging area and still has to be released there.
6. Smoke-test what was actually published, from a clean directory, against a
   real server — not the build output:

   ```bash
   mkdir /tmp/smoke && cd /tmp/smoke
   cat > build.gradle.kts <<'EOF'
   plugins { kotlin("jvm") version "2.5.0"; application }
   repositories { mavenCentral() }
   dependencies { implementation("io.sirix:sirix-kotlin-client:1.0.0") }
   application { mainClass = "SmokeKt" }
   EOF
   mkdir -p src/main/kotlin
   cat > src/main/kotlin/Smoke.kt <<'EOF'
   import io.sirix.ktsirix.Sirix
   fun main() {
       val sirix = Sirix.connectAnonymously("http://localhost:9443")
       println(sirix.health())
       println(sirix.getInfo())
   }
   EOF
   docker run -d --name smoke -e SIRIX_AUTH_MODE=none -p 9443:9443 sirixdb/sirix:latest
   gradle run
   ```

7. Create the GitHub release from the tag, with the changelog section as its
   body.

## Snapshots

`version` ending in `-SNAPSHOT` publishes to the Central snapshot repository
instead; the `build.gradle` publishing block switches the URL on the suffix, so
no extra configuration is needed.
