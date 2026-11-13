# Qualidade das regras (Fase 6)

> Gerado por `bench/run-quality.sh` em 2026-11-13T12:51Z. 123.249 transações de avaliação (1.670 fraudes rotuladas, 1.35 %), enviadas ao endpoint gRPC a 1.500 req/s, com o estado de 6 h de histórico (perfis no Redis via stream).
> Decisões degradadas (sem estado): 6.804 (5.52 %). Sem resposta: 0.

## Matriz de confusão (por transação)

| critério | VP | FP | FN | VN | precisão | recall | taxa de falso positivo |
|---|---|---|---|---|---|---|---|
| sinalizada (REVIEW ou DENY) | 977 | 8.498 | 693 | 113.081 | 10.3 % | 58.5 % | 6.99 % |
| negada (DENY) | 715 | 26 | 955 | 121.553 | 96.5 % | 42.8 % | 0.02 % |
| sinalizada, só decisões com estado | 899 | 1.772 | 693 | 113.081 | 33.7 % | 56.5 % | 1.54 % |

## Por tipo de transação

| tipo | fraude? | transações | APPROVE | REVIEW | DENY | das quais degradadas |
|---|---|---|---|---|---|---|
| ACCOUNT_TAKEOVER | sim | 309 | 0.0 % | 16.5 % | 83.5 % | 3.6 % |
| AMOUNT_ANOMALY | sim | 150 | 0.0 % | 77.3 % | 22.7 % | 8.7 % |
| BLOCKED_DEVICE | sim | 80 | 0.0 % | 8.8 % | 91.3 % | 11.3 % |
| CARD_TESTING | sim | 981 | 70.3 % | 4.8 % | 24.9 % | 4.2 % |
| CLONED_CARD (no exterior) | sim | 150 | 2.0 % | 27.3 % | 70.7 % | 2.7 % |
| CLONED_CARD (compra em casa) | não | 150 | 92.0 % | 8.0 % | 0.0 % | 6.7 % |
| LEGIT | não | 120.000 | 93.2 % | 6.8 % | 0.0 % | 5.5 % |
| LEGIT_BIG_PURCHASE | não | 300 | 5.7 % | 94.3 % | 0.0 % | 8.3 % |
| LEGIT_BURST | não | 319 | 91.2 % | 3.4 % | 5.3 % | 3.4 % |
| LEGIT_DOMESTIC_FLIGHT | não | 310 | 95.2 % | 4.8 % | 0.0 % | 3.2 % |
| LEGIT_NEW_DEVICE | não | 500 | 92.4 % | 6.6 % | 1.0 % | 4.6 % |

## Por regra

| regra | disparos | em fraude | precisão da regra | recall (fraudes que ela pegou) | fraudes que só ela pegou |
|---|---|---|---|---|---|
| `amount-anomaly` | 2.158 | 498 | 23.1 % | 29.8 % | 110 |
| `blocked-device` | 73 | 73 | 100.0 % | 4.4 % | 69 |
| `card-flagged` | 359 | 253 | 70.5 % | 15.1 % | 6 |
| `high-amount` | 226 | 226 | 100.0 % | 13.5 % | 16 |
| `impossible-travel` | 136 | 136 | 100.0 % | 8.1 % | 30 |
| `new-device-high-value` | 317 | 302 | 95.3 % | 18.1 % | 40 |
| `velocity-card-10m` | 423 | 358 | 84.6 % | 21.4 % | 0 |

## Síncrono vs. assíncrono (por cenário / cartão)

| cenário | fraude? | cenários | sinalizado no síncrono | alerta do stream | só o stream | nenhum |
|---|---|---|---|---|---|---|
| CARD_TESTING | sim | 120 | 86.7 % | 100.0 % | 13.3 % | 0.0 % |
| CLONED_CARD | sim | 150 | 98.0 % | 98.7 % | 1.3 % | 0.7 % |
| ACCOUNT_TAKEOVER | sim | 150 | 100.0 % | 0.7 % | 0.0 % | 0.0 % |
| AMOUNT_ANOMALY | sim | 150 | 100.0 % | 0.0 % | 0.0 % | 0.0 % |
| BLOCKED_DEVICE | sim | 80 | 100.0 % | 0.0 % | 0.0 % | 0.0 % |
| LEGIT_DOMESTIC_FLIGHT | não | 155 | 9.7 % | 0.0 % | 0.0 % | 90.3 % |
| LEGIT_BIG_PURCHASE | não | 300 | 94.3 % | 0.0 % | 0.0 % | 5.7 % |
| LEGIT_NEW_DEVICE | não | 500 | 7.6 % | 0.0 % | 0.0 % | 92.4 % |
| LEGIT_BURST | não | 50 | 52.0 % | 100.0 % | 48.0 % | 0.0 % |

Cartões com alerta do stream sem cenário de fraude: 68 (de 337 cartões com alerta).

## Shadow: rule set v4 contra o ativo (mesmas transações, só decisões com estado)

| rule set | critério | VP | FP | FN | precisão | recall | taxa de falso positivo |
|---|---|---|---|---|---|---|---|
| ativo | sinalizada | 899 | 1.772 | 693 | 33.7 % | 56.5 % | 1.54 % |
| shadow | sinalizada | 890 | 178 | 702 | 83.3 % | 55.9 % | 0.15 % |
| ativo | negada | 713 | 26 | 879 | 96.5 % | 44.8 % | 0.02 % |
| shadow | negada | 640 | 17 | 952 | 97.4 % | 40.2 % | 0.01 % |

| regra (shadow) | disparos | em fraude | precisão |
|---|---|---|---|
| `amount-anomaly v4` | 390 | 333 | 85.4 % |
| `blocked-device v2` | 71 | 71 | 100.0 % |
| `card-flagged v2` | 359 | 253 | 70.5 % |
| `high-amount v2` | 210 | 210 | 100.0 % |
| `impossible-travel v2` | 136 | 136 | 100.0 % |
| `new-device-high-value v2` | 317 | 302 | 95.3 % |
| `velocity-card-10m v2` | 423 | 358 | 84.6 % |
