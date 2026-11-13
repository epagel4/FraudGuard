# ADR-0003: motor de regras próprio em vez de Drools

- **Status:** Aceito
- **Data:** 2026-11-13

## Contexto

As regras de fraude precisam ser criadas, versionadas e ativadas em tempo de execução (Fase 9), avaliadas no caminho síncrono dentro de um orçamento de ~1 ms (design.md §2) e executadas pelo mesmo código no decision-service e no stream-processor. O formato aprovado (Q1) é JSON com condição em AST sobre um catálogo fechado de features ([rules-format.md](../rules-format.md)).

## Opções

| Critério | Motor próprio (`rules-engine`) | Drools (KIE) |
|---|---|---|
| Expressividade | só o que o catálogo e os 7 operadores permitem | linguagem completa (DRL), encadeamento para frente, *truth maintenance* |
| Segurança de uma regra criada em runtime | não executa código: a AST só referencia features do catálogo; profundidade, nós e listas têm limite | DRL pode chamar métodos Java do classpath; exige sandbox e revisão |
| Custo por avaliação | limitado pela validação (≤ 64 nós por regra, ≤ 500 regras) e medido no JMH (Fase 7) | depende do grafo Rete/Phreak e da sessão; precisaria do mesmo benchmark |
| Semântica de dado ausente | lógica de três valores provada por testes de propriedade (`not(desconhecido)` nunca dispara) | `null` tratado regra a regra pelo autor |
| Validação no cadastro | todos os erros de uma vez, com caminho JSON (`RuleValidationTest`) | erros de compilação do DRL, menos acionáveis para um formulário |
| Dependências | Jackson | KIE, MVEL/executável, compilador em runtime |
| Hot reload | compilar a AST e trocar uma `AtomicReference` | novo `KieContainer`/`KieBase` |

## Decisão

Motor próprio. O problema é **avaliar um conjunto de predicados independentes sobre um vetor de features já calculado**: cada regra lê features e soma pontos, e nenhuma regra infere fatos para outra. Isso não usa a força do Drools (encadeamento e casamento incremental de muitos fatos), e paga o custo dele: regra como código, superfície de ataque numa API de runtime e semântica de `null` a cargo de quem escreve.

## Consequências

- O que a AST não expressa (por exemplo, "regra A só vale se a regra B disparou") exige estender o catálogo ou o compilador, com teste. É uma restrição deliberada: o analista não escreve código.
- O motor e seus testes (43, incluindo propriedades contra um interpretador de referência e mutações) são código a manter.
- O custo e a alocação por avaliação **não são afirmados aqui**: a Fase 7 mede com JMH (`-prof gc`), e o resultado entra em [performance.md](../performance.md).
