# Controle de acesso e operação

## Modelo de identidade

| Campo persistido | Função |
|---|---|
| `id` | UUID estável do principal; referência de propriedade das transações |
| `username` | identificador de 3 a 64 caracteres; primeiro caractere alfanumérico minúsculo, seguido por letras minúsculas, números, ponto, hífen ou sublinhado |
| `role` | `USER` ou `ADMIN` |
| `active` | permite suspender o acesso do principal |
| `token_hash` | SHA-256 do token, com 64 caracteres hexadecimais; nulo após revogação |
| `created_at` | instante de criação da identidade |

A credencial é um token Bearer opaco de 32 bytes aleatórios, representado por 43 caracteres Base64 URL-safe sem `=`. Não é um JWT. Quem obtiver esse segredo poderá agir como a identidade correspondente; armazene-o em um gerenciador de segredos e use HTTPS fora do loopback.

O servidor consulta o hash e o estado ativo para autenticar cada requisição. A listagem de principais omite tanto o token original quanto seu hash. Criação e rotação respondem com `principal` (campos `id`, `username`, `role`, `active` e `createdAt`) e `token`. O novo segredo é entregue somente naquela resposta. O nome de usuário não é senha nem comprovação de identidade civil.

## Bootstrap de um banco novo

| Variável | Uso |
|---|---|
| `APP_BOOTSTRAP_ADMIN_TOKEN` | obrigatória em banco sem principais; token forte, sem padrão embutido |
| `APP_BOOTSTRAP_ADMIN_USERNAME` | nome da primeira conta; padrão `bootstrap-admin` |
| `SPRING_DATASOURCE_URL` | seleção explícita da base pelo operador, quando necessário |
| `SERVER_ADDRESS` | endereço de escuta; padrão `127.0.0.1`; altere apenas para uma implantação com proteção de rede e HTTPS |

No PowerShell, gere o token somente em memória:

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

Execute na raiz do repositório, com JDK 17 disponível. O processo filho recebe as variáveis antes de sua remoção na sessão chamadora. Aguarde a inicialização antes de enviar requisições. O console H2 não fica exposto; `/actuator/health` permanece público para monitoramento, sem liberar as rotas financeiras.

O servidor escuta somente em `127.0.0.1` por padrão. Para acesso remoto, configure conscientemente `SERVER_ADDRESS`, firewall e um proxy HTTPS; não exponha tokens Bearer por HTTP em uma rede pública.

O bootstrap não é uma rotina de redefinição de senha: mudar a variável não troca o token de um principal já persistido. Após a criação inicial em uma base persistente, retire a variável de bootstrap da configuração de implantação e conserve a credencial em armazenamento apropriado. Nunca adicione tokens ao Git, a um arquivo de exemplo ou aos logs.

O banco H2 em memória é o padrão. Dados e principais são perdidos ao encerrar o processo; cada nova instância desse banco exige novo bootstrap. Para persistência local, o operador pode definir antes da primeira inicialização:

```powershell
$env:SPRING_DATASOURCE_URL = 'jdbc:h2:file:./data/financeflow'
```

Uma base em arquivo também exige proteção dos arquivos, backup e restauração verificada. Não alterne entre URLs de banco supondo que as mesmas contas e tokens estarão presentes.

## Provisionar um usuário e acessar transações

Use a credencial administrativa apenas para a administração. Provisione uma conta `USER` antes de registrar os dados do exemplo:

```powershell
$financeFlowAdminHeaders = @{ Authorization = "Bearer $financeFlowAdminToken" }
$financeFlowAccount = Invoke-RestMethod `
  -Method Post `
  -Uri 'http://localhost:8080/admin/principals' `
  -Headers $financeFlowAdminHeaders `
  -ContentType 'application/json' `
  -Body '{"username":"mauricio-local","role":"USER"}'

$financeFlowUserToken = $financeFlowAccount.token
$financeFlowUserHeaders = @{ Authorization = "Bearer $financeFlowUserToken" }

Invoke-RestMethod `
  -Method Post `
  -Uri 'http://localhost:8080/transactions' `
  -Headers $financeFlowUserHeaders `
  -ContentType 'application/json' `
  -Body '{"description":"Mercado","value":150.90,"category":"ALIMENTACAO","notificationType":"EMAIL"}'

Invoke-RestMethod `
  -Method Get `
  -Uri 'http://localhost:8080/transactions' `
  -Headers $financeFlowUserHeaders
```

Não imprima `$financeFlowAccount`: sua resposta inclui o segredo recém-criado. Guarde a credencial antes de fechar a sessão. Não existe endpoint que recupere o token original depois disso; um administrador autorizado deve rotacioná-lo.

Equivalente HTTP com valores simbólicos:

```bash
curl --request POST 'http://localhost:8080/admin/principals' \
  --header 'Authorization: Bearer <ADMIN_TOKEN>' \
  --header 'Content-Type: application/json' \
  --data '{"username":"mauricio-local","role":"USER"}'

curl --request POST 'http://localhost:8080/transactions' \
  --header 'Authorization: Bearer <USER_TOKEN>' \
  --header 'Content-Type: application/json' \
  --data '{"description":"Mercado","value":150.90,"category":"ALIMENTACAO","notificationType":"EMAIL"}'

curl 'http://localhost:8080/transactions/<TRANSACTION_ID>' \
  --header 'Authorization: Bearer <USER_TOKEN>'
```

`<ADMIN_TOKEN>`, `<USER_TOKEN>` e `<TRANSACTION_ID>` são marcadores de documentação, não credenciais utilizáveis. Não cole segredos reais em comandos de um terminal compartilhado: argumentos e histórico podem expô-los. Os exemplos nativos de PowerShell acima enviam a credencial pela biblioteca HTTP do processo.

## Rotação, revogação e administração

| Operação | Requisição | Efeito |
|---|---|---|
| Criar | `POST /admin/principals` com `{"username":"nome","role":"USER"}` ou `ADMIN` | cria UUID, papel e credencial |
| Listar | `GET /admin/principals` | devolve resumos sem segredo e sem hash |
| Rotacionar | `POST /admin/principals/{id}/rotate-token` | preserva UUID e propriedade, invalida token antigo, entrega novo segredo e reativa a conta |
| Revogar | `POST /admin/principals/{id}/revoke` | desativa a conta e remove a credencial utilizável |

Todas essas operações exigem o papel `ADMIN`. Informe `role` por nome, como `USER` ou `ADMIN`. A API rejeita códigos numéricos com HTTP 400 para evitar que a ordem interna dos papéis determine as permissões de uma nova conta. Não há `PATCH` de atividade nem acesso financeiro global implícito.

```bash
curl --request POST 'http://localhost:8080/admin/principals/<PRINCIPAL_UUID>/rotate-token' \
  --header 'Authorization: Bearer <ADMIN_TOKEN>'

curl --request POST 'http://localhost:8080/admin/principals/<PRINCIPAL_UUID>/revoke' \
  --header 'Authorization: Bearer <ADMIN_TOKEN>'
```

A revogação do próprio chamador é bloqueada. A aplicação também protege o último administrador ativo com credencial válida. Para retirar uma conta administrativa antiga de operação, provisione outro administrador, confirme seu acesso e execute a revogação usando essa segunda identidade. Uma conta revogada só pode ser reativada pela rotação executada por outro administrador utilizável.

Rotação e revogação afetam autenticações posteriores; não devem ser tratadas como cancelamento de uma transação que já estava em execução. Elas não apagam transações nem alteram seu proprietário. A inicialização falha quando uma base existente não possui administrador ativo com credencial; a variável de bootstrap não sobrescreve automaticamente as identidades para corrigir esse estado.

## Migração e dados legados

O esquema é controlado pelo Flyway:

| Migração | Responsabilidade |
|---|---|
| `V1` | estrutura de transações correspondente ao modelo legado |
| `V2` | tabela `auth_principals` e referência de proprietário das transações |
| `V3` | protocolos de eliminação e chave de reenvio por titular, sem preencher lançamentos antigos |
| `V4` | versão do pedido e histórico das decisões, a partir da última revisão conhecida |
| `V5` | fila de avisos pendentes e índice de exportação por titular |

`spring.jpa.hibernate.ddl-auto=validate` impede atualização implícita do esquema pelo Hibernate. `spring.flyway.baseline-on-migrate=false` impede assumir automaticamente que uma base preexistente corresponde à versão esperada.

Para banco novo e vazio, a inicialização executa as migrações normalmente. Para base legada populada, pare antes de tentar forçar a inicialização:

1. Identifique a URL, o usuário do banco e a versão da aplicação que criou o esquema. Faça a inspeção inicial somente leitura.
2. Interrompa gravadores e produza um backup consistente. Verifique a restauração em ambiente isolado; conserve uma cópia imutável do original.
3. Compare tabelas, colunas, tipos, constraints, sequência de IDs e dados com o script `V1` entregue nesta versão. Confirme que não existe histórico Flyway incompatível.
4. Se a base corresponder exatamente ao estado representado por `V1`, um operador autorizado pode executar **baseline explícito na versão `1`** usando uma instalação Flyway compatível e as credenciais do banco. O baseline registra o estado inicial; ele não reconstrói a tabela existente nem confirma que seus dados estão corretos.
5. Na cópia restaurada, aplique as migrações pendentes até `V5`. Confira o estado e a versão de cada pedido e teste a inicialização do serviço. Verifique contagem de transações, integridade das referências e ausência de exposição de registros sem proprietário.
6. Somente após essa validação, repita o procedimento aprovado na base original com sua janela de manutenção e plano de retorno. Para o primeiro bootstrap dos principais, injete o token forte pelo mecanismo de segredos da implantação.

Exemplo de **operação manual**, somente após as verificações acima:

```text
flyway -baselineVersion=1 baseline
```

Configure URL, usuário e credencial de modo seguro na instalação Flyway usada pelo operador. Esse comando não é executado automaticamente pela aplicação. Não habilite `baseline-on-migrate` nem use `ddl-auto=update` para contornar uma divergência de esquema. Não rode `clean` em uma base com dados a preservar.

`owner_id` pode permanecer nulo nos registros legados. Esses dados ficam em **quarentena lógica**: continuam armazenados, mas as consultas autenticadas não os retornam. Isso não é anonimização, eliminação nem comprovação de quem é o titular. Não há atribuição automática ao administrador, distribuição por nome ou reivindicação de propriedade pela API. Qualquer futura reatribuição exige comprovação externa, revisão específica e procedimento próprio; ela está fora desta migração.

### Ensaio da migração com dados sintéticos

Na raiz do projeto, execute `./mvnw -Dtest=SchemaMigrationTest,AccessControlIntegrationTest test` com JDK 17. No PowerShell, use `.\mvnw.cmd "-Dtest=SchemaMigrationTest,AccessControlIntegrationTest" test`.

O projeto fixa o Flyway 13.15.0 para usar o H2 2.5.252 gerenciado pelo Spring Boot. A inicialização falha se faltar o diretório de migrações ou se o nome de um script for inválido. O comando `clean` do Flyway permanece desabilitado.

`SchemaMigrationTest` usa H2 em memória e arquivos temporários. O teste verifica se o Flyway reconhece a versão do H2 e recusa um histórico com checksum divergente. Também cobre o baseline explícito da V1, a preservação de compras da V2 e as decisões de privacidade da V3. Ao reabrir a base, confere que nenhuma migração se repete e que a compra sem titular mantém os dados originais.

`AccessControlIntegrationTest` usa outro banco H2 em memória. Confere o isolamento das contas, a quarentena de transações legadas, a troca de credenciais e o conteúdo dos logs das notificações.

O [CI](../.github/workflows/ci.yml) executa o [ensaio PostgreSQL](../scripts/test_postgres_migrations.py) em cada pull request e a cada envio para `main`. Usa os binários do PostgreSQL 16 do Ubuntu 24.04. Para repetir em Linux, execute como usuário comum na raiz do projeto. Ajuste o caminho para a pasta que contém `initdb` e `postgres`.

```sh
env -i PATH=/usr/lib/postgresql/16/bin:/usr/bin:/bin LC_ALL=C \
  python3 -I -B scripts/test_postgres_migrations.py
```

O script cria uma base temporária, executa os arquivos SQL em modo de usuário único e remove a base ao terminar. Nenhuma porta é aberta. A cada nova migração, inclua o cenário correspondente em `FIXTURES`. O ensaio falha se faltar uma versão ou se duas usarem o mesmo número.

Na passagem da V3 para a V4, pedidos pendentes começam na versão zero, sem histórico. Cada pedido já analisado conserva a última decisão conhecida como versão um, com o revisor, a data e o prazo de revisão original, quando houver. O teste verifica se uma segunda decisão preserva a primeira. Também verifica se o banco rejeita reenvios duplicados, autorrevisão, versões inválidas e referências inexistentes. A V5 começa com a fila vazia e rejeita avisos duplicados ou com canal inválido. O [ensaio de recuperação](RECUPERACAO.md) testa o JAR completo com Spring, Flyway e PostgreSQL.

## Limites de privacidade

As notificações simuladas registram apenas o canal e uma mensagem fixa. Logs antigos podem conter descrições e valores financeiros. Restrinja o acesso a esses arquivos e avalie a retenção conforme as obrigações aplicáveis. A mudança preserva os registros existentes.

Consulte o [guia de privacidade](PRIVACIDADE.md) para exportação pelo titular, revisão de pedidos de eliminação e controle de retenção. O operador continua responsável pelos prazos, pela execução manual e pelos registros externos.
