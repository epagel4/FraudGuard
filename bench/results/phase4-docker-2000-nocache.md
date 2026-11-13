# phase4-docker-2000-nocache

- data: 2026-11-13T05:28Z · taxa: 2000 req/s · duração: 2m (aquecimento 30s)
- máquina: Apple M1 Pro, 8 núcleos, 16 GB · openjdk version "21.0.13" 2026-10-20 LTS
- JVM: -Xms1g -Xmx1g (G1 padrão) · app: --fraudguard.redis.blocklist-cache-size=0

| protocolo | req/s obtidas | p50 | p90 | p99 | p99.9 | máx | erros / descartadas | degradadas | CPU app (núcleos) | CPU k6 (núcleos) |
|---|---|---|---|---|---|---|---|---|---|---|
| grpc (FALHOU) | 233 | 0.46 ms | 0.99 ms | 33.77 ms | 170.14 ms | 647.36 ms | 0 / 1797 | 5.30 % | 0.06 | 0.06 |
| rest (ok) | 1965 | 0.42 ms | 0.89 ms | 17.86 ms | 53.08 ms | 1234.64 ms | 0 / 218 | 4.57 % | 0.43 | 0.38 |
