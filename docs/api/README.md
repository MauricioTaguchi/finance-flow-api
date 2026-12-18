# FinanceFlow · Referência HTTP

O [contrato OpenAPI 3.0.3](openapi.json) descreve 21 operações, os dados exigidos e as respostas de sucesso e erro. A porta padrão da aplicação é 8080. O visualizador roda separadamente e dispensa banco de dados, aplicação e credenciais.

## Abrir o Swagger UI local

Na raiz do repositório, use Python 3.10 ou mais recente. Na primeira execução, baixe o pacote público do visualizador.

```sh
python3 -B docs/api/serve.py --download
```

Abra [http://127.0.0.1:8901/](http://127.0.0.1:8901/). Use a busca para filtrar por grupo e expanda uma operação para ver os parâmetros, o exemplo e o esquema. A página é somente leitura. O envio de requisições, a entrada de credenciais e a validação remota estão desativados. Encerre com Ctrl+C.

O script baixa `swagger-ui-dist@5.36.0` de `registry.npmjs.org`, confere o SHA-512 e guarda o pacote em `~/.cache/swagger-ui-dist/swagger-ui-dist-5.36.0.tgz`. Ele lê apenas o CSS e o JavaScript do pacote, sem instalar dependências ou executar scripts de instalação. Em uma máquina sem rede, copie esse arquivo de uma instalação verificada para o mesmo caminho. O script confere o hash novamente a cada execução.

```sh
python3 -B docs/api/serve.py
```

Use `--port 0` para escolher uma porta livre e abra o endereço impresso. Apenas a interface de loopback IPv4 recebe conexões. O servidor expõe o contrato e os recursos do visualizador, sem acesso ao restante do repositório.

## Interpretar o contrato

Apenas as três sondas de saúde são públicas. As demais operações exigem uma credencial individual no cabeçalho `Authorization` com o esquema Bearer. `x-required-role: ADMIN` identifica operações administrativas. Nunca cole um token real em documentação ou validadores públicos. Os exemplos usam dados fictícios.

O limite padrão é de 300 requisições de negócio por conta e instância em cada janela de 60 segundos. Em 429, aguarde os segundos indicados por `Retry-After`. As rotas de monitoramento ficam fora dessa cota.

### Exemplo de lançamento

Corpo JSON de `POST /transactions` em ambiente descartável. Envie um identificador de operação em `Idempotency-Key` desde a primeira tentativa.

```json
{
  "description": "Compra de exemplo",
  "value": 89.90,
  "category": "ALIMENTACAO",
  "notificationType": "EMAIL"
}
```

A primeira criação retorna 201. Ao repetir a compra com o mesmo conteúdo normalizado, o código passa de 201 para 200 e o identificador permanece igual. O sistema não cria outra pendência de notificação. Reutilizar a chave com dados diferentes resulta em 409. Confira o resultado em `GET /transactions?page=0&size=50` e avance enquanto `X-Has-Next` for `true`.

### Exportação e revisão

`GET /me/export` transmite o arquivo JSON da conta. Guarde-o em local protegido e descarte downloads incompletos. A solicitação de eliminação exige `{"confirm":true}` em `POST /me/erasure-requests`. O código 202 confirma o protocolo. O titular pode acompanhar as decisões em `GET /me/erasure-requests/{id}/history`.

Para consultar os pedidos em dia de revisão, um administrador pode usar `GET /admin/erasure-requests?due=true&page=0&size=50` e avançar enquanto `X-Has-More` for `true`. Sem parâmetros, a fila é retornada por inteiro. O revisor deve ser outra pessoa e informar a versão atual. A liberação para eliminação manual não remove registros.

[Controle de acesso](../ACCESS_CONTROL.md) · [Privacidade](../PRIVACIDADE.md)

## Verificação offline

```sh
python3 -B scripts/check_openapi.py
```

O teste compara métodos e caminhos literais dos controladores com a especificação, inclui as seis operações de monitoramento e confere referências internas, segurança documentada, parâmetros de caminho, respostas e identificadores. Ele não inicia a aplicação. Ao mudar uma rota, atualize os exemplos e os testes HTTP do projeto, que verificam a execução real.
