FROM eclipse-temurin:25.0.5.1_2-jdk-resolute@sha256:0b7981c0306dc94e3ecb33daa687a2c0f6f9b8f47b099c0b5f808e2cd84ebbd2 AS runtime
# Keep the exact Temurin baseline and install the signed Resolute maintenance packages.
RUN apt-get -o Acquire::Retries=3 update -qq --error-on=any \
 && set -- \
    binutils=2.46-3ubuntu2.2 binutils-common=2.46-3ubuntu2.2 \
    bsdutils=1:2.41.3-3ubuntu2.4 \
    dpkg=1.23.7ubuntu1.1 gcc-16-base=16-20260322-1ubuntu1.1 \
    libbinutils=2.46-3ubuntu2.2 libblkid1=2.41.3-3ubuntu2.4 \
    libctf-nobfd0=2.46-3ubuntu2.2 libctf0=2.46-3ubuntu2.2 \
    libexpat1=2.7.4-1ubuntu0.6 libgcc-s1=16-20260322-1ubuntu1.1 \
    libgprofng0=2.46-3ubuntu2.2 libmount1=2.41.3-3ubuntu2.4 \
    libsframe3=2.46-3ubuntu2.2 libsmartcols1=2.41.3-3ubuntu2.4 \
    libssl3t64=3.5.5-1ubuntu3.8 libstdc++6=16-20260322-1ubuntu1.1 \
    libuuid1=2.41.3-3ubuntu2.4 libzstd1=1.5.7+dfsg-3ubuntu0.1 \
    login=1:4.16.0-2+really2.41.3-3ubuntu2.4 mount=2.41.3-3ubuntu2.4 \
    openssl=3.5.5-1ubuntu3.8 openssl-provider-legacy=3.5.5-1ubuntu3.8 \
    perl-base=5.40.1-7ubuntu0.7 rust-coreutils=0.10.0-1ubuntu2~26.04.2 \
    tar=1.35+dfsg-4ubuntu0.5 util-linux=2.41.3-3ubuntu2.4 \
    libc-bin=2.43-2ubuntu2.9 libc-gconv-modules-extra=2.43-2ubuntu2.9 \
    libc6=2.43-2ubuntu2.9 locales=2.43-2ubuntu2.9 \
    login.defs=1:4.17.4-2ubuntu3.2 passwd=1:4.17.4-2ubuntu3.2 \
 && DEBIAN_FRONTEND=noninteractive apt-get install -y --only-upgrade --no-install-recommends "$@" \
 && for pin do \
      test "$(dpkg-query -W -f='${Version}' "${pin%%=*}")" = "${pin#*=}" || exit 1; \
    done \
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
