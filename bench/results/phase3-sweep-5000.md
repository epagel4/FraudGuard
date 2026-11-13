# phase3-sweep-5000

- data: 2026-11-13T01:45Z · taxa: 5000 req/s · duração: 1m (aquecimento 30s)
- máquina: Apple M1 Pro, 8 núcleos, 16 GB · openjdk version "21.0.13" 2026-10-20 LTS
- JVM: -Xms1g -Xmx1g (G1 padrão)

| protocolo | req/s obtidas | p50 | p90 | p99 | p99.9 | máx | erros / descartadas | CPU app (núcleos) | CPU k6 (núcleos) |
|---|---|---|---|---|---|---|---|---|---|
| grpc (FALHOU) | 4799 | 0.57 ms | 17.17 ms | 87.28 ms | 244.10 ms | 423.92 ms | 0 / 11681 | 1.30 | 2.53 |
| rest (FALHOU) | 4978 | 0.31 ms | 2.55 ms | 25.97 ms | 72.12 ms | 226.21 ms | 0 / 1320 | 1.02 | 1.90 |
