# Releasing

A Git tag such as `v1.2.0` starts a release: test, build, check IDE compatibility, publish to JetBrains Marketplace, and
create a GitHub release with the zip.

## Make a release

1. Write what changed under **Unreleased** in `CHANGELOG.md` and push it to `main`.
2. On GitHub, open **Actions > New version > Run workflow** and choose the kind of version.

Or from a terminal (Git Bash on Windows): `scripts/release.sh minor --push`

| Choice | From 1.2.0 | Use it for |
|---|---|---|
| `patch` | 1.2.1 | fixes |
| `minor` | 1.3.0 | new features |
| `major` | 2.0.0 | changes that break something for users |
| `beta` | 1.3.0-beta.1, then beta.2 | a test version |
| `stable` | 1.3.0-beta.2 becomes 1.3.0 | finishing a beta |
| `current` | 1.2.0 | tagging the version already in `gradle.properties` |

The GitHub **Releases** page works too, if `gradle.properties` and `CHANGELOG.md` on `main` already have the new version:
create a release there with a new tag, such as `v1.3.0`, and the plugin is published.

The script updates `gradle.properties` and `CHANGELOG.md`, commits and tags. The release stops if the tag, the version and
the changelog do not match, or if the tag is not on `main`.

Never reuse a version: the Marketplace refuses it. If a release fails after publishing, make a new patch version.

## Set up once

### 1. First upload, by hand

JetBrains does not accept the first version from a script.

1. Fill in the vendor in `gradle.properties`.
2. Run **New version** with `current`. Without a token, the Marketplace step is skipped with a warning.
3. Download the zip from the GitHub release and upload it at <https://plugins.jetbrains.com/plugin/add>.
4. Wait for JetBrains to approve it.

### 2. Token

Create a token in your Marketplace profile under **My Tokens**. On GitHub, add it under **Settings > Secrets and
variables > Actions** as `PUBLISH_TOKEN`. From now on, tags are published automatically.

### 3. Signing (recommended)

    openssl genpkey -aes-256-cbc -algorithm RSA -out private_encrypted.pem -pkeyopt rsa_keygen_bits:4096
    openssl rsa -in private_encrypted.pem -out private.pem
    openssl req -key private.pem -new -x509 -days 365 -out chain.crt

Add these secrets. Keep the files outside the repository, and make a backup.

| Secret | Value |
|---|---|
| `CERTIFICATE_CHAIN` | `chain.crt`, Base64-encoded on one line |
| `PRIVATE_KEY` | `private_encrypted.pem`, Base64-encoded on one line |
| `PRIVATE_KEY_PASSWORD` | the password you chose |

Encode with `base64 < chain.crt | tr -d '\n'`. The certificate expires after the number of days given above.

### 4. Approval (optional)

Under **Settings > Environments > marketplace**, add yourself as a required reviewer to approve each publication.

If `main` is protected, allow GitHub Actions to push to it, or make releases from a terminal.

## Beta versions

Betas go to the Marketplace channel `beta`. Testers add this address under **Settings > Plugins > gear icon > Manage
Plugin Repositories**: `https://plugins.jetbrains.com/plugins/beta/list`

Testers with that address do not see stable updates until they remove it.
