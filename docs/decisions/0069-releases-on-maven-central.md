---
title: "69. Releases on Maven Central"
weight: 69
---

# 69. Releases on Maven Central

Date: 2026-12-20

## Status

Accepted

## Context

ADR 0053 published releases to GitHub Packages and left Maven Central for later. Reading from
GitHub Packages needs a GitHub token even for public packages, so every user has to configure
credentials before they can add a dependency. Maven Central needs no setup, but it only accepts
PGP-signed artifacts with complete POMs, sources and Javadoc jars, from a verified namespace
(`org.bikesched`, verified through a DNS record on `bikesched.org`), uploaded through the Central
Portal publisher API (OSSRH was shut down in 2025). A version published there is permanent.

Considered for the upload: Gradle's `signing` plugin together with the Vanniktech
`gradle-maven-publish-plugin`, and JReleaser's Maven Central deployer. Considered for the switch:
replacing GitHub Packages, or keeping it as a choice per release.

## Decision

- The release workflow takes the input `publish-to`: `github-packages` (default, as before),
  `maven-central` or `both`. Maven Central is chosen per release; the docs keep pointing users to
  GitHub Packages until releases go to Central.
- JReleaser, already used for the changelog and the GitHub Release, deploys to Maven Central:
  `publishAllPublicationsToStagingRepository` writes all modules to `build/staging-deploy`,
  `jreleaserDeploy` signs them in memory with the release key, uploads them as one deployment and
  waits until Central published it. Signing and the deployer are active only when
  `jreleaserDeploy` runs, because JReleaser validates every active section for every command.
- The key (RSA 4096, signing only, user ID `bikesched releases`, fingerprint
  `EC3A48083114E167FDCAE472D038266E05FF3077`) and the Portal user token are secrets of the
  `release` environment. The public key is on `keyserver.ubuntu.com` and `keys.openpgp.org`.
- With `both`, Central is published first: it validates the whole deployment before publishing
  any of it, so a failed validation leaves nothing behind.
- Snapshots stay on GitHub Packages.

## Consequences

- Users can add a release published to Central without credentials. Which releases are on
  Central depends on the input, so the docs only point to Central once releases go there.
- A release on Central cannot be deleted or replaced. A re-run of a failed release asks the Portal
  whether the version is published and skips the upload if so.
- The release environment holds five more secrets; the key expires in 2029 and has to be extended
  (and re-uploaded to the keyservers) before then.
- A release without the input changes nothing: it goes to GitHub Packages and needs none of the
  Central secrets.
