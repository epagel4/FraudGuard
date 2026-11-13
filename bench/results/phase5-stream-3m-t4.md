# phase5-stream-3m-t4

- data: 2026-11-13T06:36Z · eventos: 3000000 · stream threads: 4 · 12 partições · exactly_once_v2
- máquina: Apple M1 Pro, 8 núcleos · JVM -Xms1g -Xmx1g (G1)
- flood: 3.000.000 eventos em 6,4 s (468.903 eventos/s no produtor)
- stream: 2.999.955 eventos em 132,7 s = 22.612 eventos/s em média (pico de 1 s: 65.779)
- CPU stream-processor (inclui o redis-sink): 3,78 núcleos · CPU do Kafka (container): 1,06 núcleos
