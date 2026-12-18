# Operação do FinanceFlow

## Disponibilidade

Confira a instância antes de encaminhar tráfego. As sondas de vida e prontidão retornam somente o estado, como `{"status":"UP"}`. A consulta geral também lista os nomes dessas duas sondas. Detalhes internos ficam ocultos.

| GET | Uso |
| --- | --- |
| `/actuator/health/liveness` | Verificar se a aplicação está viva. Esta sonda independe da conexão com o banco. |
| `/actuator/health/readiness` | Verificar se a aplicação está pronta para receber pedidos e se o banco responde. |
| `/actuator/health` | Consultar o estado geral. |

Se a prontidão falhar e a aplicação estiver viva, retire a instância da distribuição e investigue a conectividade com o banco antes de reiniciar. Para medir disponibilidade ao longo do tempo, consulte a prontidão de fora do processo em intervalos regulares. Divida as respostas HTTP 200 com estado `UP` pelo total de tentativas, incluindo falhas de conexão e de tempo limite.

## Latência e erros

`/actuator/info`, `/actuator/metrics` e as métricas individuais exigem `ADMIN`. Sem credencial, a resposta é `401`. Com uma conta comum, é `403`. Restrinja o acesso de rede e use HTTPS fora do ambiente local. Na mesma sessão PowerShell do [exemplo inicial](../README.md), após movimentar o extrato, consulte as medições sem exibir o token.

```powershell
$monitor = 'http://127.0.0.1:8080/actuator'
Invoke-RestMethod "$monitor/health/readiness" -TimeoutSec 5
$timer = Invoke-RestMethod "$monitor/metrics/http.server.requests?tag=uri:/transactions" -Headers $financeFlowAdminHeaders
$timer.measurements
```

O temporizador agrupa os pedidos por rota, método e status. Compare duas leituras da mesma instância com os mesmos filtros. A latência média do intervalo, em milissegundos, é `1000 × ΔTOTAL_TIME / ΔCOUNT` quando houve pedidos e o tempo está em segundos. `MAX` mostra o pico recente. Para medir a fração de erros do servidor, divida o crescimento de `COUNT` com o filtro adicional `&tag=outcome:SERVER_ERROR` pelo crescimento total da rota. Para erros do cliente use `CLIENT_ERROR`.

As séries aparecem após a primeira ocorrência. Uma combinação de filtros ainda sem amostras pode responder `404`. O processo perde seus contadores ao reiniciar. Descarte intervalos em que o contador diminuir e guarde as leituras em um coletor externo se precisar de histórico.

## Limites por conta

O servidor abre uma janela fixa ao admitir o primeiro pedido da conta. O mesmo UUID mantém a cota após troca de token. As rotas administrativas de negócio também consomem a cota. As sondas e demais rotas do Actuator ficam de fora.

| Variável de ambiente | Padrão | Significado |
| --- | ---: | --- |
| `APP_LIMITS_SECONDS` | 60 | Duração da janela em segundos |
| `APP_LIMITS_REQUESTS` | 300 | Pedidos por conta durante a janela |
| `APP_LIMITS_ACCOUNTS` | 10000 | Máximo de contas com janela ativa por instância |

Configure inteiros positivos antes de iniciar o processo. A contagem acontece depois da autenticação e da autorização da rota e antes da leitura do corpo pelo controller. Um pedido admitido que falha na validação também conta.

Ao receber `429`, espere os segundos indicados por `Retry-After` antes de tentar de novo. A recusa ocorre antes da operação e não consome outra unidade. Para repetir uma gravação que já tinha `Idempotency-Key`, preserve a chave e o corpo. Consulte o contador de recusas após o primeiro bloqueio.

```powershell
Invoke-RestMethod "$monitor/metrics/api.requests.rejected" -Headers $financeFlowAdminHeaders
```

A etiqueta `limit` distingue `account` e `capacity`. O contador omite identificadores e conteúdo dos pedidos. Em caso de `capacity`, novas contas aguardam a janela mais antiga expirar. A próxima chamada libera as entradas vencidas. Se a situação persistir, confira quantas contas usam a instância antes de aumentar o teto.

As cotas residem em memória e reiniciam com a aplicação. Duas réplicas têm cotas independentes. Janelas consecutivas permitem rajadas na virada. Quando o serviço precisar de um limite global, use um controle compartilhado na entrada. Proteja nessa camada as tentativas sem autenticação.

## Verificação local

Execute `./mvnw "-Dtest=AccountRequestLimitFilterTest,OperationsHttpTest" test` com JDK 17. Os testes usam uma porta local aleatória, dados sintéticos e H2 em memória. Exercitam concorrência, expiração, troca de credencial, acesso às sondas e às métricas e bloqueio de gravação.
