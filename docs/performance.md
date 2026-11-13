# Performance

Toda afirmação de performance deste projeto tem um número medido aqui, com o comando que o reproduz.

## Metodologia

| Item | Como |
|---|---|
| Carga | k6 (`bench/k6/decision.js`), executor `constant-arrival-rate` (modelo aberto): a taxa é fixa, e um servidor lento aparece como latência e iterações descartadas, nunca como menos carga (*coordinated omission*). |
| Mesmo script nos dois protocolos | `PROTOCOL=grpc` usa `k6/net/grpc` (uma conexão HTTP/2 por VU); `PROTOCOL=rest` usa `k6/http` (keep-alive). Mesma geração de transações. |
| Latência | medida no cliente (k6), inclui rede local e (de)serialização. Estatísticas: p50, p90, p99, p99.9, máximo. |
| Aquecimento | 30 s na mesma taxa antes de cada medição (JIT, pools, conexões); o aquecimento é descartado. |
| CPU | tempo de CPU do processo (`ps -o cputime`) no início e no fim da medição ÷ tempo de parede = núcleos usados em média. |
| Critério de aprovação | thresholds do k6: p99 < 30 ms, checks > 99,9 %, descartadas < 0,1 %. O k6 sai com erro se falhar (coluna "FALHOU"). |
| Reprodução | `bench/run-sync.sh <rótulo> [taxa] [duração]` (sobe o serviço, aquece, mede gRPC e REST, gera a tabela em `bench/results/<rótulo>.md`). |

## Hardware e limites honestos

- Apple M1 Pro (6 núcleos de performance + 2 de eficiência), 16 GB, macOS 27.2, OpenJDK 21.0.13.
- **Gerador e serviço na mesma máquina**, disputando os mesmos 8 núcleos. A coluna "CPU k6" mostra o quanto o gerador consome; se ele saturar, o limite medido é do gerador, não do serviço.
- Durante as medições da Fase 3, outro stack Docker (TenantHub, 7 containers) estava ocioso, em ~2,5 % de um núcleo no total.
- Loopback: sem latência de rede real. Em produção, some o RTT da rede.

## Fase 3: baseline do caminho síncrono (sem Redis)

O que está no caminho: borda gRPC (Netty) ou REST (Tomcat), as duas em virtual threads → validação → motor de regras (9 regras, `default-ruleset.json`) → resposta. Ainda **não** há Redis (Fase 4) nem Kafka (Fase 5): as regras com estado não disparam. JVM: `-Xms1g -Xmx1g`, G1 padrão.

### Meta (2.000 req/s, p99 < 30 ms): atingida nas duas execuções (e a 5.000 req/s com geradores nativos)

Comando: `bench/run-sync.sh phase3-baseline-2000 2000 2m` (k6, 2 min após 30 s de aquecimento).

| execução | protocolo | p50 | p90 | p99 | p99.9 | máx | erros / descartadas | CPU serviço | CPU k6 |
|---|---|---|---|---|---|---|---|---|---|
| 1 | gRPC | 0,16 ms | 0,22 ms | **2,45 ms** | 19,72 ms | 83,26 ms | 0 / 0 | 0,20 | 0,49 |
| 1 | REST | 0,16 ms | 0,27 ms | **1,04 ms** | 10,06 ms | 28,94 ms | 0 / 0 | 0,21 | 0,44 |
| 2 | gRPC | 0,16 ms | 0,23 ms | **2,28 ms** | 26,38 ms | 82,17 ms | 0 / 0 | 0,21 | 0,50 |
| 2 | REST | 0,24 ms | 0,97 ms | **20,38 ms** | 79,04 ms | 153,19 ms | 0 / 36 | 0,34 | 0,74 |

A cauda varia bastante entre execuções (REST, p99 de 1 ms na primeira e 20 ms na segunda). O p50 e o p90 ficam estáveis. Por isso, a partir da Fase 4, cada configuração é medida pelo menos duas vezes e a pior execução é a que vale.

### Onde está o limite

**Varredura com k6** (`bench/run-sync.sh phase3-sweep-<taxa> <taxa> 1m`):

| alvo | protocolo | obtidas | p99 | descartadas | CPU serviço | CPU k6 |
|---|---|---|---|---|---|---|
| 5.000 | gRPC | 4.799 | 87,28 ms | 11.681 | 1,30 | 2,53 |
| 5.000 | REST | 4.978 | 25,97 ms | 1.320 | 1,02 | 1,90 |
| 10.000 | gRPC | 7.946 | 160,37 ms | 122.526 | 1,34 | 2,93 |
| 10.000 | REST | 9.584 | 47,13 ms | 24.871 | 1,52 | 2,71 |
| 15.000 | gRPC | 8.859 | 232,00 ms | 368.140 | 1,26 | 3,00 |
| 15.000 | REST | 8.576 | 236,05 ms | 384.351 | 1,26 | 2,59 |

**Contraprova com geradores nativos** (`bench/crosscheck-native.sh "5000 10000 20000" 40s`; ghz para gRPC, com 200 workers e 8 conexões; oha com `--latency-correction` para HTTP):

| alvo | protocolo | obtidas | p50 | p90 | p99 | máx | erros |
|---|---|---|---|---|---|---|---|
| 5.000 | gRPC (ghz) | 5.000 | 0,37 ms | 2,51 ms | **22,32 ms** | 152,76 ms | 2 `UNAVAILABLE` em 199.983 |
| 5.000 | REST (oha) | 4.999 | 0,67 ms | 2,41 ms | **10,70 ms** | 40,28 ms | 0 |
| 10.000 | gRPC (ghz) | 9.963 | 3,83 ms | 16,25 ms | 45,54 ms | 196,26 ms | 28 `UNAVAILABLE` |
| 10.000 | REST (oha) | 9.999 | 0,80 ms | 3,29 ms | 168,28 ms | 341,18 ms | 0 |
| 20.000 | gRPC (ghz) | 12.427 | 4,89 ms | 14,93 ms | 42,76 ms | 205,73 ms | 84 `UNAVAILABLE` |
| 20.000 | REST (oha) | 19.940 | 247 ms | 757 ms | 1.041 ms | 1.182 ms | 0 |

O que os números mostram:

1. **A 5.000 req/s, o limite do k6 é o próprio k6.** Na mesma taxa, o k6 mede p99 de 87 ms no gRPC; os geradores nativos, de 22 ms. O k6 executa JavaScript por requisição e, no gRPC, converte JSON para protobuf por reflexão (~2,5 núcleos a 5.000 req/s). Acima de ~5.000 req/s, os números do k6 nesta máquina dizem mais sobre o gerador do que sobre o serviço.
2. **O handler não é o gargalo.** O histograma do servidor (`fraudguard_decision_seconds`, do início ao fim do handler) ficou com p99,9 ≤ 1 ms a 5.000 req/s, enquanto o cliente via dezenas de milissegundos. A espera está antes ou depois do handler: transporte, filas e agendamento.
3. **Acima de ~10.000 req/s, a latência sobe com o serviço usando 1 a 2 dos 8 núcleos.** Não é falta de CPU no serviço. Gerador e serviço disputam a máquina (os geradores usam de 2 a 3 núcleos) e há alguma fila ou contenção que este baseline não identifica. **Isso é aberto como hipótese, não como conclusão:** a Fase 7 vai investigar com async-profiler em modo wall-clock e de locks, mais JFR.
4. **Erros `UNAVAILABLE` raros no gRPC** a partir de 5.000 req/s (0,001 % a 0,017 %), só com ghz; nenhum no k6 nem no REST. Investigação na Fase 7, junto com o item 3.

### gRPC vs REST (hipótese do ADR-0001)

- **A 2.000 req/s, não há diferença que importe.** Custo de CPU igual (0,20 a 0,21 núcleo); p50 igual (0,16 ms); p99 de 1 a 20 ms nos dois, dentro da variação entre execuções. A hipótese "gRPC tem p99 menor" **não se confirmou** nessa carga.
- **Em sobrecarga, os protocolos se comportam de forma diferente.** A 20.000 req/s, o gRPC limita o throughput (12,4 mil req/s) e mantém p99 de 43 ms; o REST aceita tudo e enfileira, chegando a p99 de 1 s. A 10.000 req/s, o REST tem p50 e p90 melhores, mas cauda pior.
- A comparação justa por núcleo depende de resolver o item 3. Este ADR será revisto na Fase 7.

## Fase 4: estado no Redis

O que entrou no caminho: script Lua do cartão + leituras do cliente + listas de bloqueio (Caffeine → Redis no miss), orçamento de 5 ms e disjuntor (ADR-0002). Redis 7.4.12 no Docker Desktop (`compose.yaml`) e, para comparação, Redis 8.10.3 nativo no macOS (`redis-server --port 6380`).

### Por que Lua: as três estratégias medidas (JMH)

Comando: `./gradlew :decision-service:jmh -Pjmh.includes=RedisFetch -Pjmh.threads=<1|8>` (adicione `-Pjmh.jvmArgs=-Dredis.uri=redis://localhost:6380` para o Redis nativo). Modo `SampleTime`, 5 × 10 s após 3 × 5 s de aquecimento. Latência por decisão, em µs:

| estratégia | comandos | Docker, 1 thread p50 / p99 | Docker, 8 threads p50 / p99 | nativo, 1 thread p50 / p99 | nativo, 8 threads p50 / p99 |
|---|---|---|---|---|---|
| sequencial | 10 round-trips | 1.913 / 3.803 | 9.011 / 59.887 | 922 / 3.242 | 1.505 / 3.376 |
| pipeline (não atômico) | 10 em 1 round-trip | 253 / 563 | 1.524 / 9.503 | 122 / 260 | 353 / 813 |
| **Lua + pipeline (adotado)** | 4 em 1 round-trip | 273 / 604 | **911 / 4.040** | 127 / 277 | **268 / 725** |

- **Sequencial está fora de questão:** 7 a 10 vezes mais lento, e sozinho já gasta o orçamento de 5 ms no p99 com concorrência.
- **Lua contra pipeline puro:** com 1 thread empatam (a diferença fica no ruído). Com 8 threads, o Lua ganha (p99 de 4,0 contra 9,5 ms no Docker; 0,73 contra 0,81 ms nativo), porque manda 4 comandos em vez de 10. E só o Lua é atômico: no pipeline, outra instância pode intercalar entre o `ZADD` e a leitura da janela.
- **O Docker Desktop custa 2× no p50 e até 5× no p99** em relação ao Redis nativo na mesma máquina (o tráfego passa pela VM e pelo proxy de portas). Em produção, com Redis na mesma zona, espera-se algo próximo da coluna nativa mais o RTT da rede.

> Primeira versão do benchmark, descartada: com 1.000 cartões, cada ZSET chegava a 1.000 membros e o benchmark media o custo de somar a janela no Lua, não o acesso. A versão atual sorteia entre 10 milhões de cartões, como no tráfego real.

### Caminho síncrono com Redis, 2.000 req/s (k6)

Comando: `bench/run-sync.sh <rótulo> 2000 2m` (com `APP_ARGS=--fraudguard.redis.uri=redis://localhost:6380` para o nativo). "Degradadas" = decisões sem estado (REVIEW mínimo) por timeout, erro ou circuito aberto.

| execução | Redis | protocolo | p50 | p90 | p99 | p99.9 | descartadas | degradadas | CPU serviço |
|---|---|---|---|---|---|---|---|---|---|
| 1 | Docker | gRPC | 0,43 ms | 0,81 ms | **17,16 ms** | 46,68 ms | 0 | 2,01 % | 0,45 |
| 1 | Docker | REST | 0,44 ms | 0,92 ms | **13,71 ms** | 67,54 ms | 89 | 2,48 % | 0,45 |
| 2 | Docker | gRPC | 0,47 ms | 0,98 ms | **17,73 ms** | 135,09 ms | 570 | 4,61 % | 0,46 |
| 2 | Docker | REST | 0,46 ms | 0,88 ms | **5,56 ms** | 42,37 ms | 94 | 0,70 % | 0,47 |
| 3 | nativo | gRPC | 0,30 ms | 0,50 ms | **12,34 ms** | 34,56 ms | 66 | 1,00 % | 0,39 |
| 4 | nativo | REST | 0,31 ms | 0,41 ms | **2,75 ms** | 13,59 ms | 0 | 0,13 % | 0,35 |
| 5 (60 s, com log de GC) | nativo | gRPC | 0,30 ms | 0,46 ms | **5,92 ms** | 23,55 ms | — | 0,35 % | — |

**Meta de p99 < 30 ms: atingida em todas as execuções válidas.** O Redis acrescenta ~0,3 ms no p50 (de 0,16 para 0,43 ms no Docker). Cada execução saiu com 0 erros.

**Execuções descartadas:** durante a madrugada, o Mac entrou em *Maintenance Sleep* várias vezes (`pmset -g log`), e algumas medições de 2 min levaram de 9 a 18 min, com o k6 parado. Essas linhas não estão na tabela. O runner agora detecta isso sozinho (linha marcada como INVÁLIDA se a medição durar mais de 110 % do previsto) e roda sob `caffeinate -ims`.

### Gargalo nº 1 encontrado: pausas do G1 estouram o orçamento de 5 ms do Redis

As decisões degradadas (0,1 a 4,6 %) aconteciam **com o disjuntor fechado**, e o Redis responde em menos de 1 ms (JMH). A causa aparece no log de GC (`-Xlog:gc*`, execução 5):

```
[30,330s] GC(10) Pause Young (Normal) (G1 Evacuation Pause) 620M->65M(1024M) 33,008ms
[41,574s] GC(11) Pause Young (Normal) (G1 Evacuation Pause) 539M->80M(1024M) 20,872ms
[55,128s] GC(12) Pause Young (Normal) (G1 Evacuation Pause) 648M->93M(1024M) 29,050ms
[68,522s] GC(13) Pause Young (Normal) (G1 Evacuation Pause) 655M->104M(1024M) 30,330ms
[82,290s] GC(14) Pause Young (Normal) (G1 Evacuation Pause) 682M->111M(1024M) 13,636ms
```

- **Uma pausa young de 13 a 33 ms a cada ~13 s.** Durante a pausa, toda requisição em voo (~2.000 req/s × 30 ms ≈ 60) estoura o prazo de 5 ms do Redis e sai degradada. Também é isso que forma a cauda p99,9.
- **Alocação:** ~550 MB a cada ~13 s ≈ 42 MB/s a 2.000 req/s, ou seja, **~21 KB por decisão**. É muito para um caminho que deveria alocar pouco.
- Isso vira entrada direta para a **Fase 7** (perfil de alocação com async-profiler `-e alloc` e JMH `-prof gc`: de onde vêm os 21 KB) e para a **Fase 8** (G1 vs ZGC, onde as pausas deixam de depender do tamanho da geração jovem).

### Disjuntor: o primeiro desenho estava errado (medido)

A primeira versão abria o circuito após **5 falhas seguidas**. Sob concorrência, uma única pausa de GC produz dezenas de timeouts simultâneos e abria o circuito por 1 s inteiro: ~40 % das decisões saíram degradadas na primeira bateria. A versão atual abre por **taxa de falha ≥ 50 % numa janela de 1 s com pelo menos 50 chamadas** (`CircuitBreakerTest.burstOfConcurrentTimeoutsDoesNotOpenUnderHealthyTraffic`). Nas execuções válidas acima, o circuito não abriu nenhuma vez com o Redis saudável, e os motivos de degradação passaram a ser contados separadamente (`fraudguard_redis_total{result=timeout|error|circuit_open|no_budget|disconnected}`).

### Caffeine nas listas de bloqueio

| configuração | taxa de acerto | comandos Redis extras por decisão | REST p99 | REST degradadas |
|---|---|---|---|---|
| cache ligado (execuções 1 e 2) | 72 % (870 mil hits / 329 mil misses) | ~0,55 | 13,71 / 5,56 ms | 2,48 / 0,70 % |
| cache desligado (`blocklist-cache-size=0`) | 0 % | 2 | 17,86 ms | 4,57 % |

Com o cache, o pico de decisões degradadas cai pela metade ou mais: menos comandos por decisão significa menos comandos presos atrás de cada pausa. **A medição tem uma execução válida sem cache** (a de gRPC sem cache caiu numa suspensão da máquina) e entra de novo na bateria da Fase 8. No tráfego sintético, cada IP é quase único, por isso o acerto fica em 72 %; em produção, com IPs e dispositivos recorrentes, ele tende a ser maior.

### Resiliência (teste automatizado, não benchmark)

`RedisOutageTest` congela o container do Redis (`docker pause`: a conexão continua aberta e não responde, o pior caso). As decisões seguem em REVIEW, `degraded=true`, em menos de 25 ms cada. O circuito abre e, com ele aberto, a decisão sai em menos de 5 ms sem tocar no Redis. A lista de bloqueio em cache continua negando o dispositivo bloqueado. Ao descongelar, a chamada de teste fecha o circuito e o estado volta.

## Fase 5: caminho assíncrono (Kafka Streams, exactly_once_v2)

Topologia: velocidade em `SlidingWindows` (10 min, grace de 1 min) por cartão, geovelocidade com a última posição num state store, perfil Welford por cliente (repartição) publicado no tópico compactado `profile-updates`, e um `redis-sink` (`read_committed`, escrita versionada) no mesmo processo. Kafka 3.9.1 num nó (Docker), 12 partições.

**Método** (`bench/run-stream.sh <rótulo> 3000000 <threads>`): o tópico `transactions` é recriado e pré-carregado com 3 milhões de eventos sintéticos (100 mil cartões, 50 mil clientes; o *event time* avança como num tráfego de 2.000 tx/s). Só então o stream-processor sobe com um `application.id` novo. O throughput é medido **de fora**, pelos offsets que o grupo confirma (com EOS, offset confirmado = evento processado e saída gravada na mesma transação), até o atraso zerar, inclusive no tópico de repartição.

| execução | threads | média | primeiros 20 s | regime (2ª metade) | pico de 1 s | CPU stream-processor | CPU Kafka |
|---|---|---|---|---|---|---|---|
| 1 | 4 | **22.612 ev/s** | 36.875 | **18.907** | 65.779 | 3,78 núcleos | 1,06 |
| 2 | 4 | **24.378 ev/s** | 37.775 | **20.554** | 64.180 | 4,08 núcleos | 1,01 |
| 3 | 8 | **23.793 ev/s** | 38.328 | **18.810** | 76.998 | 4,21 núcleos | 1,16 |

**Meta (≥ 20.000 eventos/s): atingida na média, mas não em regime em 2 de 3 execuções.** Não declaro como cumprida:

- O throughput **cai à medida que o estado cresce**: ~37 mil ev/s nos primeiros 20 s, ~19 a 20,5 mil na segunda metade. Hipóteses a verificar (nada disso foi medido ainda): crescimento e compactação do RocksDB (janelas deslizantes de 100 mil cartões, perfis de 50 mil clientes), *flush* do cache de registros e custo dos commits transacionais (24 tasks, commit a cada 100 ms).
- **8 threads não rendem mais que 4.** O serviço usa ~4 de 8 núcleos, então o limite não é o paralelismo. Um gargalo que não escala com threads (I/O do RocksDB, disco, broker único) é o candidato.
- Isso entra na **Fase 7** junto com o gargalo do caminho síncrono: async-profiler no stream-processor em regime, métricas do RocksDB e comparação com cache e commit maiores, sempre medindo antes e depois.

### Exactly-once: provado por teste, não por configuração

`ExactlyOnceIT` (Testcontainers: Kafka 3.9.1 + Redis):

1. produz 10 mil transações;
2. sobe o Streams **num processo separado** e o mata com **SIGKILL** no meio do processamento (sem commit final e sem fechar a transação);
3. produz mais 10 mil enquanto ele está fora;
4. sobe outra instância **com o estado local apagado**, que restaura do changelog;
5. confere, cliente a cliente, que `n` no perfil é exatamente o número de transações produzidas e que a média bate com a soma.

O Redis, materializado pelo sink, termina com a mesma versão.

**Verificado por mutação:** com `processing.guarantee=at_least_once`, o mesmo teste falha (`cust-150`: esperado 42, obtido 43: a transação reprocessada depois do SIGKILL contou duas vezes). A primeira versão do teste usava `close(Duration.ZERO)` em vez de SIGKILL e passava **também** com at_least_once, ou seja, não provava nada. Foi descartada.

`FraudTopologyTest` (`TopologyTestDriver`, 9 testes):

- um alerta de velocidade por rajada, não um por transação;
- rajada nova depois da janela alerta de novo;
- evento atrasado dentro do grace conta, e fora do grace é descartado;
- viagem impossível SP → Lisboa;
- e-commerce e deslocamentos curtos não alertam;
- evento atrasado compara, mas não move o cartão;
- o perfil Welford bate com média e variância em duas passadas (erro relativo < 1e-9);
- só os 50 dispositivos mais recentes são mantidos.

## Fase 7: otimização guiada por perfil (parcial)

> **Estado:** os números de **alocação** abaixo são válidos (não dependem da velocidade da máquina). As medições de **latência, pausas e decisões degradadas** antes/depois ficaram pendentes: a máquina estava com 11,9 GB de swap em uso (emulador Android + Docker), com pausas de GC de até 1,7 s nas duas configurações. Serão refeitas com a máquina livre, junto com a Fase 8.

**Ferramentas** (`bench/profile-sync.sh <rótulo>`): async-profiler 4.6 (CPU a cada 1 ms e alocação, saída *collapsed* → SVG com `flamegraph.pl`), JFR (`settings=profile`, `jfr view allocation-by-site/hot-methods/gc-pauses`) e log de GC, sob 2.000 req/s gRPC. Resumo por componente: `bench/flame-breakdown.py`. Taxa de alocação a partir do log de GC: `bench/gc-summary.py`.

### Gargalo nº 1: o producer Kafka alocava ~100 KB por decisão (corrigido)

| evidência | antes |
|---|---|
| JFR, alocação por local | `Lz4BlockOutputStream.<init>`: **37 %** de toda a alocação |
| async-profiler, alocação por componente | compressão LZ4 do producer: **68 %** ([flame graph](flamegraphs/phase7-before-alloc.svg)) |
| log de GC | 236 MB/s a 2.000 req/s ≈ **121 KB por decisão**; 24 coletas/min |

**Causa:** com `linger.ms=5` e chaves espalhadas em 12 partições, cada lote tem 1 ou 2 registros, e cada lote novo com `compression.type=lz4` abre um compressor com buffers de 64 KB.

`KafkaPublishBenchmark` (`./gradlew :decision-service:jmh -Pjmh.includes=KafkaPublish -Pjmh.prof=gc`), no ritmo do serviço (~2.000 eventos/s):

| compressão | linger | alocação por evento |
|---|---|---|
| lz4 | 5 ms (antes) | **102.699 B** |
| lz4 | 50 ms | 25.093 B |
| none | 5 ms | 4.851 B |
| **none** | **50 ms (adotado)** | **1.407 B** (−98,6 %) |

O evento tem ~250 B e não ganha com compressão. O caminho é assíncrono, então 50 ms a mais de linger não afetam a resposta. A configuração ficou em `fraudguard.kafka.compression` / `linger-ms`.

**No serviço inteiro** (log de GC, mesma carga): de ~100–121 KB para **~21–38 KB por decisão**, e de ~20–24 para ~8–12 coletas por minuto ([flame graph depois](flamegraphs/phase7-after-kafka-alloc.svg)). O efeito em p99 e pausas fica pendente (ver o estado acima).

### Medido e descartado: espera no Redis

`RedisWaitBenchmark` testou o que o perfil apontou no acesso ao Redis: o coletor de latência por comando do Lettuce (ligado por padrão) e a espera com `CompletableFuture.allOf`.

| coletor de latência | espera | alocação/op |
|---|---|---|
| ligado | `allOf` (atual) | 6.509 B |
| desligado | sequencial | 5.830 B |

O ganho é de ~680 B por decisão (~0,5 % do total original), com latência igual dentro do ruído. **Não aplicado:** mudança sem retorno mensurável.

### Motor de regras: não é gargalo (ADR-0003)

`RuleEngineBenchmark`, 9 regras do default-ruleset (preencher o vetor e avaliar):

| caso | tempo | alocação |
|---|---|---|
| legítima (nenhuma regra dispara) | **165 ns** | 376 B |
| suspeita (7 regras disparam, motivos renderizados) | 666 ns | 1.712 B |

No perfil de CPU, o motor responde por 0,4 % das amostras; o orçamento de 1 ms do design.md sobra por três ordens de grandeza.

### Próximos candidatos (do perfil depois da correção)

- **Escalonamento de virtual threads:** ~28 % da CPU em pilhas só de `VirtualThread`/`ForkJoinPool` (park/unpark para esperar o Redis). É o objeto da Fase 8 (platform vs. virtual).
- **gRPC/Netty:** ~41 % da CPU e ~56 % da alocação restante. É custo do transporte, e o REST serve de controle.
- Os perfis de CPU desta fase foram tirados com a máquina sob swap e servem para proporções, não para tempos.

## Fase 10: resiliência sob carga

`bench/chaos.sh 1000`: 150 s de gRPC a 1.000 req/s (k6). Em t = 30 s o Redis congela por 20 s (`docker pause`: conexão aberta e muda, o pior caso); em t = 70 s, o Kafka congela por 40 s.

| medida | resultado |
|---|---|
| chamadas | 150.002 |
| **erros para o cliente** | **0** (descartadas: 0) |
| p99 / máximo no cliente (execução inteira) | 4,8 ms / 93,9 ms |
| Redis congelado | 870 timeouts de 5 ms, depois o disjuntor abriu: 21.165 decisões sem tocar no Redis (REVIEW mínimo, `degraded=true`) |
| Kafka congelado | 20.778 eventos foram para o spool em disco, **20.778 reenviados** com o Kafka de volta, **0 descartados** |

Os testes automatizados que cobrem a mesma tabela de degradação do design.md (§6):

| falha | teste |
|---|---|
| Redis lento ou fora | `RedisOutageTest` (decisão < 25 ms degradada, circuito abre e fecha, lista de bloqueio em cache continua valendo) |
| Kafka fora, caminho síncrono | `KafkaOutageIT` (decisões < 50 ms; os eventos chegam depois, com o event time original) e `DiskSpoolTest` |
| Kafka fora ou queda, stream | `ExactlyOnceIT` (SIGKILL no meio do processamento; contagem exata depois da restauração) |
| Postgres fora | `RuntimeRulesIT` (uma instância sobe com o banco inacessível e já serve o rule set ativo, lido do Kafka) |
