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
