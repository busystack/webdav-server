FROM eclipse-temurin:25.0.5.1_2-jdk-resolute@sha256:0b7981c0306dc94e3ecb33daa687a2c0f6f9b8f47b099c0b5f808e2cd84ebbd2
RUN apt-get -o Acquire::Retries=3 update -qq --error-on=any \
 && apt-get install -y --no-install-recommends build-essential python3 git libexpat1-dev libssl-dev autoconf automake libtool pkg-config \
 && rm -rf /var/lib/apt/lists/*
WORKDIR /litmus
# Official ordinary interoperability suites from litmus 0.18 and its exact neon submodule.
RUN git init -q && git remote add origin https://github.com/notroj/litmus.git \
 && git fetch --depth=1 origin 46a541de1e57735edaa85708042a413a3594557f \
 && git checkout --detach FETCH_HEAD \
 && git submodule update --init neon \
 && test "$(git -C neon rev-parse HEAD)" = 170c36704bfc2ac8b0e5607c3e1fdd4c159674db \
 && ./autogen.sh && ./configure --with-included-neon --with-ssl=openssl \
 && make basic copymove props locks http
COPY http_tls.py /http_tls.py
COPY run.sh /run-ordinary.sh
ENTRYPOINT ["bash","/run-ordinary.sh"]
