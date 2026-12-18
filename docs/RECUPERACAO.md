# PostgreSQL e recuperação

## Escolha do banco

O perfil `prod` exige uma URL JDBC explícita de PostgreSQL, um usuário e uma senha. Configure `SPRING_PROFILES_ACTIVE=prod`, `DATABASE_URL`, `DATABASE_USERNAME` e `DATABASE_PASSWORD` pelo ambiente ou pelo cofre da instalação. Para o primeiro administrador de uma base vazia, siga o [guia inicial](../README.md). Conserve a credencial original no cofre. Em uma base já inicializada, remova a variável de bootstrap.

Uma conexão local de teste pode usar o formato `jdbc:postgresql://127.0.0.1:5432/example`. Em rede, valide a identidade do servidor PostgreSQL por TLS. Mantenha a senha fora da URL. Remova substituições locais de `SPRING_DATASOURCE_*` antes de ativar o perfil. Se o destino do pool ou do Flyway divergir da conexão configurada, o executável interrompe a inicialização.

A seleção do perfil não transfere dados do H2 para o PostgreSQL. Antes de atualizar uma instalação persistente, teste em uma cópia restaurada. Compare o histórico do Flyway, os vínculos por titular e os saldos. Havendo divergência, interrompa a atualização. Preserve a cópia anterior, os registros de decisões de privacidade e os segredos em armazenamento protegido.

## Ensaio descartável

Use Linux, Python 3.10 ou posterior, Java 17 e os binários de servidor e cliente do PostgreSQL da mesma versão principal. Execute como usuário comum na raiz do projeto. No Ubuntu 24.04 com PostgreSQL 16, use os comandos abaixo.

```sh
./mvnw --batch-mode clean verify
PATH="/usr/lib/postgresql/16/bin:$PATH" python3 -I -B scripts/test_recovery.py
```

O teste cria um cluster em diretório temporário. Ele escolhe uma porta de loopback, gera uma senha por execução e confirma o diretório do servidor antes de criar a base. As variáveis de conexão da máquina ficam fora dos processos filhos. O backup, a restauração e os registros de execução pertencem ao ambiente descartável e são removidos na saída.

1. O JAR recebe 12 requisições com a mesma chave. Todas devem apontar para um único lançamento. Alterar o conteúdo com a mesma chave deve retornar HTTP 409.
2. Seis clientes fazem 60 leituras autenticadas. O teste confere cada resposta e exige p95 abaixo de cinco segundos. É um limite para detectar travamentos no CI. A capacidade em produção depende do volume, da rede e dos recursos disponíveis.
3. A aplicação reinicia sem a credencial de bootstrap. A credencial individual anterior deve permitir reler a compra e repetir a operação.
4. O teste executa `pg_dump` em formato custom e `pg_restore` em uma segunda base, em uma única transação. Compara versões e checksums antes e depois de iniciar o JAR na restauração.
5. A fila de notificações deve recuperar uma pendência após o reinício. Na restauração, o teste confere se uma exportação com 513 compras percorre três lotes sem omissões nem repetições.

O ensaio usa dados fictícios. Um plano operacional também deve definir frequência das cópias, criptografia, pessoas autorizadas, prazo máximo de recuperação e perda de dados tolerável. Valide esses objetivos com uma restauração supervisionada antes de decidir pela entrada em produção.

## Critérios da integração contínua

O JaCoCo exige pelo menos 85% das linhas e 70% dos ramos de cada classe crítica selecionada no [pom.xml](../pom.xml). A meta vale por classe. O relatório HTML fica em `target/site/jacoco/index.html`.

A verificação de dependências lê as bibliotecas incluídas no JAR, compara o SHA-256 com os artefatos Maven do build e consulta o [OSV](https://osv.dev/) com o nome e a versão de cada componente. A integração falha se houver um alerta, se a identificação for ambígua ou se a consulta não puder ser concluída. O resultado reflete os avisos conhecidos na data da consulta.

```sh
python3 -I -B scripts/scan_dependencies.py
python3 -I -B scripts/check_openapi.py
```

Se usar um repositório Maven local diferente de `~/.m2/repository`, informe seu caminho com `--repository` na primeira verificação. O segundo comando compara o contrato HTTP e os controladores sem usar a rede. Consulte também [monitoramento e cotas](OPERACAO.md).
