# AGENTS.md — shm-interop

## What this is

Personal interoperability between a Galaxy Watch and a non-Samsung Android phone, on devices the
owner owns: patches to the official Samsung Health Monitor (SHM) APKs plus our own code (ECG adapter
on top of Health Tracking, alarm bridge over direct RFCOMM). See `README.md` and `docs/`.

## Repository rules

- **English only** for everything that is not user-facing: docs, code comments, commit messages,
  build/log/error messages, test names, script usage text. User-facing app strings (UI resources,
  notification texts) are the only exception.
- **No vendor code and no APKs in the repo.** Official APKs go in `apks/` (git-ignored, described
  by `apks/inputs.json`, from which `apks/SHA256SUMS` is generated); the Health Tracking client
  (`watch-mod/src/shminterop/hsdk`) is our own clean-room code written from
  `docs/health-tracking-protocol.md`; never copy vendor SDK classes into the repo. Never commit
  smali/dex/jar/aar/apk files or decompiled trees.
- **No hard-coded package prefix.** Our code uses the placeholder `shminterop`; builds rewrite it to
  `PKG_PREFIX` (`scripts/lib/stage_prefix.py`, `scripts/lib/config.py`). New code must use the
  placeholder, never a real prefix.
- Configuration only through `config.env` / environment variables. No machine-specific absolute
  paths.
- Build data and temporary files go in `WORK_DIR` (default `~/.cache/shm-interop`), never in `/tmp`,
  `/dev/shm` or the repo. apktool needs a lot of RAM: the scripts serialize it with a lock.
- Never commit keystores, keys or tokens. Keys live outside the repo in `OPENSHM_KEYS_DIR`
  (default `~/.local/share/openshm/keys`, see `config.env`); `keys/` stays ignored.
- Patches: each one is a pattern anchored to the official APK, written as DATA in
  `catalogue/catalogue.json` (the engine, `superpatcher/engine.py` + `patterns.py`, interprets named
  ops; the catalogue never contains code) and the order lives in its `profiles`. Adding a patch =
  catalogue pattern + profile entry + note in `docs/patches.md`, then `scripts/catalogue.py check`
  (and `sign`). If an anchor stops matching with a new APK version, the engine must fail, not
  continue silently.
- Wording: interoperability vocabulary (*vendor override*, *regional check disabled*, *BAL
  exemption*), not offensive-security vocabulary.
- Devices: never factory reset. Destructive commands (e.g. `pm clear` on GMS) only on the owner's
  explicit decision.
- Out of scope (dropped on purpose): the PC relay/gateway and the Galaxy Wearable proxy. Do not
  reintroduce them without the owner asking.

## Device-free tests

```bash
shm-bridge/watch/test/run-tests.sh
shm-bridge/phone/test/run-tests.sh
watch-mod/test/run-tests.sh
phone-mod/test/run-tests.sh
python3 -m unittest discover -s scripts -p 'test_*.py'
python3 -m unittest discover -s superpatcher -p 'test_*.py'
node --test push/test/*.test.mjs
```

## Landing page (`site/`, `push/`)

`site/` is a static, dependency-free PWA published by `.github/workflows/pages.yml`; it is outside the
paths that publish a patcher release. Its text is user-facing. The workflow publishes the latest release
next to the page as `release.json`, again after each patcher release, and writes it into `index.html`
(`scripts/prerender_release.mjs`) so the first paint already names the version; `api.github.com` is only the
fallback, because it allows 60 requests an hour per address. The page loads nothing else from third
parties. `push/` holds the notification server and sender; setup and
design are in `push/README.md`. Keep the page's wording on key backup and validation in line with the
README.

## Patcher app (`patcher-app/`)

Gradle multi-module build (`:engine` pure JVM, `:adb` Android library, `:app` Compose app). The
launcher `patcher-app/gradlew` is a jar-free shell script (the repo carries no jars); run it with a
JDK 17 (`JAVA_HOME=<jdk17> patcher-app/gradlew :engine:test`). Every shipped library needs a row
in `patcher-app/THIRD_PARTY.md` before it is added. `:engine:test` also compiles the engine against the
API 31 `android.jar` (the app's minSdk), so a JDK method that Android 12 lacks fails the build: install the SDK
package `platforms;android-31`. The app's own code lives in `io.openshm.patcher`;
code injected into vendor APKs still uses the `shminterop` placeholder.
Three packages, one source tree (see `docs/architecture.md`, "Patcher app builds"):
- default: `io.openshm.patcher`, update asset prefix `openshm-patcher`, no accessibility service. The
  recommended build; the guided setup reads public settings (`device/SetupProbe.kt`) and Tic gives in-app tips.
- `-PnoGuide` (or `PATCHER_NO_GUIDE=1`): `io.openshm.patcher.noguide`, prefix `openshm-patcher-noguide`, the
  same app as the default, kept so existing installs of the former build without the guide keep updating.
- `-Pguide` (or `PATCHER_GUIDE=1`): `io.openshm.patcher.guide`, prefix `openshm-patcher-guide`, opt-in, the
  only build with Tic's accessibility service (`BuildConfig.GUIDE_AVAILABLE` is true only here). It
  compiles `app/src/guide` (service, overlay, strings, manifest), `src/testGuide` and `src/guideDebug`;
  the others compile `src/guideOff`, which binds the no-op `NoGuide`. Main code reaches the guide only
  through `GuideHost` (`device/guide/GuideHost.kt`); never reference guide-only classes from `src/main`,
  and never declare an accessibility service outside `src/guide`. Guide strings live in
  `src/guide/res` and need all locales too (`TranslationsTest` covers them). The service is never
  enabled by the app: it explains it, opens Android's accessibility settings, and stays inert unless the
  app started a guided hand-off.
`-Pguide` and `-PnoGuide` together fail the build. Run guide-only tests with
`patcher-app/gradlew -Pguide :app:testDebugUnitTest`. The release workflow publishes the three APKs under
one `versionName` and tag.

Local builds install beside the production app and never replace its data:
- `:app:assembleDebug` builds `io.openshm.patcher.debug` (and `.guide.debug` / `.noguide.debug` with
  `-Pguide` / `-PnoGuide`), signed with the local patcher key.
- `:app:assembleRelease -Popenshm.remoteReleaseAcceptance=true` (or `PATCHER_REMOTE_ACCEPTANCE=1`)
  builds `io.openshm.patcher.remoteacceptance` with a `-acceptance` version name, signed with the
  debug signing key. Outputs land under `patcher-app/app/build/outputs/apk/`.
To render a screen without an emulator (Compose Driver, dev-only, needs a JDK 21+): `JAVA_HOME=<jdk21+> patcher-app/tools/compose-driver/compose-driver.sh start WelcomeDriver`, then `tree` (semantics) and `shot <name>`, then `stop`; see `patcher-app/tools/compose-driver/README.md`.

## CI and supply chain

- `.github/workflows/ci.yml` runs on pull requests and on pushes to every branch except `main`, with a
  read-only token and no secrets: the device-free suites above, `scripts/catalogue.py check` and
  `verify`, `:engine:test :adb:testDebugUnitTest :app:testDebugUnitTest`, `:app:assembleDebug` for the three
  variants (plus `:app:testDebugUnitTest` of the guide build), and the manifest inventory check. `patcher-release.yml` runs the same Gradle tests (both unit-test runs)
  before it builds a release.
- Workflow rules: `permissions: contents: read` at workflow level and write access only in the job
  that needs it (the release `publish` job, which runs no build code); `persist-credentials: false` on
  every checkout; every action pinned to a full commit SHA with a `# vX.Y.Z` comment (resolve a tag
  with `gh api repos/<owner>/<repo>/git/ref/tags/<tag>`, and dereference annotated tags). The release
  APKs are built with `--no-build-cache`, and the signing certificate is enforced fail-closed (repo
  variable `PATCHER_CERT_SHA256`, defaulting to the LibreStatic certificate in the workflow).
- Manifest inventory: `scripts/apk_manifest_inventory.py` lists requested/declared permissions
  (with `maxSdkVersion`) and exported components with their guarding permissions, and compares them
  with `patcher-app/manifest-baseline/{regular,noguide,guide,bridge-phone,bridge-watch}.txt`. A change that
  adds a permission or exports a component must update the baseline in the same commit. The baselines
  pin the accessibility service: none in `regular` and `noguide`, exactly Tic's in `guide`
  (`scripts/test_apk_manifest_inventory.py`). Regenerate the app baselines from the release manifest (not
  the debug APK, which carries debug-only preview activities), once per variant because the variants
  share the output path:
  ```bash
  patcher-app/gradlew :app:processReleaseManifestForPackage        # then again with -PnoGuide -> noguide.txt, -Pguide -> guide.txt
  M=patcher-app/app/build/intermediates/packaged_manifests/release/processReleaseManifestForPackage/AndroidManifest.xml
  python3 scripts/apk_manifest_inventory.py dump "$M" > patcher-app/manifest-baseline/regular.txt
  O=patcher-app/app/build/intermediates/ownCode/owncode/apps
  python3 scripts/apk_manifest_inventory.py dump "$O/shm-bridge-phone.apk" > patcher-app/manifest-baseline/bridge-phone.txt
  python3 scripts/apk_manifest_inventory.py dump "$O/shm-bridge-watch.apk" > patcher-app/manifest-baseline/bridge-watch.txt
  ```
- `patcher-app/gradlew` refuses to run without a well-formed `distributionSha256Sum`;
  `scripts/fetch_deps.sh` always rejects a download whose SHA-256 does not match.
- Gradle dependency verification (`patcher-app/gradle/verification-metadata.xml`, SHA-256): every
  dependency change (new library, version bump, AGP/Kotlin update) regenerates it and the diff is
  reviewed with the change, together with the `THIRD_PARTY.md` row. Regenerate over the CI and release
  task sets so AGP's lazily resolved configurations (aapt2, lint, R8) are covered; each run updates the
  same file:
  ```bash
  cd patcher-app
  ./gradlew --write-verification-metadata sha256 :engine:test :adb:testDebugUnitTest :app:testDebugUnitTest \
    :app:assembleDebug :app:assembleRelease :app:processReleaseManifestForPackage :app:lintVitalRelease
  ./gradlew --write-verification-metadata sha256 -PnoGuide :app:assembleDebug :app:assembleRelease
  ./gradlew --write-verification-metadata sha256 -Pguide :app:assembleDebug :app:assembleRelease :app:testDebugUnitTest
  ./gradlew --write-verification-metadata sha256 :adb:assembleDebugAndroidTest
  ./gradlew --write-verification-metadata sha256 -Popenshm.composeDriver help   # dev-only render harness
  ```
  Then add `<trusted-artifacts>` entries for `.*-javadoc[.]jar` and `.*-sources[.]jar` so IDE syncs
  keep working, and check that a normal build passes with the file in place.
- Residual risks, accepted for now: release signing still happens inside Gradle (AGP `signingConfig`),
  so every Gradle plugin and library loaded by the release build runs while the key is on the runner
  (tests run before the key is restored, and the key is deleted right after the last build); moving
  signing to a separate `apksigner` step is the next step if that changes. No build provenance
  attestation (`actions/attest-build-provenance`) and no Dependabot: both are optional GitHub
  services the project chose not to add; pinned SHAs are updated by hand. The `publish` job checks
  the APKs against the `SHA256SUMS` that travels in the same artifact and does not re-check the
  signing certificate (the `build` job does, fail-closed); the artifact never leaves the run, so this
  only matters if the workflow itself is changed.

## Versioning (for `patcher-app/`)

- Every uploaded build has a `versionName` that no earlier upload used. This applies to every Play track (internal, closed, open, production) and to GitHub releases. Two builds from different releases are never allowed the same name, not even a rebuild, a hotfix or a re-upload after a rejected or broken build. The three APKs of one release (default, `-PnoGuide` and `-Pguide`) share that release's name. A new `versionCode` alone is not enough. Before uploading, check the release list for the name. If the name is already taken, bump the version again.
- Every push to `main` that touches `patcher-app/`, `watch-mod/`, `shm-bridge/` or `catalogue/` publishes a GitHub release (`.github/workflows/patcher-release.yml`), so pushing such a commit is an upload. The workflow fails before building when the `versionName` was already released.
- Bump `versionName` in `app/build.gradle.kts` in its own commit whenever you commit a change that affects the app (its code, resources or bundled data, including the directories above), right after that change, even when no upload is planned yet. Also bump it before an upload if the current name was already uploaded. Patch (`x.y.Z`) for fixes and small, self-contained changes (including a single small feature), minor (`x.Y.0`) for medium changes (several features, a reworked screen or flow), major (`X.0.0`) for a large overhaul; keep the pre-release suffix (e.g. `-beta`). The `versionCode` must also be higher than the last uploaded one.

## Known issues (`README.md`)

The README has a `## Known issues` section, between "How to check that it works" and "How it
works". It lists real bugs reported on GitHub (`gh issue list --repo LibreStatic/LibreWrist`).

- **Only real bugs.** Leave out questions, usage help and expected behaviour, even when they were
  filed as issues. For example, #1 ("the bridge has no launcher icon") is by design, so it is not
  listed. The `bug` / `confirmed` labels help, but read the thread to decide.
- An issue still being investigated can be listed when the owner labelled it `bug` and the thread
  describes a plausible defect. Mark it `:mag:`.
- One top-level bullet per issue, ordered by issue number. The bullet is only the status emoji, a
  bold one-line summary of what the user sees, and the link
  (`[#N](https://github.com/LibreStatic/LibreWrist/issues/N)`). No prose on that line.
- Details go in nested bullets, one or two sentences each, with a bold label:
  - `**Cause:**` in plain words.
  - `**Status:**` what is confirmed, and what is in progress or still needs a log.
  - `**Fixed in:**` the version that contains the fix and what to rebuild (phone app, watch app,
    or both). Use the latest version that has the full fix. Mention an earlier version only when
    users must avoid it (for example a build that fails).
  - `**Workaround:**` only when there is one.
  - `**Note:**` expected behaviour that users mistake for the bug (keep it to one bullet).
- When one issue covers several separate problems, give each problem its own nested bullet that
  starts with its own status emoji and a bold summary sentence, then the cause, fix and status in
  the same bullet. The top-level emoji is then the least advanced status among them
  (`:mag:` < `:construction:` < `:hourglass_flowing_sand:`). Drop a sub-problem once a user
  confirms its fix, and drop the whole entry when none are left.
- Do not keep the history of the fix (every intermediate version, measurements, dead ends). The
  issue thread has it. Rewrite the entry instead of appending sentences to it.
- The short paragraph under the legend tells users how to export a device log. Keep it in sync
  with the patcher's log viewer.
- Status emojis. Keep the legend line under the intro in sync with them:
  - `:mag:` means the bug is reported and under investigation (cause unknown, usually waiting for
    a device log).
  - `:construction:` means the cause is known and the fix is in progress.
  - `:hourglass_flowing_sand:` means the fix is released and waiting for user confirmation. Here,
    "confirmation" means a user saw the fix working on their device. It never means confirming that
    the bug exists. Word the entry that way: the bug is confirmed, the fix shipped in X, and an
    affected user still needs to report that it works.
- Remove an entry once the issue is closed or a user confirms the fix works.
- **On every request to push**, check the open issues (and any closed since the last update) with
  `gh issue view N --comments` before pushing. Add new real bugs, update statuses and versions, and
  drop resolved entries. Commit README changes in their own commit. If nothing changed, say so
  briefly.

## README table of contents

`README.md` has a `## Contents` list after the intro (right before the first `##` section). It
links every `##` and `###` heading by its GitHub anchor (lowercase, punctuation removed except `-`,
spaces turned into `-`; `### 1. Welcome` becomes `#1-welcome`). `###` entries are indented under
their `##`. `####` headings are not listed.

- Every `##` section after the first one has `[↑ Back to contents](#contents)` on its own line right
  above its heading, and the file ends with the same link.
- When you add, rename, move or remove a `##` or `###` heading, update the list and the back links
  in the same commit. Check that every link in the list matches a heading.
