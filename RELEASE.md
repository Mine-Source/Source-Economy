# Release procedure

## Versioning

Source Economy uses Semantic Versioning: MAJOR.MINOR.PATCH.

- MAJOR: incompatible configuration, data, or public API changes.
- MINOR: backward-compatible features.
- PATCH: backward-compatible fixes and security/stability corrections.

The Maven revision in pom.xml is the source of truth. The Git tag must match exactly as v<revision>. For example, revision 1.0.1 requires tag v1.0.1.

## Before tagging

1. Merge only reviewed, approved changes into main.
2. Confirm all required CI jobs are green: Paper and Spigot API profiles, reproducible JAR comparison, Paper/Purpur/Spigot runtime staging, integrations, and crash-recovery staging.
3. Confirm the changelog and compatibility matrix match the tested release.
4. Confirm no known critical/high-severity defects remain open.
5. Confirm Maven revision, plugin version, README version, and changelog version agree.

## Publish

For the normal release path, merge the audited release PR with a title beginning `[release]`. The Build & Release workflow runs on the resulting `main` commit. Only after compilation, database integration, Paper/Purpur/Spigot staging and the six-way platform matrix succeed does `.github/workflows/publish-release.yml` download that exact workflow run's artifact, verify its SHA-256, create the matching `v<revision>` tag and publish the GitHub Release.

Manual annotated tags are still supported for emergency releases. Push only a reviewed commit already reachable from `main`:

    VERSION="$(grep -o '<revision>[^<]*</revision>' pom.xml | head -n 1 | sed 's/<[^>]*>//g')"
    git tag -a "v$VERSION" -m "Source Economy v$VERSION"
    git push origin "v$VERSION"

The tag-triggered Build & Release workflow independently enforces main ancestry, exact version matching, full CI success and checksum verification. Do not upload a manually built JAR as the official release artifact.

## After publication

- Confirm the GitHub Release contains exactly `SourceEconomy-<revision>.jar` and its `.sha256` checksum.
- Verify the release download and SHA-256 digest from the published asset.
- Keep the matching source tag, changelog, and CI artifact.
- The release publisher runs the audited branch-cleanup allowlist only after successful publication; it preserves tags/releases and skips branches with open PRs.
- Do not retag or replace a published release; issue a new PATCH version for corrections.
