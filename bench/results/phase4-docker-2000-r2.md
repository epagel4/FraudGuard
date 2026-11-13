# phase4-docker-2000-r2

- data: 2026-11-13T03:41Z · taxa: 2000 req/s · duração: 2m (aquecimento 30s)
- máquina: Apple M1 Pro, 8 núcleos, 16 GB · openjdk version "21.0.13" 2026-10-20 LTS
- JVM: -Xms1g -Xmx1g (G1 padrão) · app: (padrão)

| protocolo | req/s obtidas | p50 | p90 | p99 | p99.9 | máx | erros / descartadas | degradadas | CPU app (núcleos) | CPU k6 (núcleos) |
|---|---|---|---|---|---|---|---|---|---|---|
| grpc (FALHOU) | 1995 | 0.47 ms | 0.98 ms | 17.73 ms | 135.09 ms | 267.67 ms | 0 / 570 | 4.61 % | 0.46 | 0.57 |
| rest (ok) | 1999 | 0.46 ms | 0.88 ms | 5.56 ms | 42.37 ms | 109.98 ms | 0 / 94 | 0.70 % | 0.47 | 0.42 |
