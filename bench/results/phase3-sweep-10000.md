# phase3-sweep-10000

- data: 2026-11-13T01:48Z · taxa: 10000 req/s · duração: 1m (aquecimento 30s)
- máquina: Apple M1 Pro, 8 núcleos, 16 GB · openjdk version "21.0.13" 2026-10-20 LTS
- JVM: -Xms1g -Xmx1g (G1 padrão)

| protocolo | req/s obtidas | p50 | p90 | p99 | p99.9 | máx | erros / descartadas | CPU app (núcleos) | CPU k6 (núcleos) |
|---|---|---|---|---|---|---|---|---|---|
| grpc (FALHOU) | 7946 | 14.12 ms | 71.03 ms | 160.37 ms | 233.53 ms | 386.44 ms | 0 / 122526 | 1.34 | 2.93 |
| rest (FALHOU) | 9584 | 0.29 ms | 8.44 ms | 47.13 ms | 101.95 ms | 384.74 ms | 0 / 24871 | 1.52 | 2.71 |
