# Releasing bikesched

Releases are cut by the [release workflow](.github/workflows/release.yml), never from a local
checkout. Background and alternatives:
[ADR 0053](docs/decisions/0053-releases-from-tags-with-release-branches.md).

## Branches and versions

| Branch | Version in `gradle/libs.versions.toml` | Releases |
|---|---|---|
| `main` | the next minor as a snapshot, e.g. `0.2.0-SNAPSHOT` | major, minor |
| `release/X.Y.x` | the next patch as a snapshot, e.g. `0.1.3-SNAPSHOT` | patch |

- Releases are tags `vX.Y.Z` on the commit that was built; there is no release commit.
- A major or minor release creates `release/X.Y.x` from its tag. Only the latest minor gets
  patches; older release branches stay as history.
- A branch per major (`1.x`) is created only once `main` works on the next major while 1.y minors
  should still ship. Minors are then released from `1.x` (the workflow does not support this yet).
- Releases are published to Maven Central, GitHub Packages or both (the workflow's `publish-to`
  input, [ADR 0069](docs/decisions/0069-releases-on-maven-central.md)). Snapshots are published to
  GitHub Packages: every build of `main` and of a release branch publishes its snapshot.

## Cutting a release

1. Actions, Release, Run workflow: pick the branch (`main` for major and minor, `release/X.Y.x` for
   a patch), the release type, where to publish (`github-packages` by default, `maven-central` or
   `both`) and first a **dry run**. Its summary shows the version and the changelog.
2. Run it again without dry run. With required reviewers on the `release` environment, approve the
   `release` job.

The workflow then

1. builds and tests the release (`./gradlew build -PreleaseVersion=X.Y.Z`) and publishes it: to
   Maven Central by staging all modules in `build/staging-deploy`
   (`publishAllPublicationsToStagingRepository`) and letting JReleaser sign, upload and wait until
   Central published them (`jreleaserDeploy`), to GitHub Packages with
   `publishAllPublicationsToGitHubPackagesRepository`,
2. tags the commit `vX.Y.Z` and creates the GitHub Release with the changelog (JReleaser's Gradle
   plugin, configured in `build-logic/src/main/kotlin/bikesched.release.gradle.kts`),
3. for a major or minor: creates `release/X.Y.x` (catalog `X.Y.1-SNAPSHOT`, docs showing
   `X.Y.Z`) and moves `main` on to the next minor snapshot; for a patch: moves the release branch
   on to the next patch snapshot,
4. whose pushes start the builds publishing the new snapshots and, for a major or minor, the
   website deploy.

The version is derived, never typed: minor and patch release the catalog version without
`-SNAPSHOT`, major releases the next major (this is how 1.0.0 gets cut). To see what a release
would produce:

```shell
./gradlew -q releaseVersions -PreleaseType=minor
```

## When a release fails

Use "Re-run failed jobs" on the failed run (a new run would stop at the existing tag). The
`release` job keeps the versions `prepare` computed, builds the same commit and skips what the
failed attempt completed: publishing and tagging (done once the tag exists), the Maven Central
upload (done once the Portal reports the version as published), the GitHub Release, and each
branch update (done once that branch's catalog has its next snapshot).

A release on Maven Central is permanent. A failed Central validation publishes nothing; its errors
are in the step's log and on the Deployments page of the Central Portal. If GitHub Packages failed
halfway, delete the package versions it uploaded (repository, Packages) before re-running: GitHub
Packages rejects a version that exists already.

## Changelog

The changelog is kept on the GitHub Release only. It lists the
[Conventional Commits](https://www.conventionalcommits.org) between the previous release of the
line and the new tag (commits pushed directly to `main` included): breaking changes (`!` or a
`BREAKING CHANGE:` footer) first, then features, fixes, performance and documentation. Build, CI,
test and chore commits, refactorings and style changes are left out; the compare link at the end
covers them. Pull request titles are checked, since squash merges use them as the commit message.

## Patches

Fix on `main` first, then cherry-pick the commit to the latest `release/X.Y.x` (a pull request
against the release branch, or `git cherry-pick -x` and a push) and run the release workflow on
that branch with type `patch`. Docs fixes for the current release go to the release branch the
same way.

## Rules from the first release on

- The database schema changes only through new migrations (`V002__…`), never by editing an
  applied one, also in a breaking 0.x minor.
- Patches contain fixes only, no API or schema changes.

## Setup

- Settings → Environments → `release`: add yourself as required reviewer.
- The workflow pushes the tag, the release branch and the version bumps with a deploy key, since
  `GITHUB_TOKEN` cannot bypass rulesets:
  1. Create a key pair without passphrase: `ssh-keygen -t ed25519 -N '' -C bikesched-release -f
     release-key`.
  2. Settings → Deploy keys → Add deploy key: the public key (`release-key.pub`), title
     `release`, "Allow write access".
  3. Settings → Environments → `release` → Environment secrets: `RELEASE_DEPLOY_KEY` with the
     private key (`release-key`). Delete both files afterwards.
  4. Settings → Rules → Rulesets: a branch ruleset for `main` and `release/**` (require a pull
     request, require the `build` status check, block force pushes, restrict deletions) and a tag
     ruleset for `v*` (restrict updates and deletions), each with Deploy keys on the bypass list.
     Add the Repository admin role there too to keep pushing cherry-picks to release branches
     directly (see [Patches](#patches)).
- Pushes with the deploy key start workflows, unlike pushes with `GITHUB_TOKEN`: the version bumps
  start the snapshot builds and the website deploy.
- Maven Central (only needed for `maven-central` and `both`):
  1. Sign in at [central.sonatype.com](https://central.sonatype.com), add the namespace
     `org.bikesched` and verify it with the TXT record it asks for on `bikesched.org`.
  2. Account → Generate User Token. Settings → Environments → `release` → Environment
     secrets: `JRELEASER_MAVENCENTRAL_USERNAME` and `JRELEASER_MAVENCENTRAL_PASSWORD` with its
     two values.
  3. The signing key (RSA 4096, signing only, fingerprint
     `EC3A48083114E167FDCAE472D038266E05FF3077`, expires 2029-12-19) is on `keyserver.ubuntu.com`
     and `keys.openpgp.org`. Its secrets in the `release` environment:
     `gpg --armor --export-secret-keys FPR | gh secret set JRELEASER_GPG_SECRET_KEY --env release`,
     the same with `--export` for `JRELEASER_GPG_PUBLIC_KEY`, and
     `gh secret set JRELEASER_GPG_PASSPHRASE --env release` for its passphrase. Extend the expiry
     before it passes (`gpg --quick-set-expire FPR 3y`), then upload the public key again and
     update `JRELEASER_GPG_PUBLIC_KEY`.
