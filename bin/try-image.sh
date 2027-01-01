#!/usr/bin/env bash
# Tries the image of the tool against a registry, as the workflow publish.yml of the-backend-project/agents runs it:
# builds the tool's image from what mvn package wrote, builds a small image into an OCI image layout with docker buildx,
# pushes it with the tool, copies it to another repository of the registry, looks up its digest, and pulls it by that
# digest with Docker, which checks that a registry serves what the tool pushed.
#
#   mvn -B package
#   bin/try-image.sh <registry>
#
# The registry is one that needs no login, such as registry:3 on localhost:5000 (in CI a service container):
#
#   docker run -d -p 5000:5000 registry:3
#   bin/try-image.sh localhost:5000
#
# docker buildx writes an OCI image layout only with a builder that can, such as one that docker/setup-buildx-action
# creates, or Docker's own with the containerd image store.
set -euo pipefail

[ $# -eq 1 ] || { echo "usage: $0 <registry>" >&2; exit 2; }
registry=$1
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

docker build -t publish:try .

mkdir "$work/context"
printf 'FROM scratch\nCOPY hello /hello\n' > "$work/context/Dockerfile"
echo "Hello from $(date -u +%FT%TZ)" > "$work/context/hello"
docker buildx build --provenance=false \
  --label org.opencontainers.image.source=https://github.com/the-backend-project/publish \
  --label org.opencontainers.image.version=try \
  --output "type=oci,dest=$work/layout,tar=false" "$work/context"

publish() {
  docker run --rm --network host -u "$(id -u):$(id -g)" -e HOME=/tmp -e GITHUB_OUTPUT="$work/output" \
    -v "$work:$work" publish:try "$@"
}

publish push-image --layout "$work/layout" --to "$registry/try/hello:try" \
  --label org.opencontainers.image.source=https://github.com/the-backend-project/publish
pushed=$(sed -n 's/^digest=//p' "$work/output")
publish copy-image --from "$registry/try/hello@$pushed" --to "$registry/try/copy:try"
copied=$(publish digest "$registry/try/copy:try")
expected=$(jq -r '.manifests[0].digest' "$work/layout/index.json")

echo "The layout's image: $expected"
echo "Pushed:             $pushed"
echo "Copied:             $copied"
[ "$pushed" = "$expected" ]
[ "$copied" = "$registry/try/copy@$expected" ]
docker pull "$copied"
echo "The tool pushed and copied the image by its digest"
