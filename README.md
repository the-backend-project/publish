# publish

Publishes what a release of a repository of [the-backend-project](https://github.com/the-backend-project) built:

- container images to registries, such as ghcr.io and Azure Container Registry, pushed from the OCI image layout a build
  wrote, or copied from one registry to another by digest, without building them again, and reported by digest;
- jars and poms to Maven repositories, such as GitHub Packages, with Maven Resolver as `mvn deploy` does, and to Maven
  Central through the Central Portal, signed.

It tries again what fails in a way that passes, such as ghcr.io denying the first push of a new package while it sets
the package up, checks the labels that link an image to its repository, and reports what it published to the step
summary and the outputs of a workflow. The images are still built with `docker build`, as they are native images built
from the repositories' Dockerfiles: the tool publishes them.

The repositories don't run the tool themselves: the reusable workflow
[publish.yml](https://github.com/the-backend-project/agents/blob/main/.github/workflows/publish.yml) of agents builds
what a release publishes and runs the tool's image, pinned by its digest, so that a workflow needs neither Maven nor the
tool's dependencies to run it (see
[Publishing a release](https://github.com/the-backend-project/agents#publishing-a-release)).

## Commands

The tool is the image `ghcr.io/the-backend-project/publish`, whose entry point takes a command and its options, as
`docker run ghcr.io/the-backend-project/publish@sha256:<digest> --help` lists them:

| Command | What it does |
|---|---|
| `push-image --layout <dir> --to <image>... [--label <name>=<value>...]` | Pushes the image of an OCI image layout to each target, and checks that it has the labels |
| `copy-image --from <image> --to <image>...` | Copies a published image, by digest or tag, to each target, with the digest it has |
| `digest <image>...` | Prints each image pinned by the digest its tag names now |
| `deploy-maven --staging <dir> [--repository <id>=<url>...] [--central]` | Deploys the staged jars and poms to each Maven repository, and to Maven Central |

An image is named with its registry, as in `ghcr.io/the-backend-project/kibitzer-api:0.3.0`: the tool never assumes
Docker Hub. A registry on `localhost` is spoken to over plain HTTP, as a test registry is.

### Pushing an image

`docker buildx build` writes an OCI image layout with `--output type=oci,dest=<dir>,tar=false`, with a builder that
can, such as the one `docker/setup-buildx-action` creates, or Docker's own with the containerd image store. The tool
pushes its blobs, the manifest, and the index of manifests if there is one, such as an image with a provenance
attestation, and the manifest, or the index, as the target's tag. A blob the registry has already isn't uploaded
again. With `--label`, it first checks that each image of the layout has the label with that value, such as
`org.opencontainers.image.source`, which links a package on ghcr.io to its repository:

```shell
docker buildx build --platform linux/amd64 \
  --label org.opencontainers.image.source=https://github.com/the-backend-project/kibitzer \
  --label org.opencontainers.image.version=0.3.0 \
  --output type=oci,dest=layout,tar=false -f modules/api/Dockerfile .
publish push-image --layout layout \
  --to ghcr.io/the-backend-project/kibitzer-api:0.3.0 \
  --to myregistry.azurecr.io/the-backend-project/kibitzer-api:0.3.0 \
  --label org.opencontainers.image.source=https://github.com/the-backend-project/kibitzer \
  --label org.opencontainers.image.version=0.3.0
```

Each target gets the same image, with the same digest. The step summary gets a line for each, such as
``Published `ghcr.io/the-backend-project/kibitzer-api:0.3.0` as `ghcr.io/the-backend-project/kibitzer-api@sha256:…` ``,
and the step the outputs `digest`, the digest, and `images`, each target pinned by it, separated by spaces.

A request that fails with an I/O error, or that a registry answers with 429 or 5xx, or a push it answers with 401 or
403, is tried again, 4 times in all, after 30, 60 and 90 seconds (`--attempts`, `--retry-delay`). A blob is uploaded in
one request.

### Copying an image

`copy-image` copies the manifests, indexes and blobs of an image as they are, so the copy has the digest of the
original, such as a release's image from ghcr.io to Azure Container Registry. A blob the target has already isn't
copied, one in another repository of the same registry is mounted rather than uploaded, and one of another registry is
streamed from the source to the target without being stored. It reports like `push-image`.

### Deploying jars and poms

`mvn deploy` stages what a release builds in a directory in the layout of a Maven repository, in place of deploying
it, with `-DaltDeploymentRepository=staging::file:<dir>`, after `mvn versions:set -DnewVersion=<version>`: the tool
publishes releases only. Then:

```shell
mvn -B versions:set -DnewVersion=0.7.0 -DgenerateBackupPoms=false
mvn -B deploy -DskipTests -DaltDeploymentRepository=staging::file:$PWD/target/staging
publish deploy-maven --staging target/staging \
  --repository github=https://maven.pkg.github.com/the-backend-project/deploy-azure \
  --central
```

- `--repository <id>=<url>` deploys to a Maven repository with Maven Resolver, as `mvn deploy` does: each file with
  its MD5 and SHA-1 checksums, and the metadata of the artifact merged with what the repository has. The login is in
  the environment variables `PUBLISH_<ID>_USERNAME` and `PUBLISH_<ID>_PASSWORD`, with the id in upper case, such as
  `PUBLISH_GITHUB_USERNAME`.
- `--central` publishes to Maven Central through the
  [Publisher API of the Central Portal](https://central.sonatype.org/publish/publish-portal-api/): a bundle of the
  files, each with its signature and its MD5, SHA-1, SHA-256 and SHA-512 checksums, which the Portal validates and
  publishes. It waits until the Portal has published the bundle, up to `--central-timeout` minutes (60), or, with
  `--central-publishing user-managed`, until the Portal has validated it, for someone to publish it there. It reads a
  user token of the Portal from `PUBLISH_CENTRAL_USERNAME` and `PUBLISH_CENTRAL_PASSWORD`, and the key that signs, as
  `gpg --armor --export-secret-keys` exports it, from `PUBLISH_GPG_KEY`, with its passphrase in
  `PUBLISH_GPG_PASSPHRASE`. Before anything is published anywhere, it checks that these are set, that the key opens
  with the passphrase, and that each jar has its sources and Javadoc jars, which Central requires, as it does a pom
  with a name, a description, a URL, a license, developers and SCM, which the Portal checks. The account of the token
  has to have verified the namespace of the group id, such as `io.github.<owner>` or a domain of the organization.

The step summary gets a line for each artifact and repository, and the step the output `coordinates`, the
`groupId:artifactId:version` of each, separated by spaces.

## Logins

The tool takes the logins to the registries from Docker's `config.json`, in `$DOCKER_CONFIG`, or in `~/.docker`, as
`docker login` writes them, so a workflow logs in as it would for Docker, and mounts the file in the container:

- ghcr.io: `echo "$GITHUB_TOKEN" | docker login ghcr.io -u "$GITHUB_ACTOR" --password-stdin`, with the permission
  `packages: write` of the job's token to push.
- Azure Container Registry: `az acr login --name <registry>`, after `azure/login` with OpenID Connect, as a service
  principal with the role `AcrPush` on the registry, such as the one deploy-azure's `bin/bootstrap-github.sh` sets up.

It logs in with the token flow of Docker's registries, with the user name and password of a login, or exchanges its
identity token, and reads the logins of `auths` only, not credential helpers, which the runners don't have. With no
login for a registry, it asks for an anonymous token, which reads public images only.

## Building and testing

```shell
mvn verify
```

The tests run the tool against a fake registry, a fake Maven repository and a fake Central Portal, in
[src/test](src/test/java/com/github/thxmasj/backend/publish). [bin/try-image.sh](bin/try-image.sh) tries the tool's
image against a real registry, as CI does with a service container, and as `publish.yml` runs it:

```shell
mvn package
docker run -d -p 5000:5000 registry:3
bin/try-image.sh localhost:5000
```

It builds the tool's image from the [Dockerfile](Dockerfile), a small image into an OCI image layout, pushes it, copies
it, looks up its digest and pulls it by that digest with Docker.

### Dependency checksums

Every artifact Maven resolves is verified against the SHA-256 checksums in `.mvn/checksums/checksums.sha256`, as in
the backend project: CI fails on an artifact without one, and every build on a mismatch. After adding or upgrading a
dependency or plugin, record the checksums and sort the file:

```shell
mvn verify -Daether.artifactResolver.postProcessor.trustedChecksums.record=true
LC_ALL=C sort -o .mvn/checksums/checksums.sha256 .mvn/checksums/checksums.sha256
```

## Releasing

The tool is released as an app of the organization is, when a pull request whose title calls for it is merged (see
[Deploying each merged pull request](https://github.com/the-backend-project/agents#deploying-each-merged-pull-request)):
[release-merged.yml](.github/workflows/release-merged.yml) creates the release once the build of `main` passed, if a
title since the last release is `feat`, `fix`, `perf` or `revert`, and [check-title.yml](.github/workflows/check-title.yml)
checks the titles. A release can also be created by hand, with a tag such as `0.2.0`.

The release starts [release.yml](.github/workflows/release.yml), which publishes the image as
`ghcr.io/the-backend-project/publish:<version>`, with Docker itself rather than the tool, so that a broken release
can't keep the next one from being published. Then it opens a pull request in agents from the branch
`raise-publish-to-<version>`, which raises the image that `publish.yml` runs, in its variable `PUBLISH_IMAGE`, to the
release's, pinned by its digest. The workflows that call `publish.yml` take the new version once that is merged, not
before. The token of the organization's GitHub App opens it, and makes the release, as in the other repositories: the
repository needs the App's client id as the variable `SYNC_APP_CLIENT_ID` and its private key as the secret
`SYNC_APP_PRIVATE_KEY`, and the App needs to be installed for it and for agents.

The package of the image on ghcr.io is public, so that the workflows of the other repositories pull it with their own
token.
