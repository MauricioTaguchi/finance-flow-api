# FinanceFlow API

Uma compra de R$ 150,90 só deve gerar uma notificação depois que o banco confirmar a gravação. Mas e se o cliente solicitar um canal que não existe? Descobrir o erro nessa hora deixaria a compra registrada e o cliente sem aviso.

O FinanceFlow valida o canal e grava a compra junto com o aviso pendente. Se a aplicação parar depois do commit, a [fila de notificações](docs/OUTBOX.md) retoma o envio. Os canais `EMAIL`, `SMS` e `PUSH` simulam a entrega por meio de uma mensagem fixa no log, sem expor valores ou titulares.

A API usa Java 17, Spring Boot, H2 na demonstração e PostgreSQL no perfil `prod`. Consulte o [contrato OpenAPI e o Swagger UI local](docs/api/README.md), as [métricas e cotas](docs/OPERACAO.md) e o [teste de restauração](docs/RECUPERACAO.md).

[Fluxo de criação e padrões de projeto](docs/ARCHITECTURE.md) · [Credenciais e migração](docs/ACCESS_CONTROL.md) · [Privacidade, exportação e eliminação](docs/PRIVACIDADE.md) · [Testes no GitHub](https://github.com/MauricioTaguchi/finance-flow-api/actions/workflows/ci.yml)

## Registrar a primeira compra

Use JDK 17 e uma sessão nova de PowerShell no Windows. O exemplo usa o H2 em memória e escuta em `127.0.0.1:8080`. Ao encerrar a aplicação, o banco perde as contas e os lançamentos. Se já houver uma base configurada, leia o [procedimento de migração](docs/ACCESS_CONTROL.md) antes de iniciar.

Na raiz do projeto, gere 32 bytes aleatórios para o primeiro administrador. O servidor inicia em outra janela e herda a credencial. Mantenha este terminal aberto para os próximos comandos.

```powershell
$financeFlowBytes = New-Object byte[] 32
$financeFlowRandom = [System.Security.Cryptography.RandomNumberGenerator]::Create()
$financeFlowRandom.GetBytes($financeFlowBytes)
$financeFlowRandom.Dispose()
$financeFlowAdminToken = [Convert]::ToBase64String($financeFlowBytes).TrimEnd('=').Replace('+', '-').Replace('/', '_')
$env:APP_BOOTSTRAP_ADMIN_TOKEN = $financeFlowAdminToken
$env:APP_BOOTSTRAP_ADMIN_USERNAME = 'bootstrap-admin'

Start-Process -FilePath '.\mvnw.cmd' -ArgumentList 'spring-boot:run'
Remove-Item Env:APP_BOOTSTRAP_ADMIN_TOKEN
Remove-Item Env:APP_BOOTSTRAP_ADMIN_USERNAME
```

Quando `http://127.0.0.1:8080/actuator/health/readiness` responder com `UP`, crie uma conta comum, registre a compra e consulte o extrato.

```powershell
$financeFlowAdminHeaders = @{ Authorization = "Bearer $financeFlowAdminToken" }
$financeFlowAccount = Invoke-RestMethod `
  -Method Post `
  -Uri 'http://127.0.0.1:8080/admin/principals' `
  -Headers $financeFlowAdminHeaders `
  -ContentType 'application/json' `
  -Body '{"username":"mauricio-local","role":"USER"}'

$financeFlowUserToken = $financeFlowAccount.token
$financeFlowUserHeaders = @{ Authorization = "Bearer $financeFlowUserToken" }

$financeFlowPurchase = @{
  Method = 'Post'
  Uri = 'http://127.0.0.1:8080/transactions'
  Headers = @{
    Authorization = $financeFlowUserHeaders.Authorization
    'Idempotency-Key' = [Guid]::NewGuid().ToString()
  }
  ContentType = 'application/json'
  Body = '{"description":"Mercado","value":150.90,"category":"ALIMENTACAO","notificationType":"EMAIL"}'
}
Invoke-RestMethod @financeFlowPurchase

Invoke-RestMethod `
  -Method Get `
  -Uri 'http://127.0.0.1:8080/transactions' `
  -Headers $financeFlowUserHeaders
```

A criação retorna `201`. A lista deve trazer a compra de mercado. Para testar um canal inválido, tente registrar outra compra com `"notificationType":"UNKNOWN"` e consulte o extrato outra vez. A API devolve `400` e a quantidade de lançamentos fica igual. O teste [unknownChannelLeavesTheLedgerUnchanged](src/test/java/com/financeflow/security/AccessControlIntegrationTest.java) reproduz esse caso.

## Se a resposta da compra se perder

O exemplo envia `Idempotency-Key` **desde a primeira tentativa**. Se a resposta se perder, repita apenas este comando na mesma sessão para reutilizar a chave e os dados da compra.

```powershell
Invoke-RestMethod @financeFlowPurchase
```

Cada execução do bloco que define `$financeFlowPurchase` gera um UUID novo. Reserve uma nova chave para uma nova compra. Não use dados pessoais nem o token como chave.

O primeiro envio bem-sucedido retorna `201`. A mesma conta, chave e compra normalizada retornam `200` com o lançamento original, sem segunda notificação. Se o conteúdo ou o canal mudar para outro valor válido, a resposta é `409`. Duas contas distintas podem usar a mesma chave. A proteção dura enquanto o registro estiver na base.

Se o primeiro envio foi sem chave, confira o extrato antes de repetir a compra. Acrescentar uma chave só na segunda tentativa pode duplicar o lançamento.

## Consultar o extrato por página

`GET /transactions?page=0&size=50` devolve as compras da conta em ordem decrescente de identificador. O corpo continua sendo uma lista. A primeira página tem índice zero. Se omitir os parâmetros, a resposta traz até 50 compras. O limite por página é 100.

Clientes que antes usavam a lista inteira devem consultar `X-Has-Next`. Quando o valor for `true`, aumente `page` em uma unidade e mantenha `size`. Os cabeçalhos `X-Page` e `X-Page-Size` indicam a página e o tamanho solicitados. Se houver novas compras durante a consulta, a posição dos itens poderá mudar. A exportação em `GET /me/export` continua completa.

Os horários de novas compras e o corte de retenção usam UTC. As colunas antigas não registravam fuso. Confira o fuso de origem de cada base antes de comparar registros históricos com um prazo.

## Limites da compra

Envie `value` como número JSON, sem aspas. O mínimo é 0,01 e o arredondamento usa `HALF_UP`. Por exemplo, `10.125` vira `10.13`.

Descrição e categoria devem ser textos com conteúdo visível e sem caracteres de controle. O limite é de 255 caracteres por campo, depois de remover espaços nas pontas e converter a categoria em maiúsculas. A API recusa números e booleanos em campos de texto, inclusive no nome de usuário.

O valor arredondado cabe em até 13 dígitos inteiros. Assim, `9999999999999.994` cabe na coluna e `9999999999999.995` ultrapassa o limite. Dados fora dos limites retornam HTTP 400 antes da gravação e da notificação. Execute `./mvnw -Dtest=TransactionLimitsRegressionTest test` para verificar os casos em H2.

## Quem pode ver os lançamentos

O token identifica o proprietário em todas as operações. Uma conta administrativa pode criar outras contas e trocar as credenciais delas. Ao consultar o extrato, vê apenas as próprias transações.

| Método | Endpoint | Acesso e resultado |
|---|---|---|
| POST | `/transactions` | `USER` ou `ADMIN`: cria transação para a conta autenticada |
| GET | `/transactions` | `USER` ou `ADMIN`: lista as próprias transações por página |
| GET | `/transactions/{id}` | `USER` ou `ADMIN`: busca uma transação da conta |
| POST | `/admin/principals` | `ADMIN`: cria conta e entrega seu token uma única vez |
| GET | `/admin/principals` | `ADMIN`: lista resumos sem tokens ou hashes |
| POST | `/admin/principals/{id}/rotate-token` | `ADMIN`: substitui o token e reativa a conta |
| POST | `/admin/principals/{id}/revoke` | `ADMIN`: desativa a conta e revoga sua credencial |

O segredo aparece apenas na criação e na rotação. Evite imprimir `$financeFlowAccount`. Para uma instalação persistente, guarde os tokens em um gerenciador de segredos. A rotação invalida o token antigo. A API bloqueia a revogação da própria conta e protege o último administrador ativo.

## Privacidade

Use `GET /me/export` para baixar os dados da própria conta. `POST /me/erasure-requests` com `{"confirm":true}` registra um pedido para análise humana. O titular acompanha o protocolo em `GET /me/erasure-requests`. A revisão não exclui dados automaticamente. O [guia de privacidade](docs/PRIVACIDADE.md) explica as opções de retenção, os limites da demonstração e como proteger a cópia exportada.

Quem analisa o pedido precisa informar a versão consultada. No primeiro parecer, por exemplo, o corpo pode ser `{"version":0,"decision":"READY_FOR_MANUAL_ERASURE"}`. Uma decisão sobre uma versão antiga retorna `409`. Nesse caso, releia a fila e confira a decisão vigente antes de prosseguir.

## Testar e migrar

Execute `./mvnw.cmd verify` no PowerShell ou `./mvnw verify` no Linux e no macOS com JDK 17. A suíte usa bancos de teste. [SchemaMigrationTest](src/test/java/com/financeflow/security/SchemaMigrationTest.java) verifica que o registro sem titular da V1 continua em quarentena e que duas compras do mesmo titular na V2 chegam à V3 com os dados originais e sem chaves de reenvio. A V4 mantém a última decisão disponível e inicia o histórico de revisões. A V5 cria a fila de avisos sem reenviar compras anteriores e acrescenta o índice da exportação. O CI também testa a sequência de migrações em um PostgreSQL descartável.

O Flyway não cria um baseline automaticamente. Antes de usar uma base existente, confira o esquema e teste a restauração de um backup em ambiente isolado. O [guia de acesso](docs/ACCESS_CONTROL.md) inclui o procedimento, exemplos com curl e os limites de privacidade. Para acesso fora da máquina, configure HTTPS e restrinja a rede.
