# Regras em runtime: criar, versionar, ativar, shadow e rollback

Nada disso exige deploy ou restart. O formato das regras está em [rules-format.md](rules-format.md).

## Como funciona

```mermaid
sequenceDiagram
  participant A as Analista
  participant API as decision-service (API de regras)
  participant DB as TimescaleDB
  participant K as Kafka (rule-set-changes, compactado)
  participant I as Todas as instâncias

  A->>API: POST /v1/rules (JSON da regra)
  API->>API: RuleParser valida (400 com o caminho de cada erro)
  API->>DB: INSERT rules (id, versão nova)
  A->>API: POST /v1/rule-sets (limiares + [id, versão])
  API->>API: compila o snapshot completo (valida o conjunto)
  API->>DB: INSERT rule_sets (snapshot imutável, DRAFT)
  A->>API: POST /v1/rule-sets/{v}/activate
  API->>DB: transação: status + trilha
  API->>K: publica o snapshot (chave "active") e espera o ack
  API->>DB: commit
  K-->>I: cada instância compila e troca a AtomicReference
```

- **Versões imutáveis.** Editar uma regra cria a versão N+1. Um rule set é um snapshot com as definições completas, não referências: o que foi ativado é exatamente o que roda.
- **Troca atômica.** Ativo e shadow ficam num único objeto imutável. Uma requisição usa o par antigo inteiro ou o novo inteiro.
- **Instância nova** lê o tópico compactado desde o início e começa com o ativo, sem consultar o banco (`RuntimeRulesIT`, inclusive com o banco inacessível).
- **Snapshot inválido no tópico** é registrado e ignorado: a instância continua com o anterior.
- **Banco fora:** as decisões seguem (as regras estão em memória e no Kafka); só a API de regras responde 503.

## Autenticação

A API fica desligada (404) até `fraudguard.admin.token` ser configurado. Toda chamada leva `Authorization: Bearer <token>`, comparado em tempo constante. Toda escrita leva `X-Actor`, que vai para a trilha de ativações.

```bash
export TOKEN=...   # em produção, de um secret
H=(-H "Authorization: Bearer $TOKEN" -H "X-Actor: ana@risco" -H "Content-Type: application/json")
```

## Passo a passo

**1. Criar uma regra** (a versão é atribuída pelo servidor):

```bash
curl -s "${H[@]}" localhost:8080/v1/rules -d '{
  "id": "mid-amount",
  "description": "Valor acima de 1.000",
  "when": { "gt": [ { "f": "tx.amount" }, { "v": 1000 } ] },
  "then": { "points": 300, "reason": "valor {tx.amount} acima de 1000" }
}'
# → {"id":"mid-amount","version":1}
```

Uma regra inválida (por exemplo, `gt` sobre um país e 5.000 pontos) volta com **todos** os erros, cada um com o caminho JSON (mensagens reais do `RuleParser`):

```json
{"status":400,"detail":"regra inválida","problems":[
  {"path":"$.when.gt","message":"tipos incompatíveis: gt sobre tx.country (STRING)"},
  {"path":"$.then.points","message":"inteiro entre 0 e 1000"}]}
```

**2. Montar um rule set** (sem `version` numa regra, vale a mais recente, que fica fixada no snapshot):

```bash
curl -s "${H[@]}" localhost:8080/v1/rule-sets -d '{
  "thresholds": { "review": 400, "deny": 700 },
  "rules": [ { "id": "blocked-device" }, { "id": "velocity-card-10m" }, { "id": "mid-amount", "version": 1 } ]
}'
# → {"version":3,"rules":[...]}
```

**3. Testar em shadow antes de ativar.** O shadow é avaliado em toda transação, com as mesmas features, e não muda a resposta. A decisão dele vai no evento do Kafka (`TransactionEvent.shadow`) e na métrica `fraudguard_shadow_total{active,shadow}`.

```bash
curl -s "${H[@]}" -X POST localhost:8080/v1/rule-sets/3/shadow
```

Com tráfego rotulado, `SHADOW=bench/rules/<variante>.json bench/run-quality.sh` mede precisão e recall do shadow contra o ativo nas mesmas transações (exemplo em [rule-quality.md](rule-quality.md#shadow)).

**4. Ativar** (se era o shadow, ele é promovido e o shadow é desligado):

```bash
curl -s "${H[@]}" -X POST localhost:8080/v1/rule-sets/3/activate
curl -s -H "Authorization: Bearer $TOKEN" localhost:8080/v1/rule-sets/current   # {"active":3,"shadow":null}
```

**5. Rollback** (volta para a versão ativa anterior; o próprio rollback entra na trilha):

```bash
curl -s "${H[@]}" -X POST localhost:8080/v1/rule-sets/rollback
curl -s -H "Authorization: Bearer $TOKEN" localhost:8080/v1/rule-sets/activations
```

**Desligar o shadow:** `curl -s "${H[@]}" -X DELETE localhost:8080/v1/rule-sets/shadow`

## Endpoints

| Método e caminho | O que faz |
|---|---|
| `POST /v1/rules` | nova versão de uma regra |
| `GET /v1/rules/{id}` | última definição e lista de versões |
| `POST /v1/rule-sets` | novo snapshot (DRAFT) |
| `GET /v1/rule-sets/{v}` | snapshot e status |
| `POST /v1/rule-sets/{v}/activate` | ativa (todas as instâncias) |
| `POST /v1/rule-sets/{v}/shadow` | põe em shadow |
| `DELETE /v1/rule-sets/shadow` | desliga o shadow |
| `POST /v1/rule-sets/rollback` | reativa a versão ativa anterior |
| `GET /v1/rule-sets/current` | o que **esta** instância avalia agora |
| `GET /v1/rule-sets/activations` | trilha: quem, o quê, quando |

## Limites conhecidos

- Se o commit no banco falhar **depois** da publicação no Kafka, as instâncias servem a versão nova e a trilha não registra (comentário `shortcut:` em `RuleStore.activate`). Um outbox transacional resolveria. O volume de ativações não justifica agora.
- O stream-processor ainda usa limiares fixos de configuração (velocidade > 5 em 10 min, 900 km/h), não o rule set do tópico. As regras deste documento valem para a decisão síncrona.
