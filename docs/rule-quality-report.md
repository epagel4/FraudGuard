# Qualidade das regras (Fase 6)

> Gerado por `bench/run-quality.sh` em 2026-11-13T07:49Z. 123.249 transações de avaliação (1.670 fraudes rotuladas, 1.35 %), enviadas ao endpoint gRPC a 1.500 req/s, com o estado de 6 h de histórico (perfis no Redis via stream).
> Decisões degradadas (sem estado): 14.166 (11.49 %). Sem resposta: 0.

## Matriz de confusão (por transação)

| critério | VP | FP | FN | VN | precisão | recall | taxa de falso positivo |
|---|---|---|---|---|---|---|---|
| sinalizada (REVIEW ou DENY) | 1.016 | 15.636 | 654 | 105.943 | 6.1 % | 60.8 % | 12.86 % |
| negada (DENY) | 657 | 22 | 1.013 | 121.557 | 96.8 % | 39.3 % | 0.02 % |
| sinalizada, só decisões com estado | 834 | 1.652 | 654 | 105.943 | 33.5 % | 56.0 % | 1.54 % |

## Por tipo de transação

| tipo | fraude? | transações | APPROVE | REVIEW | DENY | das quais degradadas |
|---|---|---|---|---|---|---|
| ACCOUNT_TAKEOVER | sim | 309 | 0.0 % | 21.0 % | 79.0 % | 9.7 % |
| AMOUNT_ANOMALY | sim | 150 | 0.0 % | 76.7 % | 23.3 % | 12.0 % |
| BLOCKED_DEVICE | sim | 80 | 0.0 % | 3.8 % | 96.3 % | 5.0 % |
| CARD_TESTING | sim | 981 | 66.3 % | 12.2 % | 21.5 % | 11.5 % |
| CLONED_CARD (no exterior) | sim | 150 | 2.7 % | 37.3 % | 60.0 % | 11.3 % |
| CLONED_CARD (compra em casa) | não | 150 | 84.0 % | 16.0 % | 0.0 % | 15.3 % |
| LEGIT | não | 120.000 | 87.4 % | 12.6 % | 0.0 % | 11.5 % |
| LEGIT_BIG_PURCHASE | não | 300 | 5.7 % | 94.3 % | 0.0 % | 9.3 % |
| LEGIT_BURST | não | 319 | 85.9 % | 9.7 % | 4.4 % | 9.7 % |
| LEGIT_DOMESTIC_FLIGHT | não | 310 | 89.0 % | 11.0 % | 0.0 % | 9.4 % |
| LEGIT_NEW_DEVICE | não | 500 | 84.4 % | 14.8 % | 0.8 % | 13.0 % |

## Por regra

| regra | disparos | em fraude | precisão da regra | recall (fraudes que ela pegou) | fraudes que só ela pegou |
|---|---|---|---|---|---|
| `amount-anomaly` | 2.021 | 472 | 23.4 % | 28.3 % | 110 |
| `blocked-device` | 77 | 77 | 100.0 % | 4.6 % | 72 |
| `card-flagged` | 318 | 221 | 69.5 % | 13.2 % | 7 |
| `high-amount` | 226 | 226 | 100.0 % | 13.5 % | 22 |
| `impossible-travel` | 116 | 116 | 100.0 % | 6.9 % | 26 |
| `new-device-high-value` | 298 | 284 | 95.3 % | 17.0 % | 35 |
| `velocity-card-10m` | 369 | 314 | 85.1 % | 18.8 % | 0 |

## Síncrono vs. assíncrono (por cenário / cartão)

| cenário | fraude? | cenários | sinalizado no síncrono | alerta do stream | só o stream | nenhum |
|---|---|---|---|---|---|---|
| CARD_TESTING | sim | 120 | 91.7 % | 100.0 % | 8.3 % | 0.0 % |
| CLONED_CARD | sim | 150 | 97.3 % | 98.7 % | 2.7 % | 0.0 % |
| ACCOUNT_TAKEOVER | sim | 150 | 100.0 % | 0.7 % | 0.0 % | 0.0 % |
| AMOUNT_ANOMALY | sim | 150 | 100.0 % | 0.0 % | 0.0 % | 0.0 % |
| BLOCKED_DEVICE | sim | 80 | 100.0 % | 0.0 % | 0.0 % | 0.0 % |
| LEGIT_DOMESTIC_FLIGHT | não | 155 | 21.3 % | 0.0 % | 0.0 % | 78.7 % |
| LEGIT_BIG_PURCHASE | não | 300 | 94.3 % | 0.0 % | 0.0 % | 5.7 % |
| LEGIT_NEW_DEVICE | não | 500 | 15.6 % | 0.0 % | 0.0 % | 84.4 % |
| LEGIT_BURST | não | 50 | 62.0 % | 100.0 % | 38.0 % | 0.0 % |

Cartões com alerta do stream sem cenário de fraude: 69 (de 338 cartões com alerta).
