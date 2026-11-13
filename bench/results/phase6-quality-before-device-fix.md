# Qualidade das regras (Fase 6)

> Gerado por `bench/run-quality.sh` em 2026-11-13T07:11Z. 123.249 transações de avaliação (1.670 fraudes rotuladas, 1.35 %), enviadas ao endpoint gRPC a 1.500 req/s, com o estado de 6 h de histórico (perfis no Redis via stream).
> Decisões degradadas (sem estado): 6.171 (5.01 %). Sem resposta: 0.

## Matriz de confusão (por transação)

| critério | VP | FP | FN | VN | precisão | recall | taxa de falso positivo |
|---|---|---|---|---|---|---|---|
| sinalizada (REVIEW ou DENY) | 925 | 7.868 | 745 | 113.711 | 10.5 % | 55.4 % | 6.47 % |
| negada (DENY) | 696 | 28 | 974 | 121.551 | 96.1 % | 41.7 % | 0.02 % |
| sinalizada, só decisões com estado | 849 | 1.773 | 745 | 113.711 | 32.4 % | 53.3 % | 1.54 % |

## Por tipo de transação

| tipo | fraude? | transações | APPROVE | REVIEW | DENY | das quais degradadas |
|---|---|---|---|---|---|---|
| ACCOUNT_TAKEOVER | sim | 309 | 16.5 % | 10.7 % | 72.8 % | 4.9 % |
| AMOUNT_ANOMALY | sim | 150 | 0.0 % | 72.7 % | 27.3 % | 4.0 % |
| BLOCKED_DEVICE | sim | 80 | 0.0 % | 2.5 % | 97.5 % | 5.0 % |
| CARD_TESTING | sim | 981 | 70.5 % | 4.6 % | 24.9 % | 4.6 % |
| CLONED_CARD (no exterior) | sim | 150 | 1.3 % | 26.7 % | 72.0 % | 4.0 % |
| CLONED_CARD (compra em casa) | não | 150 | 89.3 % | 10.7 % | 0.0 % | 9.3 % |
| LEGIT | não | 120.000 | 93.8 % | 6.2 % | 0.0 % | 5.0 % |
| LEGIT_BIG_PURCHASE | não | 300 | 5.7 % | 94.3 % | 0.0 % | 4.0 % |
| LEGIT_BURST | não | 319 | 90.3 % | 3.8 % | 6.0 % | 3.8 % |
| LEGIT_DOMESTIC_FLIGHT | não | 310 | 94.5 % | 5.5 % | 0.0 % | 3.9 % |
| LEGIT_NEW_DEVICE | não | 500 | 89.6 % | 9.4 % | 1.0 % | 7.6 % |

## Por regra

| regra | disparos | em fraude | precisão da regra | recall (fraudes que ela pegou) | fraudes que só ela pegou |
|---|---|---|---|---|---|
| `amount-anomaly` | 2.159 | 501 | 23.2 % | 30.0 % | 124 |
| `blocked-device` | 78 | 78 | 100.0 % | 4.7 % | 73 |
| `card-flagged` | 357 | 247 | 69.2 % | 14.8 % | 0 |
| `high-amount` | 226 | 226 | 100.0 % | 13.5 % | 11 |
| `impossible-travel` | 139 | 139 | 100.0 % | 8.3 % | 31 |
| `new-device-high-value` | 158 | 144 | 91.1 % | 8.6 % | 0 |
| `velocity-card-10m` | 424 | 357 | 84.2 % | 21.4 % | 0 |

## Síncrono vs. assíncrono (por cenário / cartão)

| cenário | fraude? | cenários | sinalizado no síncrono | alerta do stream | só o stream | nenhum |
|---|---|---|---|---|---|---|
| CARD_TESTING | sim | 120 | 87.5 % | 100.0 % | 12.5 % | 0.0 % |
| CLONED_CARD | sim | 150 | 98.7 % | 98.7 % | 0.7 % | 0.7 % |
| ACCOUNT_TAKEOVER | sim | 150 | 100.0 % | 0.7 % | 0.0 % | 0.0 % |
| AMOUNT_ANOMALY | sim | 150 | 100.0 % | 0.0 % | 0.0 % | 0.0 % |
| BLOCKED_DEVICE | sim | 80 | 100.0 % | 0.0 % | 0.0 % | 0.0 % |
| LEGIT_DOMESTIC_FLIGHT | não | 155 | 10.3 % | 0.0 % | 0.0 % | 89.7 % |
| LEGIT_BIG_PURCHASE | não | 300 | 94.3 % | 0.0 % | 0.0 % | 5.7 % |
| LEGIT_NEW_DEVICE | não | 500 | 10.4 % | 0.0 % | 0.0 % | 89.6 % |
| LEGIT_BURST | não | 50 | 56.0 % | 100.0 % | 44.0 % | 0.0 % |

Cartões com alerta do stream sem cenário de fraude: 69 (de 338 cartões com alerta).
