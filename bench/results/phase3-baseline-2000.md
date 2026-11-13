# phase3-baseline-2000

- data: 2026-11-13T01:35Z · taxa: 2000 req/s · duração: 2m (aquecimento 30s)
- máquina: Apple M1 Pro, 8 núcleos, 16 GB · openjdk version "21.0.13" 2026-10-20 LTS
- JVM: -Xms1g -Xmx1g (G1 padrão)

| protocolo | req/s obtidas | p50 | p90 | p99 | p99.9 | máx | erros / descartadas | CPU app (núcleos) | CPU k6 (núcleos) |
|---|---|---|---|---|---|---|---|---|---|
| grpc (ok) | 2000 | 0.16 ms | 0.22 ms | 2.45 ms | 19.72 ms | 83.26 ms | 0 / 0 | 0.20 | 0.49 |
| rest (ok) | 2000 | 0.16 ms | 0.27 ms | 1.04 ms | 10.06 ms | 28.94 ms | 0 / 0 | 0.21 | 0.44 |
