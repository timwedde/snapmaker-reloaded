# AGENTS.md

- Commit as you go.
- For each user-visible change, add a short bullet to `## Unreleased` in `CHANGELOG.md` in the same commit. Group notes under `### Added`, `### Changed` or `### Fixed`. Skip internal work unless it affects users.
- Do not use the README.md file as a development log. It should contain only a brief overview of the app and how to run it, as well as explain its most important features.
- Keep tests minimal. Only add tests for important, complex logic that may drift over time, keep the total number of tests low. Never add tests for trivial things.
- Keep code concise, readable and modular, clean up duplication and inefficiencies in systems you touch when you come across them.
- Keep any databasse intact. We should never lose data when making schema changes. You are free to add non-destructive migrations without asking the user first.

## Artisan development

- Start with [feature coverage and open device checks](touchscreen/docs/ACCEPTANCE_AND_STATUS.md) and the [touchscreen documentation index](touchscreen/README.md). Historical stock class names record provenance. Use this checkout's controller sources, protocol notes, tests and simulator for development.
- Run `scc` at the repository root for the A400 workspace count, including tests and shared Marlin code. The [.sccignore](.sccignore) rules exclude unrelated platforms, bundled dependencies, build output and artwork. Use `scc --no-scc-ignore` to include the wider import. Both commands honor Git ignore rules.

## Cutting a release

For the first official release, use the prepared `v1.0.0` tag name, Android version code `62` and controller `V3.0.0`. Keep these values when cutting that release. For subsequent releases, default to the next patch version unless the user specifies another version.

1. Check the working tree, fetch tags from `origin` and choose an unused version. Never move a published tag.
2. For subsequent releases, set `versionName` in `touchscreen/app/build.gradle.kts` without the leading `v`, increment `versionCode` and refresh version references in the touchscreen docs. Keep the controller version in `controller/Marlin/src/inc/Version.h` independent unless releasing a new controller revision.
3. Consolidate the unreleased notes. Rename their heading to `## <version> — YYYY-MM-DD` using the release date and add a fresh `## Unreleased` above it.
4. Preview the release body with `awk -v version=1.1.0 -f packaging/release-notes.awk CHANGELOG.md`, substituting the chosen version. Follow the [controller build instructions](BUILDING.md) and run `./gradlew --no-parallel verifyRelease` from `touchscreen/` for the APK. Keep the full `verifyDebug` suite for development. Review notices and test installation and rollback on idle hardware before tagging. Pushing a version tag publishes the release automatically.
5. Commit the release files, then create an annotated tag on that commit. For example, set `tag=v1.1.0` and run `git tag -a "$tag" -m "Snapmaker Reloaded $tag" HEAD`.
6. Push the release commit and its tag together with `git push --atomic origin HEAD "refs/tags/$tag"` from the intended release branch. Only a pushed `vMAJOR.MINOR.PATCH` tag starts [Build release](.github/workflows/release.yml). Keep ordinary pushes and pull requests build-free.

Stop after a successful push unless the user asks for monitoring. When verifying a published release, download all six files and run `packaging/verify-release.sh <directory> "$tag"`. The machine APK is platform-signed and the controller bundle has no touchscreen payload. Never modify signed assets in place or commit private keys. The [signing guide](BUILDING.md#signing-and-verification) covers the release key and verification process.
