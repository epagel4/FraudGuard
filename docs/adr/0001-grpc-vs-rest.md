# ADR-0001: gRPC como contrato canônico da decisão, REST como adaptador

- **Status:** Aceito
- **Data:** 2026-11-12

## Contexto

Quem chama o endpoint síncrono é um sistema de autorização (adquirente ou PSP), no caminho crítico de uma compra: ele tem um deadline próprio e chama sem parar. A especificação exige gRPC **e** REST.

## Opções

| Critério | gRPC (HTTP/2 + protobuf) | REST (HTTP/1.1 + JSON) |
|---|---|---|
| Custo de (de)serialização | binário, esquema fixo, sem reflexão | texto; Jackson é rápido, mas aloca mais |
| Conexões | multiplexadas: um canal HTTP/2 serve milhares de chamadas concorrentes | uma requisição por vez por conexão (keep-alive), ou pool grande |
| Deadline | nativo e propagado (`grpc-timeout`) | só por convenção (header próprio) |
| Contrato | `.proto` versionado, com código gerado e compatibilidade por número de campo | OpenAPI, opcional, com validação à parte |
| Depuração e adoção | precisa de ferramenta (grpcurl) | curl, qualquer linguagem |
| Infra (LB, WAF) | exige LB que entenda HTTP/2 | universal |

## Decisão

- O **`.proto` é o contrato canônico.** O REST é um adaptador fino sobre o mesmo núcleo (`DecisionEngine`), com JSON que espelha o protobuf campo a campo. As duas bordas chamam exatamente o mesmo código e a mesma avaliação.
- O **gRPC é o protocolo recomendado** para integração de alto volume. O REST existe para adoção, debug e clientes que não falam HTTP/2.
- **Deadline:** o gRPC lê o deadline do cliente e o propaga ao orçamento do Redis. No REST, um header opcional `X-Request-Deadline-Ms` tem o mesmo efeito; sem ele, vale o padrão de 30 ms.
- **Virtual threads nos dois:** o servidor gRPC (Netty) recebe um executor `newVirtualThreadPerTaskExecutor()`, e o Tomcat usa `spring.threads.virtual.enabled`. A comparação com platform threads fica na Fase 8 (ADR próprio).

## Hipótese a medir (nada aqui é afirmado sem benchmark)

Hipótese: o gRPC tem p99 menor e mais throughput por núcleo do que o REST na mesma carga, principalmente pela multiplexação e pelo protobuf. A Fase 3 mede os dois com o mesmo script k6, na mesma taxa e na mesma máquina, e este ADR é atualizado com a tabela. Se a diferença for desprezível, isso também vira conclusão registrada.

## Resultado da Fase 3 (detalhes em [performance.md](../performance.md#fase-3-baseline-do-caminho-síncrono-sem-redis))

- **A 2.000 req/s (meta), não há diferença que importe:** mesmo custo de CPU (0,2 núcleo), mesmo p50 (0,16 ms) e p99 entre 1 e 20 ms nos dois, dentro da variação entre execuções. **A hipótese não se confirmou nessa carga.**
- **Em sobrecarga** (20.000 req/s com geradores nativos), o gRPC limita o throughput e mantém p99 de 43 ms; o REST enfileira até p99 de 1 s.
- **A decisão se mantém:** o `.proto` continua sendo o contrato canônico, por deadline nativo, código gerado e compatibilidade por número de campo. O argumento de performance fica suspenso até a Fase 7, que investiga o limite acima de 10.000 req/s.

## Consequências

- São duas bordas para manter e testar. Um teste de contrato garante que a mesma transação produz a mesma `Decision` nas duas.
- A evolução do protobuf exige disciplina: nunca reutilizar o número de um campo removido (`reserved`).
