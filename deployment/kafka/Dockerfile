FROM apache/kafka:4.3.2@sha256:852a0d49fc4e656b022e7f23785411802c9a088c78a7c5e39f33969de9c227a7
USER root
RUN apk --no-cache upgrade brotli-libs busybox busybox-binsh libcrypto3 libexpat libfontenc libssl3 musl musl-utils openssl sqlite-libs ssl_client
USER appuser
