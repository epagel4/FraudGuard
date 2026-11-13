# Formato das regras

> Aprovado em 2026-11-12 (Q1). Implementado no módulo `rules-engine` (Fase 2).

## Recomendação: JSON com condição em árvore (AST) sobre um catálogo fechado de features

| Critério | JSON + AST (proposta) | DSL textual (`when velocity(card,10m) > 5 then …`) |
|---|---|---|
| Segurança | só operadores e features do catálogo; não há como chamar código arbitrário nem montar um laço sem fim | depende de um parser correto; erro de gramática vira risco |
| Custo de avaliação | **limitado e previsível**: profundidade e número de nós máximos validados no cadastro | idem, mas só depois de parsear |
| Validação no cadastro | JSON Schema + checagem de tipos das features → 400 com o caminho exato do erro | mensagens de erro de parser são piores |
| Editor ou UI futura | um formulário monta o JSON direto | precisa gerar texto |
| Diff entre versões | estrutural (`jsonb` no Postgres) | textual |
| Legibilidade humana | mais verbosa | **melhor** |
| Código a escrever | interpretador (compila a AST em closures) | parser + o mesmo interpretador |

A DSL lê melhor, mas acrescenta um parser e uma gramática a manter sem melhorar nada que as metas medem: segurança, latência e versionamento. Com JSON, a parte que interessa ao portfólio fica no **compilador da AST**, que transforma a árvore em `Predicate<EvaluationContext>` pré-resolvido (sem `Map` nem reflexão no caminho quente), e no **benchmark JMH** dele.

> Se você preferir DSL, o mesmo catálogo e o mesmo compilador servem: a DSL viraria só um front-end que gera a mesma AST.

## Estrutura

```jsonc
{
  "id": "velocity-card-5m",          // estável entre versões; a versão é atribuída pelo servidor
  "description": "…",
  "when": { /* condição: AST */ },
  "then": {
    "points": 350,                  // soma no score (0..1000, com teto)
    "outcome": "REVIEW",            // opcional: piso mínimo da decisão quando a regra dispara
    "reason": "…{feature}…"         // mensagem com interpolação de features
  },
  "requires": ["redis"]             // opcional: o motor já infere "redis" quando a regra usa feature com estado
}
```

**Condição (AST):**

- lógicos: `all`, `any`, `not`;
- comparações: `gt`, `gte`, `lt`, `lte`, `eq`, `in`, `between`.

Cada nó compara uma **feature** (`"f": "nome"`) com um valor literal (`"v"`) ou com outra feature.

**Catálogo de features (inicial):**

| Feature | Tipo | Origem |
|---|---|---|
| `tx.amount` (em unidade da moeda), `tx.mcc`, `tx.country`, `tx.channel`, `tx.hour` | número/texto | a própria transação |
| `card.count(window)`, `card.amount_sum(window)` | número | Redis, contador quente (inclui a transação atual) |
| `card.geo_speed_kmh`, `card.km_from_last`, `card.minutes_since_last` | número | Redis, última localização |
| `customer.amount_zscore`, `customer.tx_count` | número | perfil (Welford), materializado pelo stream |
| `device.is_new`, `device.blocked`, `ip.blocked` | booleano | Redis e listas locais |
| `card.flagged` | booleano | alerta vindo do assíncrono |

**Decisão do rule set**, com limiares versionados junto com as regras:

```jsonc
{ "thresholds": { "review": 400, "deny": 700 }, "rules": [ … ] }
```

O score é a soma dos `points` das regras que dispararam, com teto de 1000. A decisão sai dos limiares; um `outcome` de piso numa regra pode elevá-la (por exemplo, lista de bloqueio → DENY direto). Os motivos vêm ordenados por pontos.

## Três exemplos

### 1. Velocidade: mais de 5 transações do mesmo cartão em 10 minutos

```json
{
  "id": "velocity-card-10m",
  "description": "Rajada de transações no mesmo cartão",
  "when": { "gt": [ { "f": "card.count", "window": "PT10M" }, { "v": 5 } ] },
  "then": { "points": 350, "reason": "{card.count} transações do cartão em 10 min" },
  "requires": ["redis"]
}
```

### 2. Geovelocidade: deslocamento fisicamente impossível desde a transação anterior

```json
{
  "id": "impossible-travel",
  "description": "Duas compras presenciais a uma velocidade acima de avião comercial",
  "when": {
    "all": [
      { "gt":  [ { "f": "card.geo_speed_kmh" }, { "v": 900 } ] },
      { "gt":  [ { "f": "card.km_from_last" }, { "v": 100 } ] },
      { "in":  [ { "f": "tx.channel" }, { "v": ["POS", "ATM"] } ] }
    ]
  },
  "then": {
    "points": 600,
    "outcome": "REVIEW",
    "reason": "{card.km_from_last} km em {card.minutes_since_last} min ({card.geo_speed_kmh} km/h)"
  },
  "requires": ["redis"]
}
```

O limite de 100 km evita falso positivo por imprecisão de geolocalização em transações muito próximas.

### 3. Dispositivo novo + valor alto, ou valor anômalo para o cliente

```json
{
  "id": "new-device-high-value",
  "description": "Valor fora do padrão do cliente em dispositivo nunca visto",
  "when": {
    "all": [
      { "eq": [ { "f": "device.is_new" }, { "v": true } ] },
      { "any": [
        { "gt": [ { "f": "tx.amount" }, { "v": 2000 } ] },
        { "gt": [ { "f": "customer.amount_zscore" }, { "v": 3.0 } ] }
      ] }
    ]
  },
  "then": {
    "points": 450,
    "reason": "dispositivo novo e valor {tx.amount} ({customer.amount_zscore} desvios da média)"
  },
  "requires": ["redis"]
}
```

O `customer.amount_zscore` só é calculado com histórico suficiente (n ≥ 10). Abaixo disso, a feature é `null`, e comparação com `null` é sempre falsa: cliente novo não é punido por não ter histórico.

## Garantias que o interpretador vai provar (Fase 2)

- **Validação no cadastro:** feature desconhecida, tipo incompatível (`gt` sobre texto), janela fora do intervalo permitido, profundidade acima de 8 ou mais de 64 nós → a regra é recusada, com o caminho JSON do erro.
- **Determinismo:** as mesmas features sempre dão a mesma decisão. Testes de propriedade (jqwik) cobrem isso.
- **Comparação com `null`** é sempre falsa; `not(null)` também é falsa, e nunca vira verdadeira por engano.
- **Modo degradado:** regras que usam alguma feature com estado (marcadas no catálogo), ou que declaram `requires: ["redis"]`, são puladas sem exceção quando não há estado, e a decisão mínima passa a ser REVIEW.
- **Monotonicidade do score:** acrescentar uma regra que dispara nunca diminui o score. Também verificado por teste de propriedade.

## Implementação (módulo `rules-engine`)

| Peça | Arquivo | O que faz |
|---|---|---|
| Catálogo | `FeatureCatalog` | features permitidas, tipo, se têm estado e se exigem janela |
| Parser e validador | `RuleParser` | JSON → AST tipada; acumula todos os problemas com o caminho JSON; limites de profundidade (8), de nós (64), de regras (500) e de tamanho de lista (256) |
| Compilador | `RuleCompiler` | AST → closures `Cond` com índices de array fixos; lógica de três valores (Kleene) |
| Avaliador | `CompiledRuleSet.evaluate` | soma, teto, limiares, pisos e motivos ordenados; modos `FULL` e `STATELESS` |

| Teste | Prova |
|---|---|
| `DocsExamplesTest` | os 3 exemplos **deste arquivo** são extraídos do Markdown, compilados e avaliados em cenários; documentação inválida quebra o build |
| `RuleValidationTest` | 22 entradas inválidas (em tabela) recusadas com caminho e mensagem exatos; todos os erros reportados de uma vez; limites de custo |
| `EvaluationTest` | teto do score, limiares, pisos, ordem dos motivos, modo degradado, operadores de todos os tipos |
| `RuleEngineProperties` (jqwik) | o compilador equivale a um interpretador de referência ingênuo em ASTs aleatórias com valores desconhecidos (2.000 casos); dupla negação; De Morgan; determinismo; score em [0, 1000]; monotonicidade (regra a mais nunca reduz score nem decisão); modo degradado como subconjunto, nunca APPROVE |

As propriedades foram verificadas por mutação: quebrar o `not` (desconhecido virando falso) ou o `all` (desconhecido virando verdadeiro) faz duas propriedades falharem.
