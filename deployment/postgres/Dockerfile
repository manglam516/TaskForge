# Keep the Debian 13 PostgreSQL 17 data layout and postgres UID (999).
FROM postgres:17.12-trixie@sha256:00bac32e99d4924150fa2a55aa5ae7ef0cea493b04f9484af55219ca20152a57
# The upstream entrypoint only uses gosu to drop root. Never start as root.
RUN test "$(id -u postgres)" = 999 && rm /usr/local/bin/gosu
USER postgres
