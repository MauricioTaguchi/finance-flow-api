# Seus dados no FinanceFlow

Esta demonstração serve para registrar compras e consultar o próprio extrato. Use dados fictícios. O H2 em memória perde as contas, os pedidos de eliminação e as compras quando a aplicação termina. Se a instalação usa armazenamento persistente, os dados continuam lá até uma intervenção autorizada.

## Como obter uma cópia

Envie `GET /me/export` com a credencial da sua conta no cabeçalho `Authorization`. Não é preciso informar nome nem identificador de titular. A API devolve um arquivo JSON com os dados da conta, as próprias compras e o protocolo de eliminação, se houver. As rotas de privacidade usam `Cache-Control: no-store`.

A API confere a credencial novamente antes de enviar o primeiro byte. A conta, as compras e os protocolos refletem o mesmo instante de leitura. O servidor envia as compras por ordem decrescente de identificador em lotes de até 256, sem bloquear a conta para escrita. Uma compra feita durante o download pode aparecer só na próxima cópia. Se a transferência falhar, descarte o arquivo incompleto e faça outro pedido. A API não oferece retomada parcial.

O exemplo aproveita a sessão do [guia inicial](../README.md#registrar-a-primeira-compra). Guarde o arquivo em uma pasta privada. Evite compartilhá-lo em mensagens, histórico do terminal ou repositórios de código.

```powershell
$base = 'http://127.0.0.1:8080'
$arquivo = Join-Path $HOME ("financeflow-" + [Guid]::NewGuid() + ".json")
Invoke-WebRequest -Uri "$base/me/export" -Headers $financeFlowUserHeaders -OutFile $arquivo
```

O arquivo omite segredos, hashes, identificadores de revisores e registros sem titular verificado. Um administrador que usa a própria credencial também recebe somente os próprios dados. O token autentica acesso à conta. A verificação da identidade civil, quando necessária, cabe ao responsável pela instalação.

## Como pedir a eliminação

1. Com a credencial ativa, envie `POST /me/erasure-requests` com `{"confirm":true}`. Não inclua CPF, justificativa, anexo ou nome de outra pessoa.
2. A resposta `202` confirma o recebimento. Guarde o campo `id`. Uma nova tentativa devolve o mesmo protocolo.
3. Consulte `GET /me/erasure-requests` para acompanhar a situação. Antes do primeiro pedido, a lista fica vazia. O campo `version` começa em zero e aumenta a cada decisão. O protocolo conserva o mesmo `id`.
4. Para conferir as decisões em ordem de versão, consulte `GET /me/erasure-requests/{id}/history`. Use o `id` do próprio protocolo. A primeira página fica vazia enquanto não houver decisão. Um protocolo inexistente ou de outra conta devolve `404`.

```powershell
$pedido = Invoke-RestMethod -Method Post -Uri "$base/me/erasure-requests" `
  -Headers $financeFlowUserHeaders -ContentType 'application/json' -Body '{"confirm":true}'
Invoke-RestMethod -Uri "$base/me/erasure-requests" -Headers $financeFlowUserHeaders
Invoke-RestMethod -Uri "$base/me/erasure-requests/$($pedido.id)/history?page=0&size=50" -Headers $financeFlowUserHeaders
```

| Situação | Significado |
| --- | --- |
| `PENDING` | O pedido aguarda análise. |
| `DEFERRED` | A análise foi adiada. O campo `reviewOn` indica a próxima revisão, em UTC. |
| `READY_FOR_MANUAL_ERASURE` | Um revisor encaminhou o pedido para execução manual. Os dados ainda podem estar armazenados. |

**Registrar ou revisar um pedido não apaga compras nem revoga a conta.** Revogar uma credencial também mantém os dados. A aplicação não executa eliminações nem atesta a conclusão do atendimento. O responsável pela instalação precisa informar o canal de contato para acompanhamento, correção, contestação, acesso sem token ou confirmação do resultado. Esta demonstração local não tem uma central de atendimento.

## Quais dados ficam armazenados

| Dados | Para que servem e como reduzir a exposição |
| --- | --- |
| UUID, nome de usuário, papel, estado da conta e data de criação | Identificar a conta e limitar o acesso. Escolha um apelido sem dados civis. |
| Hash SHA-256 do token aleatório | Conferir a credencial. O segredo aparece apenas na emissão ou troca. A revogação remove o hash ativo. |
| Titular, identificador, descrição, valor, categoria e data da compra | Montar o extrato. Evite detalhes de saúde, documentos ou dados de terceiros nos campos livres. |
| Hash da chave de reenvio e canal | Evitar duplicações quando há `Idempotency-Key`. Ficam na mesma linha da compra. O canal é nulo nas compras sem chave e nas antigas. |
| Identificador da compra, canal, tentativas e próxima execução | Retomar um aviso pendente. A fila mantém esses dados até o sucesso da simulação. |
| Protocolo, titular, situação, versão e datas do pedido | Acompanhar a solicitação e evitar que uma decisão desatualizada substitua outra. |
| Histórico com protocolo, versão, decisão, UUID do revisor, instante e próxima data quando aplicável | Conferir a sequência das revisões sem copiar compras, credenciais ou justificativas. |

Os avisos de e-mail, SMS e push são simulados. O evento em memória leva apenas o identificador da compra. Os canais registram uma mensagem fixa e não enviam os dados a terceiros. Proteja também os logs de infraestrutura, as cópias exportadas e os backups. Entradas de versões anteriores podem conter dados financeiros.

## Guia para quem opera a instalação

- Restrinja o papel `ADMIN`. Um administrador pode emitir uma nova credencial de outra conta. Trate essa operação como acesso privilegiado, com autorização, entrega segura do segredo e auditoria externa. Use HTTPS fora do computador local.
- A fila `GET /admin/erasure-requests` associa protocolos a UUIDs de contas. Ela omite nomes, valores, descrições e credenciais. O titular não pode revisar o próprio pedido, mesmo que seja administrador.
- Antes da decisão, confira a identidade por um meio apropriado, quais registros pertencem ao titular, as restrições aplicáveis e quem autorizou a ação. Documente o fundamento, o prazo e a comunicação ao titular em registro protegido.
- Se a eliminação for autorizada, verifique separadamente os vínculos da conta, as transações, os protocolos, as credenciais, os logs e as cópias. Registre o resultado com o mínimo de dados. Controle o acesso aos backups e reaplique decisões ao restaurar uma cópia. Informe ao titular o que foi atendido e o que ainda precisa ser conservado.
- A V5 vincula pendências da [fila de avisos](OUTBOX.md) à compra. Antes de remover uma compra, trate suas pendências conforme o procedimento autorizado.

### Como acompanhar os prazos

Use `GET /admin/erasure-requests?due=true&page=0&size=50` para ver pedidos pendentes e adiamentos com revisão marcada até hoje em UTC. Para ver apenas os adiamentos que chegaram à data de revisão, acrescente `&status=DEFERRED`. Para acompanhar os encaminhamentos manuais, use `?status=READY_FOR_MANUAL_ERASURE` sem o filtro de vencimento. O filtro `status` aceita também `PENDING`. O valor `due=false` retira a restrição de data.

Sem parâmetros, a fila mantém a lista completa para clientes existentes. Com filtros ou paginação, a primeira página é `page=0` e o tamanho padrão é `size=50`, de 1 a 100 itens. Os pedidos sem data de revisão vêm primeiro. A fila ordena os demais pela data de revisão e desempata pelo instante do pedido e pelo identificador. Se o cabeçalho `X-Has-More` for `true`, avance uma página com os mesmos filtros. Novas decisões podem alterar a posição dos pedidos entre consultas. Confira a versão antes de decidir.

### Como revisar um pedido

Leia `request.id` e `request.version` na fila. Em `POST /admin/erasure-requests/{id}/review`, use a versão que consultou. O campo `version` é obrigatório e aceita um inteiro JSON de 0 a 9223372036854775807. A API devolve `400` para versões ausentes, fracionárias, entre aspas ou fora do intervalo.

| Ação | Exemplo de corpo da requisição |
| --- | --- |
| Adiar a primeira análise para uma data futura em UTC | `{"version":0,"decision":"DEFERRED","reviewOn":"AAAA-MM-DD"}` |
| Encaminhar após consultar o primeiro adiamento | `{"version":1,"decision":"READY_FOR_MANUAL_ERASURE"}` |

Ao adiar, envie `reviewOn` como texto no formato `AAAA-MM-DD`, sem horário. A data precisa existir no calendário e ser posterior ao dia atual em UTC. A API recusa números, listas e datas inválidas com HTTP 400 e mantém a versão do pedido.

Cada decisão aceita avança a versão em uma unidade e registra o histórico na mesma transação. Se outro revisor já decidiu sobre aquela versão, a API devolve `409` e preserva a decisão existente. Consulte a fila novamente e reavalie o caso antes de agir. Um pedido já encaminhado para eliminação manual também devolve `409` em novas revisões. A equipe precisa acompanhar os prazos e executar o procedimento aprovado. Não há tarefa agendada.

### Histórico e retenção

A migração V4 mantém os pedidos pendentes na versão zero e registra a última decisão disponível de cada pedido já revisado como versão 1. O esquema anterior não preservava decisões mais antigas. A fila e o arquivo exportado mostram a situação atual e omitem a identidade dos revisores.

Administradores podem consultar `GET /admin/erasure-requests/{id}/history`. Esse histórico e a consulta pessoal usam a mesma paginação da fila, inclusive o cabeçalho `X-Has-More`. Cada decisão apresenta a versão (`version`), o resultado (`status`), o instante (`reviewedAt`) e a próxima revisão (`reviewOn`, quando aplicável). As duas consultas omitem a identidade de quem decidiu.

Restrinja o acesso à tabela `erasure_review_history`. Defina quem pode consultar, revisar e eliminar esse histórico, com prazo próprio. As referências ao protocolo e ao revisor impedem remover esses registros enquanto houver vínculos. Quando a política autorizar a eliminação, trate primeiro o histórico vinculado e registre o resultado. A aplicação não apaga registros em cascata.

Sem uma política aprovada, a API não presume prazo. Se houver um intervalo definido para **revisar compras**, configure `APP_RETENTION_REVIEW_AFTER_DAYS` com um inteiro positivo. `GET /admin/retention-review` retorna o corte em UTC (`before`), a quantidade de compras com data estritamente anterior ao corte e quantas delas não têm titular. Com a opção desativada, devolve `configured: false`. A consulta não altera registros.

**Datas de compras.** A partir da V4, novas compras usam UTC, mesmo se o fuso da JVM mudar. Os campos `createdAt` da compra e `before` mantêm o formato sem sufixo de fuso. Versões anteriores gravavam a hora local sem identificar o fuso. A V4 preserva esses valores e a contagem compara diretamente as datas armazenadas. Se o fuso original era diferente de UTC, registros próximos ao corte podem entrar cedo ou tarde na contagem. Identifique os lotes anteriores à atualização, confira o fuso de origem e eventuais mudanças de horário antes de decidir sobre esses registros. Se a origem for incerta, encaminhe para análise manual. Mantenha os registros sem titular em [quarentena](ACCESS_CONTROL.md).

Defina separadamente as regras para contas, protocolos, logs e cópias. Não há base legal, prazo de retenção, consentimento ou conformidade com a LGPD inferidos pelo programa. Antes de usar dados reais, identifique o controlador, os destinatários, o canal de atendimento, as finalidades e as condições de tratamento aplicáveis.

Os [testes de privacidade e reenvio](../src/test/java/com/financeflow/security/PrivacyAndRetriesIntegrationTest.java) verificam isolamento, confirmação, conflitos entre revisores, histórico, mudança de fuso e preservação dos dados durante a análise.
Os [testes de exportação e acompanhamento](../src/test/java/com/financeflow/security/PrivacyExportIntegrationTest.java) cobrem leitura em lotes, gravação concorrente, interrupção, troca de credencial, controle de acesso ao histórico e revisão por data.
