# Only the provisioned Prometheus data source is needed. Keep plugin and server in lockstep.
FROM grafana/grafana:13.3.4-distroless@sha256:6d57c7f9d57c9aebedb297d65c51ed27c1bcfd31038dfc650900f2a71979b9f4 AS plugins
FROM grafana/grafana:13.3.4-distroless-slim@sha256:3313d9eaa9b7552171c96b05085c1fc61d3cd1274271f25fb3a1437be0f0dea9
COPY --from=plugins /usr/share/grafana/data/plugins-bundled/prometheus/ /usr/share/grafana/data/plugins-bundled/prometheus/
USER 472
