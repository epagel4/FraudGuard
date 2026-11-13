# Qualidade das regras

Os dados brutos ficam em [rule-quality-report.md](rule-quality-report.md), gerado por `bench/run-quality.sh`, e em `bench/results/phase6-quality.jsonl`, com uma linha por transação. Este documento é a leitura desses números.

## Método

| Etapa | O que acontece |
|---|---|
| Histórico | 600 mil transações legítimas em 6 h de *event time* vão direto para o Kafka. O stream monta o perfil Welford e os dispositivos de 20 mil clientes, e o `redis-sink` grava no Redis. |
| Avaliação | 123 mil transações em 2 h de event time passam pelo **endpoint gRPC real** a 1.500 req/s. A decisão síncrona usa o estado do Redis, e cada decisão é publicada no Kafka. |
| Rótulos | Cerca de 1,35 % são fraudes em 5 cenários. Há também quatro tipos de **falso suspeito legítimo**: voo doméstico, compra grande e rara, celular novo e rajada de transporte. Sem eles, a precisão seria inflada. Cada cenário usa um cartão próprio, que fica fora do tráfego de fundo. |
| Medidas | Matriz de confusão por transação. Precisão e recall por regra. Detecção por cenário: caminho síncrono vs. alertas do stream. |

**Sinalizada** = REVIEW ou DENY. A taxa de falso positivo é a fração das legítimas sinalizadas.

## Resultado (execução de 2026-11-13T07:49Z)

| critério | precisão | recall | falso positivo |
|---|---|---|---|
| negada (DENY) | **96,8 %** | 39,3 % | **0,02 %** |
| sinalizada, só decisões com estado | 33,5 % | 56,0 % | 1,54 % |
| sinalizada, todas | 6,1 % | 60,8 % | 12,86 % |

Por cenário (cartão), somando o caminho síncrono e o stream, **toda fraude foi sinalizada por pelo menos um dos dois**:

| cenário | detecção |
|---|---|
| teste de cartão | 100 % |
| cartão clonado | 100 % |
| conta tomada | 100 % |
| valor anômalo | 100 % |
| dispositivo bloqueado | 100 % |

## Leitura

**1. O DENY é confiável; o REVIEW é caro.** O DENY erra 22 vezes em 122 mil legítimas. O REVIEW é que derruba a precisão. Isso é o esperado num desenho com fila de revisão humana, mas o volume da fila importa.

**2. A maior fonte de falso positivo não é regra: é o modo degradado.** Entre 5 % e 14 % das decisões saíram sem estado, a depender da execução (11,5 % nesta), e por definição viram REVIEW. Sem elas, a taxa de falso positivo cai de 12,9 % para 1,5 %. Os contadores apontam a causa:

| motivo | decisões |
|---|---|
| timeout de 5 ms | 5.922 |
| circuito aberto | 8.244 |

Com o stream-processor e o Kafka disputando os mesmos 8 núcleos, as pausas do G1 (Fase 4: 13 a 33 ms) estouram o orçamento em rajada. Isso torna as Fases 7 e 8 (alocação e GC) uma questão de **qualidade de decisão**, não só de latência: cada pausa vira dezenas de REVIEWs desnecessários.

**3. Defeito de design encontrado e corrigido: o perfil aprendia o dispositivo do fraudador.**

| | conta tomada aprovada | `new-device-high-value`: disparos / precisão |
|---|---|---|
| antes (`bench/results/phase6-quality-before-device-fix.md`) | **16,5 %** | 158 / 91,1 % |
| depois (o stream só aprende dispositivo de transação APROVADA) | **0,0 %** | 298 / 95,3 % |

Na primeira compra do golpe, o stream acrescentava o dispositivo novo ao perfil, mesmo com a compra negada. A segunda compra já encontrava o dispositivo como "conhecido". O teste `FraudTopologyTest.deviceOfANonApprovedTransactionIsNotLearned` trava a correção.

**4. `amount-anomaly` é a regra mais fraca e a mais necessária.** Ela tem a pior precisão (23,4 %) e dispara em 94 % das compras grandes legítimas. Mas é a que mais pega fraude sozinha (110 transações que nenhuma outra regra sinalizou). Desligá-la custa recall; mantê-la custa fila. Duas variantes são candidatas:

- z-score > 6;
- z-score > 4 combinado com dispositivo novo ou país diferente.

Elas devem ser testadas em **modo shadow** (Fase 9), sem afetar a decisão, com esta mesma bateria.

**5. Velocidade: o síncrono e o stream se completam, e o modo degradado tem um custo escondido.** No teste de cartão, as 5 primeiras transações da rajada passam por definição (a regra é "> 5 em 10 min"), por isso o recall por transação é baixo (21,5 % negadas). Por cenário, o síncrono sinalizou 91,7 % e o stream 100 %; **8,3 % dos cartões só o stream pegou**. A razão: uma decisão degradada não executa o script Lua, então **a transação não entra na contagem de velocidade do Redis**, e o síncrono subconta. O stream, que lê o tópico, conta tudo. É o papel previsto no ADR-0002 (decisão imediata vs. detecção analítica), agora com número.

**6. O laço assíncrono → síncrono funciona, e também propaga erro.** A regra `card-flagged` (alerta do stream que vira flag no Redis) tem 69,5 % de precisão. Nas rajadas legítimas de transporte, velocidade (350) somada à flag (500) dá 850 e chega a **DENY** (4,4 % delas). Uma flag de velocidade deveria pesar menos que uma de viagem impossível. Hoje as duas pesam igual. Fica como próxima calibração.

**7. Viagem impossível: 100 % de precisão e nenhum voo doméstico sinalizado pelo stream.** Na primeira versão do gerador, o tráfego de fundo caía nos cartões dos cenários: um "voo legítimo" recebia uma compra em casa minutos depois do pouso, e 42 % dos voos geravam alerta. Era um rótulo errado, não erro da regra. O teste `ScenariosTest.domesticFlightsArePhysicallyPossible` e a separação dos cartões evitam isso.

## Shadow

Na leitura 4, recomendei testar uma variante de `amount-anomaly` em shadow antes de mexer no ativo. O experimento:

```bash
SHADOW=bench/rules/amount-anomaly-z12.json bench/run-quality.sh
```

O script usa a API de regras (Fase 9): ativa o default, cria a versão nova da regra (z > 12 em vez de z > 4) e põe o rule set com ela em shadow. Ativo e shadow avaliam as **mesmas** transações, com as **mesmas** features:

| rule set | critério | VP | FP | FN | precisão | recall | falso positivo |
|---|---|---|---|---|---|---|---|
| ativo (z > 4) | sinalizada | 899 | 1.772 | 693 | 33,7 % | 56,5 % | 1,54 % |
| **shadow (z > 12)** | sinalizada | 890 | **178** | 702 | **83,3 %** | 55,9 % | **0,15 %** |
| ativo | negada | 713 | 26 | 879 | 96,5 % | 44,8 % | 0,02 % |
| shadow | negada | 640 | 17 | 952 | 97,4 % | 40,2 % | 0,01 % |

**Leitura:**

- A variante corta **90 % dos falsos positivos** (1.772 → 178), e a precisão da regra sobe de 22,9 % para 85,4 %, perdendo 0,6 ponto de recall na sinalização.
- O custo aparece no **DENY**: o recall cai de 44,8 % para 40,2 %, porque em algumas fraudes os 400 pontos da regra eram o que levava o score a 700.
- A decisão de ativar é de negócio, entre fila de revisão menor e um pouco menos de bloqueio automático. Agora ela tem números.

**Ressalva importante:** o limiar 12 foi escolhido sabendo como o gerador produz as compras grandes legítimas (5 a 10× o típico) e as fraudes de valor (12 a 25×). Isso é ajustar a regra ao próprio gerador. O ganho real só pode ser medido com tráfego real. O que este experimento prova é o **mecanismo**: uma variante em shadow, medida contra o ativo nas mesmas transações, sem tocar na decisão.

## Limites desta medição

- O tráfego é sintético, e as regras e o gerador foram escritos pela mesma pessoa. A precisão absoluta diz pouco sobre produção. O valor está nas **comparações** (antes/depois, regra contra regra, síncrono contra stream) e no método reproduzível.
- 2 h de event time são enviadas em ~80 s de relógio. O laço stream → flag → síncrono tem, portanto, bem menos tempo para agir do que teria em tempo real.
- O resultado varia entre execuções, principalmente pela fração degradada (5 a 14 %), que depende da disputa de CPU na máquina.
