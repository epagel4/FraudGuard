# phase4-native-2000-r2

- data: 2026-11-13T06:03Z · taxa: 2000 req/s · duração: 2m (aquecimento 30s)
- máquina: Apple M1 Pro, 8 núcleos, 16 GB · openjdk version "21.0.13" 2026-10-20 LTS
- JVM: -Xms1g -Xmx1g (G1 padrão) · app: --fraudguard.redis.uri=redis://localhost:6380

| protocolo | req/s obtidas | p50 | p90 | p99 | p99.9 | máx | erros / descartadas | degradadas | CPU app (núcleos) | CPU k6 (núcleos) |
|---|---|---|---|---|---|---|---|---|---|---|
| grpc (FALHOU) | 1005 | 0.30 ms | 0.61 ms | 36.37 ms | 174.30 ms | 372.68 ms | 0 / 1320 | 2.75 % | 0.20 | 0.25 |
| rest (ok) | 2000 | 0.31 ms | 0.41 ms | 2.75 ms | 13.59 ms | 43.35 ms | 0 / 0 | 0.13 % | 0.35 | 0.34 |
