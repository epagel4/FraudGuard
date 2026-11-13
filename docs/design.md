# FraudGuard: design (Fase 1)

- **Data:** 2026-11-12
- **Status:** aprovado em 2026-11-12

FraudGuard avalia transações de cartão e devolve **APPROVE / REVIEW / DENY**, com um score de 0 a 1000 e os motivos. Há dois caminhos, com contratos de latência diferentes:

| Caminho | Pergunta que responde | Contrato |
|---|---|---|
| **Síncrono** (gRPC/REST) | "Autorizo esta transação agora?" | p99 < 30 ms a 2.000 req/s |
| **Assíncrono** (Kafka Streams) | "O que os padrões no tempo dizem sobre este cartão/cliente?" | ≥ 20.000 eventos/s, exactly-once |

O caminho síncrono **nunca espera** o assíncrono. O assíncrono mantém estado (perfis, alertas) que o síncrono **lê**. A Fase 10 testa os dois caminhos sob falha.

---

## 1. Componentes

```mermaid
flowchart LR
  subgraph clientes
    PSP["Adquirente / PSP"]
    GEN["traffic-generator<br/>(fraudes injetadas + rótulos)"]
    OPS["Analista de risco"]
  end

  subgraph fraudguard["FraudGuard"]
    DS["decision-service<br/>gRPC + REST · virtual threads<br/>motor de regras · shadow"]
    SP["stream-processor<br/>Kafka Streams · EOS v2"]
    ADM["rules API<br/>(no decision-service)"]
  end

  subgraph dados
    R[("Redis<br/>contadores quentes · perfis materializados<br/>listas de bloqueio")]
    K[["Kafka<br/>transactions · fraud-alerts<br/>profile-updates · rule-set-changes"]]
    PG[("TimescaleDB<br/>regras versionadas · log de decisões<br/>rótulos")]
  end

  PSP -- "Evaluate (gRPC) / POST /v1/decisions" --> DS
  GEN -- carga --> DS
  OPS -- "CRUD, ativar, rollback, shadow" --> ADM
  DS <-- "1 ida e volta (Lua)" --> R
  DS -- "transação + decisão (assíncrono)" --> K
  K --> SP
  SP -- "perfis, flags (idempotente)" --> R
  SP -- alertas --> K
  ADM --> PG
  ADM -- "versão ativa (tópico compactado)" --> K
  K -- "hot reload de regras" --> DS
  K -- "hot reload de regras" --> SP
  DS -- "log de decisões (batch)" --> PG
```

| Componente | Responsabilidade | Por quê separado |
|---|---|---|
| `decision-service` | API síncrona, motor de regras, modo shadow e API de administração de regras | É o caminho de latência; escala horizontalmente sem estado local, exceto caches |
| `stream-processor` | Janelas, perfis incrementais, alertas assíncronos | Escala por partição; tem estado (RocksDB) e ciclo de deploy próprios |
| `traffic-generator` | Tráfego sintético rotulado, com fraudes injetadas | Mede precisão e recall (Fase 6) e gera a carga dos benchmarks |

---

## 2. Fluxo síncrono

```mermaid
sequenceDiagram
  autonumber
  participant C as Cliente (gRPC/REST)
  participant D as decision-service (virtual thread)
  participant L as Caffeine (local)
  participant R as Redis
  participant E as Motor de regras
  participant K as Kafka (producer)

  C->>D: Evaluate(tx) · deadline do cliente
  D->>L: regras compiladas (AtomicReference) e listas de bloqueio
  D->>R: EVALSHA fg_features(card, customer, device, ip, ts, geo, amount)<br/>1 ida e volta: atualiza a janela de velocidade, lê a última localização,<br/>o perfil (média/desvio), os dispositivos conhecidos e as flags
  alt Redis responde dentro do orçamento (5 ms)
    R-->>D: features
  else timeout / circuito aberto
    D->>D: só regras sem estado, decisão mínima REVIEW, degraded=true
  end
  D->>E: avaliar(tx, features) — função pura, sem I/O
  E-->>D: score, ação, motivos
  D-->>C: APPROVE / REVIEW / DENY · score · motivos
  par fora do caminho de latência
    D->>E: avaliar com o ruleset SHADOW (mesmas features; inline, < 1 µs, Fase 7)
    D->>K: send(transactions, key=cardId, tx + decisão + shadow) acks=all, idempotente
  end
```

Orçamento de latência (alvo p99 de 30 ms; as medições vêm na Fase 3):

| Etapa | Orçamento | Observação |
|---|---|---|
| Rede e deserialização (gRPC/protobuf ou JSON) | ≤ 3 ms | medido separadamente por protocolo (ADR-0001) |
| Features no Redis (1 round-trip, script Lua) | ≤ 5 ms (timeout duro) | uma ida e volta por decisão, nunca N |
| Avaliação das regras | ≤ 1 ms | interpretador sem alocação no caminho quente (JMH, Fase 7) |
| Folga para GC, agendamento e cauda | resto | G1 vs ZGC na Fase 8 |

Regras do caminho síncrono:

- **Nenhuma chamada bloqueante sem timeout.** Cada dependência tem um deadline menor que o do cliente.
- **Kafka não está no caminho da resposta.** O `send` é assíncrono. A falta do Kafka é tratada na Fase 10 (ver Q4).
- **O shadow não afeta a resposta.** Roda depois de responder, com as mesmas features, e só gera métricas e log.

## 3. Fluxo assíncrono

```mermaid
flowchart TB
  T[["transactions<br/>key=cardId · 12 partições"]] --> V["velocidade<br/>SlidingWindows por cartão"]
  T --> G["geovelocidade<br/>KeyValueStore: última posição por cartão"]
  T --> RK["repartição<br/>key=customerId"]
  RK --> P["perfil incremental<br/>Welford: n, média, M2 · dispositivos"]
  V -- "> N em X min" --> A[["fraud-alerts"]]
  G -- "velocidade > 900 km/h" --> A
  P --> PU[["profile-updates<br/>compactado, key=customerId"]]
  A --> RS["redis-sink<br/>flag 'card:under_review'"]
  PU --> RS2["redis-sink<br/>perfil materializado"]
  A --> DB[("TimescaleDB<br/>alertas")]
```

- **exactly-once:** `processing.guarantee=exactly_once_v2`. Leitura, estado (changelog) e escrita nos tópicos de saída na mesma transação Kafka.
- **Redis fica fora da transação Kafka.** Por isso a escrita no Redis é **idempotente e versionada**: cada perfil carrega o offset ou a versão de origem, e um script Lua só grava se a versão for maior. Replays depois de uma falha não regridem o estado (ADR-0002).
- **Relógio:** as janelas usam o *event time* da transação (`timestamp` do evento), com tolerância a atraso (grace) configurável.

## 4. Modelo de dados

### Transação (protobuf, o contrato canônico; o JSON do REST espelha o mesmo formato)

```protobuf
message Transaction {
  string tx_id = 1;          // UUID, chave de idempotência
  string card_id = 2;        // token do cartão, nunca o PAN
  string customer_id = 3;
  string merchant_id = 4;
  int32  mcc = 5;
  int64  amount_minor = 6;   // centavos: nada de double para dinheiro
  string currency = 7;       // ISO 4217
  int64  event_time_ms = 8;
  double lat = 9;
  double lon = 10;
  string country = 11;       // ISO 3166-1 alpha-2
  string device_id = 12;
  string ip = 13;
  Channel channel = 14;      // POS, ECOMMERCE, ATM
}

message Decision {
  string tx_id = 1;
  Outcome outcome = 2;       // APPROVE, REVIEW, DENY
  int32 score = 3;           // 0..1000
  repeated Reason reasons = 4;
  int64 rule_set_version = 5;
  bool degraded = 6;         // decidido sem estado (Redis indisponível)
  int32 evaluation_micros = 7;
}

message Reason { string rule_id = 1; int32 rule_version = 2; int32 points = 3; string message = 4; }
```

### Postgres / TimescaleDB

| Tabela | Conteúdo | Notas |
|---|---|---|
| `rules` | `id`, `version`, `definition jsonb`, `created_by`, `created_at` | **Imutável**: editar uma regra cria uma versão nova |
| `rule_sets` | `version`, `rule_refs` (id + versão), `thresholds`, `status` (DRAFT/ACTIVE/SHADOW/RETIRED), `activated_at`, `activated_by` | O snapshot imutável é o que o motor carrega; rollback = reativar um snapshot anterior |
| `rule_set_activations` | histórico de quem ativou, desativou ou fez rollback, e quando | Auditoria das mudanças de regra |
| `decisions` (hypertable) | `ts`, `tx_id`, `outcome`, `score`, `hits jsonb`, `shadow_outcome`, `shadow_score`, `degraded`, `latency_us` | Escrita em lote, fora do caminho síncrono; retenção por chunk |
| `labels` | `tx_id`, `is_fraud`, `fraud_type` | Verdade do gerador sintético, base da matriz de confusão |
| `fraud_alerts` (hypertable) | alertas do stream | Para os dashboards e a análise |

### Redis (as chaves usam o cartão ou o cliente como *hash tag*, para a mesma entidade cair no mesmo slot de um cluster)

| Chave | Tipo | Escrita por | Uso |
|---|---|---|---|
| `{c:<card>}:vel` | ZSET de timestamps (ou buckets por minuto) | caminho síncrono (Lua, atômico) | velocidade com a transação atual incluída |
| `{c:<card>}:loc` | HASH lat, lon, ts | caminho síncrono (Lua) | geovelocidade no caminho síncrono |
| `{c:<card>}:flag` | STRING com TTL | stream (alerta) | "cartão sob revisão" vindo do assíncrono |
| `{u:<customer>}:prof` | HASH n, mean, m2, ver | stream (idempotente por versão) | z-score do valor |
| `{u:<customer>}:dev` | SET | stream | dispositivo novo |
| `bl:device`, `bl:ip` | SET (ou Bloom, se crescer) | rules API | listas de bloqueio; também espelhadas no Caffeine |

### Tópicos Kafka

| Tópico | Chave | Retenção | Produtor → consumidor |
|---|---|---|---|
| `transactions` | `card_id` | 7 d | decision-service → stream-processor |
| `fraud-alerts` | `card_id` | 30 d | stream-processor → redis-sink (flag `{c:<card>}:flag`, TTL 24 h), TimescaleDB |
| `profile-updates` | `customer_id` | compactado | stream-processor → redis-sink |
| `rule-set-changes` | `"active"` / `"shadow"` | compactado | rules API → todas as instâncias (hot reload) |

## 5. Regras sem deploy (implementado na Fase 9: [runtime-rules.md](runtime-rules.md))

1. O analista cria ou edita regras por `/v1/rules`, sempre como versão nova e imutável, e monta um **rule set** (snapshot).
2. Ativa o rule set como `SHADOW` ou `ACTIVE`. A API grava no Postgres e publica a versão no tópico compactado `rule-set-changes`.
3. Cada instância do decision-service e do stream-processor consome o tópico, **compila** o snapshot e troca a referência atômica (`AtomicReference<CompiledRuleSet>`). A troca é atômica: uma requisição usa o rule set antigo inteiro ou o novo inteiro, nunca uma mistura.
4. Rollback = reativar o snapshot anterior. É o mesmo caminho, só que sem compilar nada novo no banco.

O tópico compactado faz uma instância nova, ou reiniciada, começar já com o rule set ativo, sem consultar o banco.

## 6. Degradação

| Falha | Comportamento | Fase |
|---|---|---|
| Redis lento ou fora | Timeout de 5 ms mais circuit breaker (taxa de falha em janela). Decide **só com regras sem estado** (listas locais, valor absoluto, país), devolve `degraded=true` e no mínimo **REVIEW**. Nunca trava (`RedisOutageTest`, `bench/chaos.sh`) | 4, 10 |
| Kafka fora (caminho síncrono) | A decisão continua; o evento vai para um spool local em disco, limitado, e é reenviado com o event time original (`KafkaOutageIT`) | 10 |
| Kafka fora (stream) | O Streams para e retoma do último commit (EOS), sem perder nem duplicar | 5, 10 |
| Postgres fora | Decisões seguem com o rule set em memória; o log de decisões acumula em buffer; a API de regras responde 503 | 10 |

## 7. Como a performance vai ser medida (antecipando a Fase 3)

- **Carga:** k6, que fala gRPC e HTTP com o mesmo script, em taxa constante (`constant-arrival-rate`). Medir em taxa fixa evita o *coordinated omission*, que faria a cauda parecer melhor do que é. Gatling fica como alternativa, se você preferir.
- **Latência:** histogramas HDR nos dois lados (k6 e Micrometer/Prometheus), com p50, p90, p99, p99.9 e máximo.
- **Hardware, registrado em cada resultado:** Apple M1 Pro (6 núcleos de performance + 2 de eficiência), 16 GB de RAM, macOS 27.2; Docker Desktop com 8 vCPUs e 8 GB.
- **Limite honesto:** gerador, aplicação, Kafka, Redis e Postgres disputam as mesmas 8 CPUs. Cada resultado vai dizer onde cada processo rodou e quantos núcleos ficaram para cada um. Se uma meta não for atingida por saturação da máquina, o relatório mostra isso com números (uso de CPU por processo), conforme o critério de aceite.

## 8. Decisões da Fase 1 (aprovadas em 2026-11-12)

| # | Questão | Decisão |
|---|---|---|
| Q1 | Formato das regras | JSON com condição em AST sobre um catálogo fechado de features ([rules-format.md](rules-format.md)) |
| Q2 | Pontuação | soma dos pontos das regras disparadas (teto de 1000); limiares do rule set (REVIEW ≥ 400, DENY ≥ 700); uma regra pode impor decisão mínima |
| Q3 | Banco | TimescaleDB (log de decisões e alertas em hypertables, com retenção) |
| Q4 | Kafka fora, caminho síncrono | a decisão segue; o evento vai para um buffer local em disco, limitado, descarregado quando o Kafka volta; métrica e alerta se lotar |
| Q5 | Ferramenta de carga | k6 em taxa constante (`constant-arrival-rate`), com o mesmo script para gRPC e REST |
