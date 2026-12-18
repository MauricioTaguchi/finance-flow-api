# Arquitetura e padrões

## Fronteira de autenticação

O Spring Security autentica requisições com `Authorization: Bearer <token>` em modo stateless. O token é opaco, gerado com 32 bytes criptograficamente aleatórios e codificado em Base64 URL-safe sem padding. O banco guarda seu hash SHA-256, não o segredo original. A aplicação não usa sessão HTTP para conceder acesso.

`auth_principals` mantém a identidade estável por UUID, `username` de até 64 caracteres, papel `USER` ou `ADMIN`, estado ativo, hash de token e data de criação. A autenticação consulta o hash e o estado persistido a cada requisição. Rotacionar uma credencial preserva o UUID e a propriedade das transações; revogar uma conta torna-a inativa e remove o hash utilizável.

## O caminho de um POST /transactions

```mermaid
flowchart TD
    A["Requisição Bearer"] --> B["Spring Security"]
    B --> C{"Credencial ativa?"}
    C -->|Não| D["Acesso negado"]
    C -->|Sim| E["Controller e Facade"]
    E --> F["Service: UUID autenticado"]
    F --> L{"Textos e valor cabem nas colunas?"}
    L -->|Não| R["HTTP 400, sem gravação"]
    L -->|Sim| V{"Canal cadastrado?"}
    V -->|Não| R
    V -->|Sim| K{"Chave já usada pelo titular?"}
    K -->|Sim| T["200 para repetição ou 409 para conteúdo diferente"]
    K -->|Não| G["Repository: salvar com o proprietário"]
    G --> H["Commit da transação"]
    H --> I["Notificação simulada após commit"]
```

O serviço define o proprietário ao criar a transação. O cliente não escolhe o UUID de outro principal. Listagem e busca por identificador incluem o proprietário autenticado na consulta; conhecer o ID de outra transação não concede acesso. O mesmo escopo vale para administradores.

A entidade valida os textos normalizados contra `VARCHAR(255)`, inclusive quando a conversão para maiúsculas aumenta a categoria. O mínimo é 0,01. O limite de `NUMERIC(15, 2)` considera o arredondamento `HALF_UP`. A partir de `9999999999999.995`, o valor arredondado teria 14 dígitos inteiros. A validação ocorre antes de chamar o repositório para evitar que o banco inclua trechos da compra no log de uma exceção. JSON inválido recebe uma mensagem genérica.

| Padrão | Papel e motivo |
|---|---|
| Facade | oferece uma entrada simples para o fluxo de cadastro |
| Strategy | isola os canais de notificação e permite novas implementações |
| Factory | resolve o canal em NotificationFactory antes de gravar a compra |
| Observer | desacopla persistência e notificação por evento de domínio |
| Repository | abstrai armazenamento e consultas JPA por proprietário |

O cabeçalho opcional `Idempotency-Key` aceita de 1 a 128 letras ASCII, números e os caracteres `.`, `_`, `:` e `-`. O serviço bloqueia a linha da conta durante a gravação, confere novamente o token e procura o hash da chave no escopo do UUID autenticado. Uma restrição de unicidade protege o par no banco. A comparação considera valor arredondado, textos normalizados e canal. Um rollback libera a chave junto com a compra.

O serviço inclui somente o canal já validado em `TransactionCreatedEvent`. O listener chama `send` em `AFTER_COMMIT`. Se houver rollback, o listener não executa. Cada canal simulado registra uma mensagem fixa, sem incluir o conteúdo da transação ou a identidade do proprietário.

Essa separação resolve a ordem das operações. Se um provedor real ficar indisponível depois do commit, o lançamento já estará salvo. Para garantir novas tentativas, seria necessário persistir também o aviso pendente e controlar envios duplicados.

## Administração separada dos dados financeiros

Os endpoints `/admin/principals` exigem `ADMIN`. Permitem provisionar identidades, listar resumos sem credenciais, rotacionar tokens e revogar acesso. A credencial original é devolvida somente na criação ou rotação. Rotação reativa a conta e invalida o token anterior.

O papel administrativo não fornece uma listagem global de transações nem reatribuição de proprietários. A revogação do próprio chamador é bloqueada, assim como a remoção do último administrador ativo com credencial utilizável. Para reativar uma conta revogada, outro administrador deve executar a rotação.

## Inicialização e migrações

O primeiro administrador exige `APP_BOOTSTRAP_ADMIN_TOKEN` forte e sem valor padrão. `APP_BOOTSTRAP_ADMIN_USERNAME` permite escolher o nome inicial; seu padrão é `bootstrap-admin`. O bootstrap cria uma identidade somente na primeira inicialização de um banco sem principais. Ele não redefine a credencial de uma identidade existente.

A inicialização falha se o banco novo não receber um token válido ou se uma base existente não possuir administrador ativo com credencial. O console H2 está desativado. O Flyway aplica as migrações até a V4. O serviço provisiona ou valida o administrador após preparar o esquema, antes de disponibilizar a porta HTTP. Para liberar tráfego, aguarde `UP` em `/actuator/health/readiness`. Hibernate valida o esquema, sem tentar atualizá-lo. Baseline automático está desativado. O padrão H2 em memória continua efêmero; uma URL de banco persistente deve ser configurada para manter principais entre reinicializações.

Transações legadas podem conservar proprietário nulo para permitir a evolução do esquema sem inventar titularidade. Essas linhas ficam em quarentena: as consultas da API só retornam registros vinculados ao principal autenticado. A existência de uma conta administrativa não autoriza adotar todos os registros anteriores.

O operador deve revisar uma base legada e seu backup antes de um baseline manual explícito na versão `1`. Consulte [o procedimento de operação](ACCESS_CONTROL.md).

## Limites deste incremento

Não há concessão de propriedade por e-mail, CPF ou nome de exibição. Também não há autorização compartilhada por organização, leitura financeira global para suporte ou autoatendimento para recuperação de token.

O [guia de privacidade](PRIVACIDADE.md) descreve a exportação da própria conta e o protocolo de eliminação. A aplicação não decide bases legais, não executa exclusões automáticas e não controla a retenção de backups externos.
