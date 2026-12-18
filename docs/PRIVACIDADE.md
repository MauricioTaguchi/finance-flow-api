# Seus dados no FinanceFlow

Esta demonstração serve para registrar compras e consultar o próprio extrato. Use dados fictícios. O H2 em memória perde as contas, os pedidos de eliminação e as compras quando a aplicação termina. Se a instalação usa armazenamento persistente, os dados continuam lá até uma intervenção autorizada.

## Como obter uma cópia

Envie `GET /me/export` com a credencial da sua conta no cabeçalho `Authorization`. Não é preciso informar nome nem identificador de titular. A API devolve um arquivo JSON com os dados da conta, as próprias compras e o protocolo de eliminação, se houver. As rotas de privacidade usam `Cache-Control: no-store`.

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
3. Consulte `GET /me/erasure-requests` para acompanhar a situação. Antes do primeiro pedido, a lista fica vazia.

```powershell
$pedido = Invoke-RestMethod -Method Post -Uri "$base/me/erasure-requests" `
  -Headers $financeFlowUserHeaders -ContentType 'application/json' -Body '{"confirm":true}'
Invoke-RestMethod -Uri "$base/me/erasure-requests" -Headers $financeFlowUserHeaders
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
| Protocolo, titular, situação e datas do pedido, último revisor e próxima revisão quando aplicável | Acompanhar a solicitação sem coletar justificativas em texto livre. |

Os avisos de e-mail, SMS e push são simulados. O evento carrega apenas a estratégia de envio. Os canais registram uma mensagem fixa e não enviam os dados a terceiros. Proteja também os logs de infraestrutura, as cópias exportadas e os backups. Entradas de versões anteriores podem conter dados financeiros.

## Guia para quem opera a instalação

- Restrinja o papel `ADMIN`. Um administrador pode emitir uma nova credencial de outra conta. Trate essa operação como acesso privilegiado, com autorização, entrega segura do segredo e auditoria externa. Use HTTPS fora do computador local.
- A fila `GET /admin/erasure-requests` associa protocolos a UUIDs de contas. Ela omite nomes, valores, descrições e credenciais. O titular não pode revisar o próprio pedido, mesmo que seja administrador.
- Antes da decisão, confira a identidade por um meio apropriado, quais registros pertencem ao titular, as restrições aplicáveis e quem autorizou a ação. Documente o fundamento, o prazo e a comunicação ao titular em registro protegido. O sistema mantém apenas a última revisão.
- Em `POST /admin/erasure-requests/{id}/review`, use `{"decision":"DEFERRED","reviewOn":"AAAA-MM-DD"}` com uma data futura em UTC ou `{"decision":"READY_FOR_MANUAL_ERASURE"}`. A segunda opção encerra a decisão na API. Não há tarefa agendada. A equipe precisa acompanhar as datas e executar o procedimento aprovado.
- Se a eliminação for autorizada, verifique separadamente os vínculos da conta, as transações, os protocolos, as credenciais, os logs e as cópias. Registre o resultado com o mínimo de dados. Controle o acesso aos backups e reaplique decisões ao restaurar uma cópia. Informe ao titular o que foi atendido e o que ainda precisa ser conservado.
- Sem uma política aprovada, a API não presume prazo. Se houver um intervalo definido para **revisar** compras, configure `APP_RETENTION_REVIEW_AFTER_DAYS` com um inteiro positivo. `GET /admin/retention-review` retorna a data de corte no horário local da aplicação, a contagem anterior ao corte e quantas dessas compras não têm titular. Com a opção desativada, devolve `configured: false`. A consulta não altera registros. Mantenha as linhas legadas sem titular em [quarentena](ACCESS_CONTROL.md).
- Defina separadamente as regras para contas, protocolos, logs e cópias. Não há base legal, prazo de retenção, consentimento ou conformidade com a LGPD inferidos pelo programa. Antes de usar dados reais, identifique o controlador, os destinatários, o canal de atendimento, as finalidades e as condições de tratamento aplicáveis.

Os [testes de privacidade e reenvio](../src/test/java/com/financeflow/security/PrivacyAndRetriesIntegrationTest.java) verificam o isolamento, a confirmação do pedido, as decisões e a preservação dos dados durante a análise.
