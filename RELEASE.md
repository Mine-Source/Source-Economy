# Release procedure

## Versioning

Source Economy uses Semantic Versioning: MAJOR.MINOR.PATCH.

- MAJOR: incompatible configuration, data, or public API changes.
- MINOR: backward-compatible features.
- PATCH: backward-compatible fixes and security/stability corrections.

The Maven revision in pom.xml is the source of truth. The Git tag must match exactly as v<revision>. For example, revision 1.0.0 requires tag v1.0.0.

## Before tagging

1. Merge only reviewed, approved changes into main.
2. Confirm all required CI jobs are green: Paper and Spigot API profiles, reproducible JAR comparison, Paper/Purpur/Spigot runtime staging, integrations, and crash-recovery staging.
3. Confirm the changelog and compatibility matrix match the tested release.
4. Confirm no known critical/high-severity defects remain open.
5. Confirm Maven revision, plugin version, README version, and changelog version agree.

## Publish

Only tag a reviewed commit that is already reachable from `main`. The release workflow independently enforces that ancestry check, verifies the exact `v<revision>` tag, waits for the complete build/platform matrix, and publishes only from the validated tag commit.

Push an annotated tag matching the Maven revision:

    git tag -a v1.0.0 -m "Source Economy v1.0.0"
    git push origin v1.0.0

The Build & Release workflow rebuilds and validates the artifact. It publishes the JAR only if the build job succeeds and the tag matches the Maven revision. Do not upload a manually built JAR as the official release artifact.

## After publication

- Confirm the GitHub Release contains exactly Source Economy-1.0.0.jar.
- Verify the release download and SHA-256 digest.
- Keep the matching source tag, changelog, and CI artifact.
- Do not retag or replace a published release; issue a new PATCH version for corrections.
