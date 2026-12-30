FROM eclipse-temurin:25.0.5.1_2-jdk-resolute@sha256:d1b500f1a2a8e2cb1b0fa84e21c4a52963050cbd46b8a53fcb6a8eec0f57675f AS runtime
ARG APPLICATION_VERSION
ARG SOURCE_REVISION
LABEL org.opencontainers.image.version=$APPLICATION_VERSION \
      org.opencontainers.image.revision=$SOURCE_REVISION \
      org.opencontainers.image.title="BusyStack WebDAV Server" \
      org.opencontainers.image.source="https://github.com/busystack/webdav-server" \
      org.opencontainers.image.licenses="Apache-2.0"
WORKDIR /opt/busystack
COPY application.jar LICENSE NOTICE THIRD-PARTY-NOTICES ./
RUN install -d -m 0700 -o 10001 -g 10001 /var/lib/busystack
ENV SERVER_ADDRESS=0.0.0.0
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["/bin/sh", "-ec", "umask 077; exec \"$@\"", "busystack", "java", "-XX:MaxRAMPercentage=40.0", "-XX:+ExitOnOutOfMemoryError", "-Djava.io.tmpdir=/tmp", "-jar", "/opt/busystack/application.jar"]
