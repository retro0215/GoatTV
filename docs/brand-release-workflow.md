# Four-brand release workflow (BP3)

GoatTV, AllAccess, 5Star Ultra and Supreme TV ship as one release: same commit, same version, all four published together. This page describes the CI and release changes made for FOUR-BRAND-FEATURE-PARITY phase BP3 (13 Dec 2026), what each check enforces, and how to roll them back.

Background: FOUR-BRAND-PARITY-AUDIT (13 Dec 2026), findings PARITY-RC-4 and PARITY-RC-6, fixes F3 and F4.

## Summary of changes

| File | Change |
|---|---|
| `.github/workflows/brand-checks.yml` (new) | Reusable workflow. Unit tests and lint for **all four brands**, one parallel matrix leg per brand, plus the release-configuration self-test. |
| `.github/workflows/android.yml` | `check` job now calls `brand-checks.yml`. Tag builds check the four-brand tag set, run the release gate and check the build-info asset. Signed RCs run the release gate too. **Tag builds no longer publish GitHub Releases.** Permissions reduced from `contents: write` to `contents: read`. |
| `.github/workflows/release-four-brands.yml` (new) | The only workflow that publishes releases. It builds, verifies and publishes all four brands from one commit, or publishes none. |
| `.github/workflows/release-notes.yml` | Comment only. |
| `.github/brand-release.json` (new) | Release identity per brand: package, tag prefix, asset prefix, release name and production certificate pin. |
| `.github/scripts/brand_release.py` (new) | Checks: `selftest`, `verify-set`, `verify-brand`, `check-tags`, `plan`, `post-release`. Standard library only. |
| `app/build.gradle.kts` | Every variant packages `assets/owntv-build-info.json`: commit, brand, applicationId, versionName, versionCode, buildType and whether the release gate was on. A release-gated build fails unless the commit is a full SHA. |

`.github/scripts/verify-rc-apk.sh` is unchanged and still runs. `brand_release.py selftest` fails if the pins in that script and in `brand-release.json` ever differ.

## Before and after

### Unit tests and lint

- **Before:** on push, PR and tag events the `check` job tested and linted `goat` only. The `BRAND` fallback did this. Only a manual dispatch checked another brand, so 5Star, AllAccess and Supreme production builds shipped without their own CI test or lint run.
- **After:** `testStandard<Brand>DebugUnitTest` and `lintStandard<Brand>Debug` run for all four brands on every event: push, PR, tag, manual run and the release workflow. Each brand is its own matrix leg with `fail-fast: false`, so one brand's failure still reports the other three. The legs run in parallel, so wall-clock time stays close to the old single job. Runner minutes are about 4×. Reports are uploaded as `check-reports-<brand>`.

### Tag builds (`v*`, `allaccess-v*`, `5star-v*`, `supreme-v*`)

- **Before:** each tag built one brand and published its GitHub Release on its own. Nothing checked that the four tags pointed to one commit: 4.6.2 used 23d5dd01 for GoatTV and 49e561a5 for the others. If one brand failed, the other three were already public.
- **After:** a tag build is a **verification build**. It:
  1. fails unless all four tags of that version exist and point to the tagged commit (`check-tags --require-present`);
  2. builds with `-Powntv.releaseGate=true`;
  3. runs `verify-rc-apk.sh` plus `verify-brand`, which checks the build-info asset (this commit, buildType `release`, release gate on);
  4. uploads the artifact.

  It publishes nothing. If you push tags by hand, push all four at once (`git push --atomic origin v4.6.4 allaccess-v4.6.4 5star-v4.6.4 supreme-v4.6.4`). Otherwise the builds for the first tags fail the tag-set check.

### Publishing

- **Before:** four independent tag pushes made four independent releases. GitHub's `releases/latest` was whichever brand published last.
- **After:** `release-four-brands.yml` (manual dispatch) is the only publisher:

| Job | Enforces |
|---|---|
| `preflight` | `version_name` is X.Y.Z and `version_code` = X·10000+Y·100+Z. `commit` is a full SHA **equal to the head of the branch the run is started on**. `publish=true` requires `confirm` = `publish <version>`. `brand-release.json` agrees with the build script and the RC script. All four `CHANGELOG_APP.md` sections exist (`## v…`, `## allaccess-v…`, `## 5star-v…`, `## supreme-v…`). The four tags are either all absent or all on this commit (a partial or split set fails). The version is newer than every brand's published release (fails closed if a brand has none). |
| `checks` | Four-brand unit tests and lint (`brand-checks.yml`). |
| `build` (×4) | Production signing secrets for the brand: all four values or fail, never a debug fallback. `assembleStandard<B>Release` and `assembleX86_64<B>Release` with **`-Powntv.releaseGate=true`** and `OWNTV_RELEASE_GATE=true`. `OWNTV_BUILD_COMMIT` = the release commit. Assets are named exactly as before (`<Prefix>.apk`, `<Prefix>-v<ver>.apk`, `<Prefix>-x86_64-v<ver>.apk`). Then `verify-rc-apk.sh` and `verify-brand`. `fail-fast: true`. |
| `verify-set` | `verify-set --mode release` on all 12 APKs (see the checks below). Writes `SHA256SUMS.txt` and the four release notes, and uploads everything as one artifact, `release-set-<version>`. |
| `publish` | Runs only with `publish=true`, and behind the **`four-brand-release` environment**. It re-checks the tag set, then creates the missing tags on the commit and four **draft** releases; drafts are invisible to the updater. If any draft fails, the drafts made by this run are deleted. Once all four drafts exist, it publishes AllAccess, 5Star and Supreme with `--latest=false`, then the brand that `releases/latest` pointed at before the run with `--latest` (GoatTV if none), so the one generic `releases/latest/download/<Prefix>.apk` link that already works keeps working. After post-release verification passes, it moves the four **permanent download links** (pre-release pointer releases `goattv-latest`, `allaccess-latest`, `5star-latest`, `supreme-latest`, assets `<Prefix>.apk` and `<Prefix>-x86_64.apk`) to the new APKs and checks each by SHA-256. Pointer tags never match an updater prefix and pre-releases are ignored by the updater and by `releases/latest`. Then it runs **post-release verification**: it downloads the published assets and re-verifies them. If that fails, all four releases are turned back into drafts and the job fails. |

With `publish=false` (the default) the workflow is a **four-brand signed release candidate**: artifacts only, with no tag and no release.

### Release candidates (`android.yml` manual dispatch with version inputs)

These are unchanged, except that they now build with the release gate on and also run `verify-brand` (the build-info commit).

## What each check enforces

`brand_release.py verify-set --mode release` (and `verify-brand` for one brand):

| Requirement | Check |
|---|---|
| Package identity | `aapt2 dump badging` package equals the brand's `package` in `brand-release.json`, which `selftest` ties to the flavor's `applicationId`. |
| Signing identity | `apksigner verify` succeeds. There is exactly one signer, no `CN=Android Debug` certificate, and the signer's SHA-256 equals the brand pin (GoatTV fd5f1a7c…6528, AllAccess f91dae12…c392, 5Star de6dfdda…832a, Supreme 9c1fda1c…76a2). |
| Version consistency | Every APK has exactly the expected versionName/versionCode, and the set has a single (versionName, versionCode). |
| Shared source commit | `assets/owntv-build-info.json` commit equals `--commit`, and the set has a single commit. The build-info brand, applicationId and version must match the manifest. In release mode buildType must be `release` and `releaseGate` true. |
| Complete set | All four brands present. A missing brand fails. |

Other checks:
- `check-tags`: the four tags `v`, `allaccess-v`, `5star-v` and `supreme-v` + X.Y.Z are all absent (allowed before publishing) or all present on one commit, which must equal `--commit` when given. Anything else fails.
- `selftest`: config shape, pins identical to `verify-rc-apk.sh`, and `applicationId`, `RELEASE_TAG_PREFIX`, `UPDATE_APK_PREFIX` and `REPO_PATH` identical to `app/build.gradle.kts`. It also checks that the build-info generator exists.
- Release gate (`app/build.gradle.kts`, BP2): it refuses any `experimental` feature, any `exception` with `releaseBlocking: true`, and any past `reviewBy`. **Today the four Sports exceptions are `releaseBlocking`, so every gated build (tags, RCs, release-four-brands) fails until the Sports project resolves them.** That is intended: it enforces the release hold.

**Debug mode** (`--mode debug`) is for local testing. It skips the pins and accepts the Android Debug certificate and the `.tutorialtest` package suffix. It still checks package, set completeness, version and commit consistency. A debug-mode pass never qualifies an APK for release.

## Post-release verification (manual use)

```
python .github/scripts/brand_release.py post-release --tags v4.6.4,allaccess-v4.6.4,5star-v4.6.4,supreme-v4.6.4 --dry-run
python .github/scripts/brand_release.py post-release --tags v4.6.4,allaccess-v4.6.4,5star-v4.6.4,supreme-v4.6.4 --expected-commit <sha>
python .github/scripts/brand_release.py post-release --tags v4.6.3,... --from-dir <dir with <tag>/<asset>> --legacy-no-build-info
```

- Tags are explicit, one per brand, all with the same version. It never uses `releases/latest`.
- Online mode reads `GH_TOKEN`/`GITHUB_TOKEN` if set (needed for a private repository). It checks:
  - each release is published (not draft or prerelease);
  - the tag commits;
  - that the three assets exist;
  - the published `digest` of each asset;
  - that `<Prefix>.apk` and `<Prefix>-v<ver>.apk` are byte-identical;
  - the full release-mode set checks.
- `--legacy-no-build-info` accepts releases built before BP3 (4.6.3 and older). Their commit is then checked through the tags only.
- Build-tools come from `--build-tools`, `$BT`, `$ANDROID_HOME` or `local.properties`.

## Repository setup still needed (not done here)

- Create the environment **`four-brand-release`** with the owner as required reviewer (Settings → Environments). Without protection rules, the `publish` job runs as soon as `verify-set` passes, though the `publish=true` input and the `confirm` phrase are still required.
- The workflows use the existing secrets: the four keystores with passwords and aliases, the four google-services JSONs, SUPABASE_*, PUSHWOOSH_*, and OWNTV_EDGE_KEY. OWNTV_EDGE_KEY is reported missing; the app falls back as before.
- If "immutable releases" is ever enabled on the repository, the post-release re-draft fallback stops working. Remove that fallback first.

## Rollback

All changes are in the files listed above. Nothing in the app's runtime code changed.

- **Everything:** `git revert <BP3 commit>`.
- **Restore per-tag publishing only:** copy back from `android.yml` at 5a0218e1:
  - the steps from `Extract release notes from CHANGELOG_APP.md` to `Publish Supreme TV GitHub Release`;
  - `permissions: contents: write`.

  Optionally delete the "Four-brand tag set check" step. Do not run both publishing paths at once.
- **Restore goat-only checks:** replace the `check:` job in `android.yml` with the old inline job from 5a0218e1.
- **Build-info asset:** remove the `GenerateBuildInfo` class, `buildCommit`, and the `onVariants` block that registers `generateBuildInfo<Variant>` in `app/build.gradle.kts`. Then drop the build-info checks: use `--allow-missing-build-info`, or remove the `verify-brand` lines from the workflows.
- **Release gate in CI:** remove `$GATE` from the Build APK step of `android.yml`, and `-Powntv.releaseGate=true` / `OWNTV_RELEASE_GATE` from `release-four-brands.yml`.

## Encrypted artifacts (public repository)

Any signed-in GitHub user can download a public repository's run artifacts, so no production-signed APK is ever
uploaded unencrypted.

- **Secret:** `RELEASE_ARTIFACT_PASSPHRASE` (repository secret, at least 32 random characters). Missing or short
  fails `preflight` before any build. Keep a copy in a password manager: it is needed to open an artifact locally.
- **Sealing:** `.github/scripts/artifact_crypt.sh seal <dir> <file.tar.gpg>` tars the directory with a SHA-256
  manifest and encrypts it (OpenPGP, AES-256, integrity protected; gpg refuses a modified file). The passphrase goes
  to gpg on a file descriptor in a throw-away GNUPGHOME with no passphrase cache; it never appears in argv or logs.
  Every seal is opened again before upload.
- **Where:** each `build` leg uploads `release-<brand>.tar.gpg`; `verify-set` decrypts, verifies the four-brand set,
  and uploads `release-set-<version>.tar.gpg`; `publish` decrypts that. `android.yml` manual and tag builds upload
  `<APK name>.tar.gpg`. Test and lint reports and the post-release JSON report contain no APK and stay plain.
- **Checks on open:** decryption must succeed and every file's SHA-256 must match the manifest; otherwise the job
  fails.
- **Self-test:** `preflight` runs `artifact_crypt.sh selftest` on every run (round trip; a tampered file and a wrong
  passphrase must be refused). `crypto_check_only=true` runs only preflight and that self-test.
- **Local open:** Git Bash with `RELEASE_ARTIFACT_PASSPHRASE` set in the shell (never in a file in the repo):
  `bash .github/scripts/artifact_crypt.sh open release-set-X.Y.Z.tar.gpg <dir>`.
