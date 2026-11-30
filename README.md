# automacao_tratamento_oss

Projeto de estudo: automatiza o "Accept/Complete" de ordens do OSM, que antes era feito na mão. Este repositório só guarda o código; não tem endereços, senhas nem dados reais.

## Como funciona

1. `run_once.sh` roda a consulta no Oracle e grava as ordens em `ordens_pendentes.txt` (uma por linha, `orderid,histid`).
2. `ProcessaOrdensOSM` faz login no OSM e, para cada ordem, aceita (`GetOrder`) e completa (`CompleteOrder`).
3. Se o complete falhar, devolve a ordem (`ReceiveOrder`) para ela não ficar presa no usuário do robô.

## Arquivos

- `run_once.sh` – script principal, roda uma vez por chamada (tem lock contra execução dupla)
- `ProcessaOrdensOSM.java` – código Java (compatível com Java 7)
- `query_ordens.sql.example` – modelo da consulta
- `.env.example` – modelo da configuração

## Configurar

```bash
cp .env.example .env
chmod 600 .env
cp query_ordens.sql.example query_ordens.sql
```

Edite o `.env` (endereço do OSM, usuário, senha e caminhos do Oracle) e troque os `<...>` da consulta. `.env` e `query_ordens.sql` ficam fora do git. O script e o Java se recusam a rodar se o `.env` estiver com permissão aberta.

Use `OSM_URL` com `https://` sempre que o servidor permitir; com `http://` a senha trafega em texto claro e o Java registra um aviso no log.

## Compilar

Os `.class` não são versionados. Compile com o mesmo Java do servidor, ou use `-source 7 -target 7` num JDK 8:

```bash
javac -source 7 -target 7 -encoding UTF-8 ProcessaOrdensOSM.java
```

## Usar

```bash
./run_once.sh                  # roda de verdade
./run_once.sh --dry-run        # consulta o Oracle e só loga, não envia nada
./run_once.sh --order 123,45   # uma ordem só, sem consultar o Oracle
```

Logs: `log.txt` (uma linha por ação) e `run_once.log` (script). Código de saída: `0` ok, `1` alguma ordem com erro, `2` erro fatal, `3` já tem outra execução rodando.
