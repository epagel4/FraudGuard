# phase3-sweep-15000

- data: 2026-11-13T01:51Z · taxa: 15000 req/s · duração: 1m (aquecimento 30s)
- máquina: Apple M1 Pro, 8 núcleos, 16 GB · openjdk version "21.0.13" 2026-10-20 LTS
- JVM: -Xms1g -Xmx1g (G1 padrão)

| protocolo | req/s obtidas | p50 | p90 | p99 | p99.9 | máx | erros / descartadas | CPU app (núcleos) | CPU k6 (núcleos) |
|---|---|---|---|---|---|---|---|---|---|
| grpc (FALHOU) | 8859 | 36.72 ms | 105.04 ms | 232.00 ms | 432.09 ms | 739.51 ms | 0 / 368140 | 1.26 | 3.00 |
| rest (FALHOU) | 8576 | 85.09 ms | 145.91 ms | 236.05 ms | 335.85 ms | 409.07 ms | 0 / 384351 | 1.26 | 2.59 |
