FROM debian:trixie-slim@sha256:8aa5a7bf5a1955bddbe7d74fcdd0b91ab30e74362a8b73af672b0481b35b44a0
RUN apt-get update && apt-get install -y --no-install-recommends \
        gawk git iproute2 openssh-client openssh-server openssl procps python3 rsync zip \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --create-home --uid 10001 tester
USER tester
ENV HOME=/home/tester
WORKDIR /src
