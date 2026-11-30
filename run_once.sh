#!/bin/bash
#
# run_once.sh - uma execucao da automacao "Accept/Complete" de ordens do OSM.
#
# Uso:
#   ./run_once.sh                      # uso real: consulta o Oracle -> processa todas as ordens
#   ./run_once.sh --order 1234,5       # TESTE: processa so essa ordem (NAO consulta o Oracle)
#   ./run_once.sh --dry-run            # consulta o Oracle e loga o que faria, sem enviar nada ao OSM
#   ./run_once.sh --dry-run --order 1234,5
#
# Configuracao: tudo vem do arquivo .env (veja .env.example), que nao vai para o git e
# precisa ter permissao 600. Nada de endereco, usuario ou senha fica neste script.
#
# Codigos de saida: 0 ok | 1 alguma ordem com erro | 2 erro fatal | 3 outra execucao em andamento

set -u
umask 077                               # tudo que o script cria fica so para o dono

BASE_DIR="$(cd "$(dirname "$0")" && pwd)"
ENV_FILE="$BASE_DIR/.env"
CLASSE="ProcessaOrdensOSM"

QUERY_FILE="$BASE_DIR/query_ordens.sql"
ORDENS_FILE="$BASE_DIR/ordens_pendentes.txt"
LOG_FILE="$BASE_DIR/log.txt"            # log por ordem (gerado pelo Java)
RUN_LOG="$BASE_DIR/run_once.log"        # log desta orquestracao (shell)
LOCK_DIR="$BASE_DIR/.lock"

SQLPLUS_TIMEOUT=600                     # segundos (usa 'timeout' se existir)
HTTP_CONNECT_TIMEOUT_MS=30000
HTTP_READ_TIMEOUT_MS=180000

ORDEM_TESTE=""
DRY_RUN="false"
while [ $# -gt 0 ]; do
    case "$1" in
        --order|-t|--test)
            [ $# -ge 2 ] || { echo "Uso: $0 [--dry-run] [--order orderid,histid]" >&2; exit 2; }
            ORDEM_TESTE="$2"; shift 2 ;;
        --dry-run)
            DRY_RUN="true"; shift ;;
        *)
            echo "Uso: $0 [--dry-run] [--order orderid,histid]" >&2; exit 2 ;;
    esac
done

log() {
    echo "$(date '+%Y-%m-%d %H:%M:%S') [$$] $*" >> "$RUN_LOG"
}

# ------------------------------- helpers ----------------------------------
# Le CHAVE=valor do .env sem executar o arquivo (nao usa source).
get_env() {
    grep -E "^$1=" "$ENV_FILE" 2>/dev/null | head -1 | cut -d= -f2- | tr -d '\r' \
        | sed -e 's/^"\(.*\)"$/\1/' -e "s/^'\(.*\)'\$/\1/"
}

# Permissoes do arquivo, ex: -rw-------
perms() { ls -ld "$1" 2>/dev/null | cut -c1-10; }

# Retorna 0 se o processo existe (kill -0 falha com EPERM para processo de outro usuario; ps -p cobre isso).
pid_vivo() {
    kill -0 "$1" 2>/dev/null || ps -p "$1" >/dev/null 2>&1
}

# ------------------------------- lock -------------------------------------
# mkdir e atomico. O pid e gravado em arquivo temporario e movido (mv) para dentro do
# lock, entao quem le nunca ve o pid pela metade. Lock orfao e removido por rename atomico.
LOCK_MINE=0

libera_lock() {
    [ "$LOCK_MINE" = "1" ] || return 0
    rm -f "$LOCK_DIR"/* 2>/dev/null
    rmdir "$LOCK_DIR" 2>/dev/null
}
trap libera_lock EXIT
trap 'log "Interrompido por sinal"; exit 2' INT TERM HUP

adquire_lock() {
    tentativa=0
    while [ "$tentativa" -lt 6 ]; do
        if mkdir "$LOCK_DIR" 2>/dev/null; then
            LOCK_MINE=1
            echo "$$" > "$LOCK_DIR/pid.tmp" && mv "$LOCK_DIR/pid.tmp" "$LOCK_DIR/pid"
            return 0
        fi
        OUTRO_PID="$(cat "$LOCK_DIR/pid" 2>/dev/null)"
        if [ -z "$OUTRO_PID" ]; then
            # dono acabou de criar o lock e ainda nao gravou o pid (ou o lock sumiu): espera um pouco
            tentativa=$((tentativa + 1))
            sleep 1
            continue
        fi
        if pid_vivo "$OUTRO_PID"; then
            log "Outra execucao em andamento (pid $OUTRO_PID). Saindo sem rodar."
            return 1
        fi
        # lock orfao: rename atomico, so um processo consegue; depois tenta o mkdir de novo
        log "Lock orfao encontrado (pid '${OUTRO_PID}' nao existe). Removendo."
        if mv "$LOCK_DIR" "$LOCK_DIR.orfao.$$" 2>/dev/null; then
            rm -rf "$LOCK_DIR.orfao.$$"
        fi
        tentativa=$((tentativa + 1))
    done
    log "ERRO: nao consegui obter o lock em $LOCK_DIR"
    return 2
}

adquire_lock
RC_LOCK=$?
[ "$RC_LOCK" -eq 0 ] || exit $(( RC_LOCK == 1 ? 3 : 2 ))

cd "$BASE_DIR" || exit 2
if [ -n "$ORDEM_TESTE" ]; then MODO="teste"; else MODO="lote"; fi
log "=== Inicio (modo: $MODO; dry-run=$DRY_RUN) ==="

# --------------------------- configuracao (.env) --------------------------
if [ ! -r "$ENV_FILE" ]; then
    log "ERRO: $ENV_FILE ausente ou ilegivel (copie o .env.example para .env e preencha)"
    exit 2
fi
case "$(perms "$ENV_FILE")" in
    ????------) : ;;
    *) log "ERRO: permissao do .env muito aberta (use chmod 600)"; exit 2 ;;
esac

JAVA_BIN="$(get_env JAVA_BIN)";                 JAVA_BIN="${JAVA_BIN:-java}"
STATUS_COMPLETE="$(get_env STATUS_COMPLETE)";   STATUS_COMPLETE="${STATUS_COMPLETE:-sucesso}"

# --------------------------- pre-requisitos -------------------------------
for C in "$CLASSE" "$CLASSE\$LoginException" "$CLASSE\$OMSException" "$CLASSE\$Resposta"; do
    if [ ! -r "$BASE_DIR/$C.class" ]; then
        log "ERRO: $C.class ausente em $BASE_DIR (compile o .java, veja o README)"
        exit 2
    fi
done

# --------------------- consulta Oracle (so modo lote) ---------------------
if [ -z "$ORDEM_TESTE" ]; then
    ORACLE_PROFILE="$(get_env ORACLE_PROFILE)"
    DB_CONN_FILE="$(get_env DB_CONN_FILE)"
    if [ -z "$ORACLE_PROFILE" ] || [ -z "$DB_CONN_FILE" ]; then
        log "ERRO: ORACLE_PROFILE e DB_CONN_FILE precisam estar definidos no .env"
        exit 2
    fi
    if [ ! -r "$ORACLE_PROFILE" ] || [ ! -r "$DB_CONN_FILE" ]; then
        log "ERRO: ORACLE_PROFILE ou DB_CONN_FILE ausente/ilegivel"
        exit 2
    fi
    if [ ! -r "$QUERY_FILE" ]; then
        log "ERRO: $QUERY_FILE ausente (copie o query_ordens.sql.example e ajuste)"
        exit 2
    fi

    # O profile e executado (source): nao pode ser gravavel por grupo/outros.
    P="$(perms "$ORACLE_PROFILE")"
    if [ "$(echo "$P" | cut -c6)" = "w" ] || [ "$(echo "$P" | cut -c9)" = "w" ]; then
        log "ERRO: ORACLE_PROFILE gravavel por grupo/outros; ajuste as permissoes"
        exit 2
    fi
    # A string de conexao tem usuario/senha: nao pode ser acessivel a outros.
    if [ "$(perms "$DB_CONN_FILE" | cut -c8-10)" != "---" ]; then
        log "ERRO: DB_CONN_FILE acessivel a outros usuarios (use chmod 600 ou 640)"
        exit 2
    fi
    # Deve ser uma unica linha, sem caracteres de controle (evita injetar comandos no sqlplus).
    if [ "$(wc -l < "$DB_CONN_FILE" | tr -d ' ')" -gt 1 ] \
       || tr -d '\r\n' < "$DB_CONN_FILE" | grep -q '[[:cntrl:]]'; then
        log "ERRO: DB_CONN_FILE em formato invalido (esperado uma unica linha)"
        exit 2
    fi

    # shellcheck disable=SC1090
    . "$ORACLE_PROFILE"

    if ! command -v sqlplus >/dev/null 2>&1; then
        log "ERRO: sqlplus nao encontrado no PATH apos carregar o profile"
        exit 2
    fi

    # Arquivos temporarios ficam dentro do lock (diretorio privado, removido na saida).
    # A query pode ter acentos; se o NLS_LANG nao for UTF8, converte uma copia para ISO-8859-1.
    QUERY_EXEC="$QUERY_FILE"
    case "${NLS_LANG:-}" in
        *UTF8*|*utf8*) : ;;
        *)
            if command -v iconv >/dev/null 2>&1; then
                if iconv -f UTF-8 -t ISO-8859-1 "$QUERY_FILE" > "$LOCK_DIR/query.sql" 2>/dev/null; then
                    QUERY_EXEC="$LOCK_DIR/query.sql"
                fi
            else
                log "AVISO: NLS_LANG='${NLS_LANG:-}' nao e UTF8 e iconv nao existe; query enviada em UTF-8"
            fi ;;
    esac

    TIMEOUT_CMD=""
    command -v timeout >/dev/null 2>&1 && TIMEOUT_CMD="timeout $SQLPLUS_TIMEOUT"

    SQL_OUT="$LOCK_DIR/sql_out"
    # Credencial vai pelo stdin (nao aparece em ps nem em log).
    {
        echo "WHENEVER SQLERROR EXIT FAILURE"
        echo "WHENEVER OSERROR EXIT FAILURE"
        printf 'CONNECT %s\n' "$(cat "$DB_CONN_FILE")"
        echo "SET PAGESIZE 0"
        echo "SET HEADING OFF"
        echo "SET FEEDBACK OFF"
        echo "SET VERIFY OFF"
        echo "SET ECHO OFF"
        echo "SET TAB OFF"
        echo "SET TRIMOUT ON"
        echo "SET TRIMSPOOL ON"
        echo "SET LINESIZE 32767"
        echo "SET WRAP ON"
        echo "SET NEWPAGE NONE"
        echo "SET COLSEP '|'"
        echo "@\"$QUERY_EXEC\""
        echo "EXIT"
    } | $TIMEOUT_CMD sqlplus -s -L /nolog > "$SQL_OUT" 2>&1
    RC=$?

    if [ $RC -ne 0 ] || grep -qE '^(ORA|SP2|TNS)-[0-9]+' "$SQL_OUT"; then
        log "ERRO: sqlplus falhou (rc=$RC). Mensagens:"
        # linhas com '/' ou '@' podem ecoar a string de conexao: nao vao para o log
        grep -E '^(ORA|SP2|TNS)-[0-9]+' "$SQL_OUT" | grep -v '[/@]' | head -20 >> "$RUN_LOG"
        exit 2
    fi

    # Ultima coluna = "orderid,histid". Pega so linhas que terminam nesse padrao.
    grep -oE '[0-9]+,[0-9]+[[:space:]]*$' "$SQL_OUT" | tr -d ' \t\r' | awk '!vistos[$0]++' > "$ORDENS_FILE"
    rm -f "$SQL_OUT"        # saida completa do SELECT nao precisa ficar em disco
    QTD=$(wc -l < "$ORDENS_FILE" | tr -d ' ')
    log "Consulta OK: $QTD ordem(ns) em $ORDENS_FILE"

    if [ "$QTD" -eq 0 ]; then
        log "Nada a processar."
        exit 0
    fi
fi

# ------------------------------- Java -------------------------------------
JAVA_OPTS=(
    "-Dosm.status=$STATUS_COMPLETE"
    "-Dosm.dryRun=$DRY_RUN"
    "-Dosm.envFile=$ENV_FILE"               # OSM_URL, OSM_USER e OSM_PASS
    "-Dsun.net.client.defaultConnectTimeout=$HTTP_CONNECT_TIMEOUT_MS"
    "-Dsun.net.client.defaultReadTimeout=$HTTP_READ_TIMEOUT_MS"
    "-Djava.awt.headless=true"
)

if [ -n "$ORDEM_TESTE" ]; then
    "$JAVA_BIN" "${JAVA_OPTS[@]}" -cp "$BASE_DIR" "$CLASSE" --order "$ORDEM_TESTE" "$LOG_FILE" >> "$RUN_LOG" 2>&1
else
    "$JAVA_BIN" "${JAVA_OPTS[@]}" -cp "$BASE_DIR" "$CLASSE" "$ORDENS_FILE" "$LOG_FILE" >> "$RUN_LOG" 2>&1
fi
RC=$?
log "=== Fim (java rc=$RC) ==="
exit $RC
