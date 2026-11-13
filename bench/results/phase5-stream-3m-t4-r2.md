# phase5-stream-3m-t4-r2

- data: 2026-11-13T06:38Z · eventos: 3000000 · stream threads: 4 · 12 partições · exactly_once_v2
- máquina: Apple M1 Pro, 8 núcleos · JVM -Xms1g -Xmx1g (G1)
- flood: 3.000.000 eventos em 4,1 s (737.256 eventos/s no produtor)
- stream: 2.988.861 eventos em 122,6 s = 24.378 eventos/s em média (pico de 1 s: 64.180)
- CPU stream-processor (inclui o redis-sink): 4,08 núcleos · CPU do Kafka (container): 1,01 núcleos
