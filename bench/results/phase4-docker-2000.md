# phase4-docker-2000

- data: 2026-11-13T03:36Z · taxa: 2000 req/s · duração: 2m (aquecimento 30s)
- máquina: Apple M1 Pro, 8 núcleos, 16 GB · openjdk version "21.0.13" 2026-10-20 LTS
- JVM: -Xms1g -Xmx1g (G1 padrão) · app: (padrão)

| protocolo | req/s obtidas | p50 | p90 | p99 | p99.9 | máx | erros / descartadas | degradadas | CPU app (núcleos) | CPU k6 (núcleos) |
|---|---|---|---|---|---|---|---|---|---|---|
| grpc (ok) | 2000 | 0.43 ms | 0.81 ms | 17.16 ms | 46.68 ms | 99.42 ms | 0 / 0 | 2.01 % | 0.45 | 0.52 |
| rest (ok) | 1999 | 0.44 ms | 0.92 ms | 13.71 ms | 67.54 ms | 169.75 ms | 0 / 89 | 2.48 % | 0.45 | 0.41 |
