# FraudGuard

Motor antifraude em tempo real: decide **APPROVE / REVIEW / DENY** com score de 0 a 1000 e motivos, em uma chamada síncrona (gRPC ou REST), enquanto um caminho assíncrono (Kafka Streams, exactly-once) aprende perfis e detecta padrões no tempo. As regras mudam em runtime, com versão, shadow e rollback.

O projeto existe para **provar desempenho com números**. Toda afirmação de performance tem um benchmark reproduzível em [docs/performance.md](docs/performance.md), inclusive as que não se confirmaram.

## Arquitetura

```mermaid
flowchart LR
  C["Cliente (PSP)"] -- "gRPC / REST" --> D["decision-service<br/>virtual threads · motor de regras · shadow"]
  D <-- "1 ida e volta: Lua + pipeline (5 ms, disjuntor)" --> R[("Redis")]
  D -- "transação + decisão (assíncrono, spool se cair)" --> K[["Kafka"]]
  K --> S["stream-processor<br/>janelas deslizantes · geovelocidade · perfil Welford · EOS v2"]
  S -- "perfis versionados, flags" --> R
  A["Analista"] -- "API de regras (token)" --> D
  D -- "versões imutáveis" --> P[("TimescaleDB")]
  D -- "snapshot (tópico compactado)" --> K
  K -- "hot reload" --> D
```

| Módulo | O que é |
|---|---|
| `rules-engine` | Motor puro: JSON → AST tipada → closures, lógica de três valores. Sem Spring e sem I/O. |
| `contracts` | `.proto` canônico: API síncrona e eventos dos tópicos |
| `decision-service` | gRPC + REST, estado no Redis, publicação no Kafka com spool em disco, API de regras, shadow |
| `stream-processor` | Kafka Streams (exactly_once_v2) + sink idempotente para o Redis |
| `traffic-generator` | Carga sintética, fraudes rotuladas, matriz de confusão |

Detalhes em [docs/design.md](docs/design.md). Decisões:

- [ADR-0001](docs/adr/0001-grpc-vs-rest.md): gRPC vs REST;
- [ADR-0002](docs/adr/0002-state-location.md): onde fica o estado;
- [ADR-0003](docs/adr/0003-own-engine-vs-drools.md): motor próprio vs Drools;
- [ADR-0004](docs/adr/0004-virtual-threads.md): virtual threads;
- [ADR-0005](docs/adr/0005-gc.md): GC.

## Resultados (Apple M1 Pro, gerador e serviço na mesma máquina)

| Meta | Resultado | Onde |
|---|---|---|
| p99 < 30 ms a 2.000 req/s | **atingida**: 1 a 20 ms sem Redis; 3 a 18 ms com Redis, em todas as execuções válidas | performance.md, Fases 3 e 4 |
| stream ≥ 20.000 eventos/s | **na média sim** (22,6 a 24,4 mil); **em regime, limítrofe** (18,8 a 20,6 mil), investigação aberta | performance.md, Fase 5 |
| exactly-once | **provado**: o processo é morto com SIGKILL no meio, e a contagem por cliente bate exatamente. O teste falha com at_least_once | `ExactlyOnceIT` |
| Redis fora não derruba o endpoint | **provado**: REVIEW sem estado dentro do orçamento; caos com 150 mil chamadas e 0 erros | `RedisOutageTest`, `bench/chaos.sh` |
| regra nova sem restart | **provado**, com shadow, promoção, rollback e instância nova subindo com o banco fora | `RuntimeRulesIT` |
| precisão/recall por regra | DENY com 96,8 % de precisão e 0,02 % de falso positivo; toda fraude sinalizada pelo síncrono ou pelo stream | [docs/rule-quality.md](docs/rule-quality.md) |
| otimização guiada por perfil | alocação por decisão de ~100–121 KB para ~21–38 KB (producer Kafka). O efeito em latência e a comparação virtual × platform e G1 × ZGC estão **pendentes**: a máquina estava com swap e invalidava as medições | performance.md, Fase 7; ADR-0004/0005 |

## Rodar

Requisitos: JDK 21, Docker, [k6](https://k6.io) (`brew install k6`).

```bash
docker compose up -d --wait                       # Redis, Kafka, TimescaleDB
./gradlew build                                   # 85 testes (Testcontainers sobe o que precisa)

java -jar stream-processor/build/libs/stream-processor.jar &
java -jar decision-service/build/libs/decision-service.jar --fraudguard.admin.token=troque-me &

curl -s localhost:8080/v1/decisions -H 'Content-Type: application/json' -d "{
  \"txId\":\"t1\",\"cardId\":\"c1\",\"customerId\":\"u1\",\"amountMinor\":650000,
  \"eventTimeMs\":$(date +%s)000,\"channel\":\"ECOMMERCE\",\"deviceId\":\"d1\"}"
# {"outcome":"APPROVE","score":300,"reasons":[{"ruleId":"high-amount","message":"valor alto: 6500",...}],...}
```

gRPC na porta 9090 (`grpcurl -plaintext -d '{...}' localhost:9090 fraudguard.v1.DecisionService/Evaluate`).

Dashboards: `docker compose --profile observability up -d` sobe o Grafana em http://localhost:3000, com o dashboard **FraudGuard** (latência, decisões degradadas, disjuntor, shadow, spool, GC, throughput e atraso do stream) e o Prometheus em http://localhost:9091.

## Criar uma regra em runtime

```bash
H=(-H "Authorization: Bearer troque-me" -H "X-Actor: ana@risco" -H "Content-Type: application/json")
curl -s "${H[@]}" localhost:8080/v1/rules -d '{"id":"mid-amount","when":{"gt":[{"f":"tx.amount"},{"v":1000}]},
  "then":{"points":300,"reason":"valor {tx.amount} acima de 1000"}}'                 # → versão 1
curl -s "${H[@]}" localhost:8080/v1/rule-sets -d '{"thresholds":{"review":400,"deny":700},
  "rules":[{"id":"mid-amount"}]}'                                                   # → rule set v1
curl -s "${H[@]}" -X POST localhost:8080/v1/rule-sets/1/shadow    # avalia sem afetar a resposta
curl -s "${H[@]}" -X POST localhost:8080/v1/rule-sets/1/activate  # todas as instâncias, sem restart
curl -s "${H[@]}" -X POST localhost:8080/v1/rule-sets/rollback
```

Guia completo, com o formato e os endpoints: [docs/runtime-rules.md](docs/runtime-rules.md). Formato das regras: [docs/rules-format.md](docs/rules-format.md).

## Benchmarks (um comando cada)

| Comando | Mede |
|---|---|
| `bench/run-sync.sh <rótulo> [req/s] [duração]` | caminho síncrono, gRPC e REST, k6 em taxa constante; detecta máquina suspensa |
| `./gradlew :decision-service:jmh [-Pjmh.includes=X] [-Pjmh.prof=gc]` | JMH: motor de regras, estratégias de Redis, producer Kafka |
| `bench/run-stream.sh <rótulo> [eventos] [threads]` | throughput do Kafka Streams (offsets confirmados com EOS) |
| `bench/run-quality.sh` (`SHADOW=bench/rules/x.json` opcional) | qualidade das regras com fraudes rotuladas, inclusive o shadow |
| `bench/profile-sync.sh <rótulo>` | async-profiler (CPU e alocação → SVG) + JFR + log de GC |
| `bench/chaos.sh` | carga com Redis e Kafka congelados no meio |
| `bench/run-matrix.sh` | Fase 8: virtual × platform threads, G1 × ZGC |
| `bench/crosscheck-native.sh` | contraprova do limite do k6 com ghz e oha |

Antes de medir latência: máquina ligada na tomada, sem outros processos pesados e **sem swap ativo** (`sysctl vm.swapusage`). Os motivos estão em performance.md.

## Pendências conhecidas

- Fase 7 (latência antes/depois) e Fase 8 (matriz de threads e GC): o código e os scripts estão prontos, falta medir com a máquina livre.
- Throughput do stream em regime abaixo de 20 mil eventos/s em 2 de 3 execuções: ainda sem diagnóstico.
- O stream-processor usa limiares fixos de configuração, não o rule set do tópico.
- Log de decisões em hypertable (design.md §4): não implementado. Hoje o histórico de decisões fica no tópico `transactions`.
