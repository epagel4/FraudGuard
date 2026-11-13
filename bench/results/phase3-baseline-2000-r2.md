# phase3-baseline-2000-r2

- data: 2026-11-13T01:40Z · taxa: 2000 req/s · duração: 2m (aquecimento 30s)
- máquina: Apple M1 Pro, 8 núcleos, 16 GB · openjdk version "21.0.13" 2026-10-20 LTS
- JVM: -Xms1g -Xmx1g (G1 padrão)

| protocolo | req/s obtidas | p50 | p90 | p99 | p99.9 | máx | erros / descartadas | CPU app (núcleos) | CPU k6 (núcleos) |
|---|---|---|---|---|---|---|---|---|---|
| grpc (ok) | 2000 | 0.16 ms | 0.23 ms | 2.28 ms | 26.38 ms | 82.17 ms | 0 / 0 | 0.21 | 0.50 |
| rest (ok) | 2000 | 0.24 ms | 0.97 ms | 20.38 ms | 79.04 ms | 153.19 ms | 0 / 36 | 0.34 | 0.74 |
