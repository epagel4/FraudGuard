# ADR-0004: virtual threads no caminho síncrono

- **Status:** Proposto. **Pendente da medição da Fase 8.** Nada abaixo é afirmado como resultado.
- **Data:** 2026-11-13

## Contexto

Cada decisão espera o Redis (até 5 ms) com a thread parada. Com platform threads, a concorrência fica limitada ao tamanho do pool. Com virtual threads, a thread é desmontada do carrier enquanto espera. O perfil da Fase 7 já mostra o lado do custo: **~28 % das amostras de CPU** caem em pilhas só de escalonamento (`VirtualThread` e `ForkJoinPool`: park e unpark na espera do Redis).

## Opções

| | Virtual threads (padrão atual) | Pool fixo de platform threads |
|---|---|---|
| Concorrência | sem teto prático | `fraudguard.threads.platform-pool-size` (200) |
| Custo por espera | park/unpark + troca de carrier | troca de contexto do SO |
| Riscos | *pinning* em `synchronized` (Kafka producer, Java 21) | fila no executor quando o pool satura |

## Como será decidido

`bench/run-matrix.sh` mede `{virtual, platform} × {G1, ZGC}` na mesma carga (2.000 req/s, 2 execuções cada, vale a pior), registrando:

- p50, p99, p99.9 e máximo, no cliente;
- % de decisões degradadas;
- CPU do serviço;
- pausas de GC.

A chave já existe (`fraudguard.threads.mode`), e os dois modos foram verificados funcionalmente. Para valer, a medição precisa da máquina sem swap ativo: na Fase 7, com 11,9 GB de swap, as pausas de GC chegaram a 1,7 s e invalidaram as execuções.

## Decisão provisória

Ficam as virtual threads, por já estarem medidas na meta (Fases 3 e 4: p99 de 2 a 18 ms a 2.000 req/s). O ADR passa a **Aceito** ou **Substituído** com a tabela da Fase 8.
