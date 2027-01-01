# The image of the tool, which the workflow publish.yml of the-backend-project/agents runs by its digest, so that a
# workflow needs neither Maven nor the tool's dependencies. Build it from the repository root after mvn package, which
# writes target/publish.jar and the jars it needs into target/lib:
#
#   mvn -B package
#   docker build -t publish .
#
# Run it with the logins of docker login and the files it publishes mounted, e.g.:
#
#   docker run --rm -v ~/.docker:/home/publish/.docker:ro -v "$PWD:$PWD" -w "$PWD" publish push-image ...

# Eclipse Temurin 25 JRE on Ubuntu 24.04 (multi-arch index digest)
FROM eclipse-temurin:25-jre-noble@sha256:e1f573688f5faf6da5726c0edc3a52bfd8b160f512532ba3aa5a37a79d5c9ffb

# A user of its own, whose home has the logins of Docker in .docker, as a workflow mounts them. The workflow runs the
# container as the runner's user, with HOME and DOCKER_CONFIG set, so that the files it writes are the runner's.
RUN useradd --create-home --uid 10001 publish
COPY target/lib /opt/publish/lib
COPY target/publish.jar /opt/publish/publish.jar
USER publish
ENTRYPOINT ["java", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-jar", "/opt/publish/publish.jar"]
