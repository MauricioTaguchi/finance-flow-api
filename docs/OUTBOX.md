# Como o FinanceFlow recupera avisos pendentes

Uma compra confirmada pode ter um aviso ainda pendente. Os canais `EMAIL`, `SMS` e `PUSH` simulam o envio com uma mensagem fixa no log local. Nenhum canal contata um provedor.

## O que acontece ao registrar uma compra

1. O serviço valida a compra e o canal e verifica a chave de reenvio da conta, se houver.
2. A mesma transação grava a compra e uma linha em `notification_outbox`. Uma falha em qualquer gravação desfaz as duas e libera a chave.
3. Após o commit, um evento com o ID da compra aciona a primeira tentativa. Se a aplicação parar antes desse sinal, a próxima rodada consulta as pendências diretamente no banco.
4. O envio simulado bem-sucedido remove a pendência. A compra e a chave de reenvio permanecem. Uma repetição reconhecida pela mesma chave devolve a compra original sem criar outro aviso nem antecipar uma nova tentativa.

O HTTP `201` confirma a gravação da compra. Se a conexão cair, [repita com a chave original](../README.md#se-a-resposta-da-compra-se-perder). Sem chave, a API trata uma nova requisição como outra compra.

## Retomada e concorrência

A primeira varredura começa após 10 segundos. Cada instância aguarda mais 10 segundos entre o fim de uma rodada e o início da seguinte. A configuração `app.outbox.poll-delay` aceita uma duração positiva, como `PT15S`. Cada rodada tenta até 25 avisos vencidos, em ordem de prazo e identificador. Cada aviso usa uma transação própria.

O envio imediato e a varredura usam `FOR UPDATE SKIP LOCKED`. Se outra instância já estiver processando uma linha, a consulta pula essa pendência. O bloqueio dura apenas durante a simulação local e a atualização da fila.

Quando a estratégia falha, o banco guarda o número de falhas e o prazo da próxima tentativa. A espera começa em 30 segundos, dobra a cada falha e fica limitada a uma hora. A fila continua tentando até obter sucesso. Se houver falha no banco durante o processamento, a transação do aviso é revertida e a rodada termina. A próxima varredura volta a consultar as linhas pendentes.

**A recuperação após reinício exige armazenamento persistente.** O H2 em memória da demonstração perde a fila e as compras ao encerrar. A [migração V5](../src/main/resources/db/migration/V5__notification_outbox.sql) inicia uma fila vazia e preserva os lançamentos anteriores, sem reenviar avisos históricos.

### Limite da garantia

Pode haver repetição se o processo parar depois de emitir o log e antes de confirmar a remoção da pendência. A restauração de um backup também pode reintroduzir pendências. Para integrar um canal real, reserve o trabalho por prazo limitado, libere o bloqueio antes da chamada de rede, use uma chave estável de deduplicação por aviso no provedor e reconcilie resultados incertos. A API atual só simula esse efeito local.

## Acompanhamento e dados

O Micrometer publica quatro métricas. Elas não incluem nomes de contas, valores, chaves de reenvio, identificadores ou mensagens de exceção. Os contadores são locais a cada processo e recomeçam após reinício. O indicador de pendências consulta o banco compartilhado.

| Métrica | Interpretação |
| --- | --- |
| `financeflow.outbox.pending` | Avisos pendentes, inclusive os que aguardam o próximo prazo |
| `financeflow.outbox.delivered` | Simulações concluídas com remoção confirmada |
| `financeflow.outbox.deferred` | Tentativas com falha de canal e nova data confirmada |
| `financeflow.outbox.errors` | Falhas de processamento que interrompem a tentativa |

Se a fila crescer de forma contínua, verifique a disponibilidade do banco, o canal configurado e o funcionamento da tarefa agendada. Evite recriar compras para recuperar avisos. Uma credencial administrativa pode consultar, por exemplo, `GET /actuator/metrics/financeflow.outbox.pending`.

A fila guarda apenas o ID da compra, o canal, a contagem de falhas e o próximo prazo. O ID vincula a linha ao titular por meio da compra. Restrinja o acesso à fila e aos backups. Em uma [eliminação autorizada](PRIVACIDADE.md), confira e trate as pendências antes de remover a compra. A chave estrangeira impede deixar um aviso sem a compra correspondente.

## Testes

Execute `./mvnw -Dtest=NotificationOutboxTest,TransactionServiceTest test` para verificar falha de gravação, rollback, retomada por um novo processador, espera entre tentativas, tamanho do lote, concorrência e reenvio. Os testes usam H2 em memória e um canal simulado.
