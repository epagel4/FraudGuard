# phase4-native-2000

- data: 2026-11-13T04:37Z · taxa: 2000 req/s · duração: 2m (aquecimento 30s)
- máquina: Apple M1 Pro, 8 núcleos, 16 GB · openjdk version "21.0.13" 2026-10-20 LTS
- JVM: -Xms1g -Xmx1g (G1 padrão) · app: --fraudguard.redis.uri=redis://localhost:6380

| protocolo | req/s obtidas | p50 | p90 | p99 | p99.9 | máx | erros / descartadas | degradadas | CPU app (núcleos) | CPU k6 (núcleos) |
|---|---|---|---|---|---|---|---|---|---|---|
| grpc (ok) | 1998 | 0.30 ms | 0.50 ms | 12.34 ms | 34.56 ms | 130.40 ms | 0 / 66 | 1.00 % | 0.39 | 0.49 |
| rest (FALHOU) | 1938 | 0.30 ms | 0.49 ms | 15.24 ms | 50.55 ms | 2031.00 ms | 1 / 2071 | 2.01 % | 0.34 | 0.33 |
