# phase5-stream-3m-t8

- data: 2026-11-13T06:41Z · eventos: 3000000 · stream threads: 8 · 12 partições · exactly_once_v2
- máquina: Apple M1 Pro, 8 núcleos · JVM -Xms1g -Xmx1g (G1)
- flood: 3.000.000 eventos em 4,1 s (729.297 eventos/s no produtor)
- stream: 2.978.416 eventos em 125,2 s = 23.793 eventos/s em média (pico de 1 s: 76.998)
- CPU stream-processor (inclui o redis-sink): 4,21 núcleos · CPU do Kafka (container): 1,16 núcleos
