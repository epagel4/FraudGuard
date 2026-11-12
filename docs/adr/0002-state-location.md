# ADR-0002: onde fica o estado: Redis no caminho síncrono, state store no assíncrono

- **Status:** Aceito
- **Data:** 2026-11-12

## Contexto

As regras dependem de estado por cartão e por cliente, mas cada tipo de estado tem exigências diferentes:

| Estado | Precisa incluir a transação atual? | Frequência de escrita | Tolerância a atraso |
|---|---|---|---|
| Velocidade (N transações em X min) | **sim**: o 6º pagamento em 2 min é o que deve ser barrado | toda transação | nenhuma |
| Última localização (geovelocidade) | **sim**: a comparação é com a transação anterior | toda transação | nenhuma |
| Perfil (média e desvio do valor) | não: uma transação a mais quase não muda a média | toda transação, mas só o agregado importa | segundos |
| Dispositivos conhecidos | não, desde que o dispositivo novo seja tratado como novo até ser absorvido | baixa | segundos |
| Flags vindas de alertas assíncronos | não | rara | segundos |

## Opções

**A. Só state store do Kafka Streams, com o caminho síncrono consultando via Interactive Queries.**
É consistente com o stream, mas o caminho síncrono passa a depender de achar a instância dona da partição (RPC entre instâncias) e do lag do stream. Ou seja, a transação atual **não** entra na contagem de velocidade. Falha o requisito do 6º pagamento.

**B. Só Redis, inclusive para o assíncrono.**
É simples, mas perde o exactly-once: replays depois de falha duplicariam contagens e agregados. Também concentra no Redis a carga de 20 mil eventos/s.

**C. Híbrido por tipo de estado (proposta).**
- **Contadores quentes** (janela de velocidade, última localização) ficam no **Redis**, atualizados pelo **caminho síncrono** num único script Lua, atômico, que também devolve todas as features da decisão em uma ida e volta.
- **Agregados lentos** (perfil por Welford: n, média, M2; dispositivos) ficam no **state store do Kafka Streams**, exactly-once, e são **materializados no Redis** por escrita idempotente e versionada.
- **Janelas analíticas assíncronas** (velocidade em janela deslizante "oficial", geovelocidade com eventos atrasados, alertas) ficam **só no Streams**.

## Decisão

Opção C.

| Ameaça à consistência | Tratamento |
|---|---|
| Replay do Streams reescreve um perfil antigo no Redis | Cada perfil leva uma `version` (offset da partição de origem); o Lua só grava se `version` for maior que a atual |
| Duas transações do mesmo cartão em instâncias diferentes do decision-service | O script Lua é atômico no Redis: as duas contam |
| Redis perdido (failover sem persistência) | Contadores quentes se recompõem em minutos (janela curta); perfis são reidratados a partir do tópico compactado `profile-updates` |
| Divergência entre o contador síncrono e a janela do Streams | Esperada e medida: os dois sistemas respondem perguntas diferentes (decisão imediata vs. detecção analítica). A Fase 6 mostra quantos casos cada um pega |

## Por que não Caffeine para estado por cartão

O cache local é por instância: com N instâncias atrás de um balanceador, cada uma veria 1/N das transações do cartão. O Caffeine fica para o que é **igual em todas as instâncias e muda pouco**: o rule set compilado, as listas de bloqueio e a tabela de MCC/país. Os ganhos de cache vão ser medidos na Fase 4.

## Consequências

- O Redis entra no caminho de latência: um round-trip com timeout duro de 5 ms e circuit breaker. Se ele cair, a decisão é "sem estado + REVIEW" (Fase 10).
- O custo do Lua é medido (Fase 4) e entra no orçamento de latência.
- Há duas implementações de "velocidade" (Lua síncrono e janela do Streams), cada uma testada à parte, com papéis diferentes e documentados.
