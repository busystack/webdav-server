FROM eclipse-temurin:25.0.5.1_2-jdk-resolute@sha256:0b7981c0306dc94e3ecb33daa687a2c0f6f9b8f47b099c0b5f808e2cd84ebbd2 AS runtime
# Resolve maintenance from signed Resolute indexes. Reject missing or older fixes.
RUN apt-get -o Acquire::Retries=3 update -qq --error-on=any \
 && DEBIAN_FRONTEND=noninteractive apt-get install -y --only-upgrade --no-install-recommends \
    libc-bin libc-gconv-modules-extra libc6 locales login.defs passwd \
 && dpkg-query -W libc-bin libc-gconv-modules-extra libc6 locales login.defs passwd \
 && for package in libc-bin libc-gconv-modules-extra libc6 locales; do \
      dpkg --compare-versions "$(dpkg-query -W -f='${Version}' "$package")" ge 2.43-2ubuntu2.8 || exit 1; done \
 && for package in login.defs passwd; do \
      dpkg --compare-versions "$(dpkg-query -W -f='${Version}' "$package")" ge 1:4.17.4-2ubuntu3.2 || exit 1; done \
 && rm -rf /var/lib/apt/lists/*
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
