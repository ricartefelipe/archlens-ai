#!/usr/bin/env bash
# Gera realm Keycloak de produção/piloto a partir do template.
#
# Os segredos do realm (o secret do client archlens-bff e as senhas dos usuários
# de demonstração) vêm do arquivo de segredos da implantação, o mesmo que o
# compose recebe com --env-file: o valor que já estiver lá é reaproveitado; o que
# faltar, ou estiver como GERADO, é gerado aqui e gravado nele. Nenhum segredo é
# impresso nem passa pela linha de comando de outro processo, e o realm gerado e
# o arquivo de segredos ficam com permissão 600. O realm só substitui o anterior
# se for JSON válido, conferido com o python3.
#
# Uso:
#   ./scripts/generate-keycloak-realm-prod.sh https://app.seudominio.com.br
#   APP_URL=https://app.seudominio.com.br ./scripts/generate-keycloak-realm-prod.sh
#   ENV_FILE=/caminho/.env.aws-pilot ./scripts/generate-keycloak-realm-prod.sh https://app.seudominio.com.br
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
TEMPLATE="$ROOT/infra/keycloak/realm-prod-template.json"
OUTPUT="$ROOT/infra/keycloak/realm-prod.json"
ENV_FILE="${ENV_FILE:-$ROOT/.env.aws-pilot}"

# Segredos que o template marca como ${NOME}.
SEGREDOS=(
  KEYCLOAK_BFF_CLIENT_SECRET
  ARCHLENS_DEMO_ADMIN_PASSWORD
  ARCHLENS_DEMO_ARCHITECT_PASSWORD
  ARCHLENS_DEMO_VIEWER_PASSWORD
)

APP_URL="${1:-${APP_URL:-}}"
if [[ -z "$APP_URL" ]]; then
  echo "Uso: $0 https://seu-dominio" >&2
  echo "  ou APP_URL=https://seu-dominio $0" >&2
  exit 1
fi

APP_URL="${APP_URL%/}"

if [[ ! -f "$TEMPLATE" ]]; then
  echo "Template não encontrado: $TEMPLATE" >&2
  exit 1
fi

if [[ ! -f "$ENV_FILE" ]]; then
  echo "Arquivo de segredos não encontrado: $ENV_FILE" >&2
  echo "  O ./scripts/aws-deploy-archlens-ec2.sh cria esse arquivo; à mão, copie o .env.aws-pilot.example." >&2
  exit 1
fi

if ! command -v python3 >/dev/null; then
  echo "python3 não encontrado: o script o usa para conferir o realm gerado." >&2
  exit 1
fi

# Trocas literais em qualquer bash, inclusive o /bin/bash 3.2 do macOS: o marcador
# vai numa variável entre aspas e o valor, sem aspas, porque antes do bash 4.3 as
# aspas em volta do valor entram no resultado. Desligar o patsub_replacement (bash
# 5.2 em diante) impede que um & do valor vire o trecho encontrado.
shopt -u patsub_replacement 2>/dev/null || true

realm="$(<"$TEMPLATE")"
marcador="\${APP_URL}"
realm=${realm//"$marcador"/$APP_URL}

# Marcador que o script não conhece iria literal para o realm: recusa antes de gravar.
resto="$realm"
for nome in "${SEGREDOS[@]}"; do
  marcador="\${$nome}"
  resto=${resto//"$marcador"/}
done
if [[ "$resto" == *"\${"* ]]; then
  echo "Marcador sem valor no template: $(grep -o '[$]{[A-Za-z0-9_]*}' <<<"$resto" | sort -u | tr '\n' ' ')" >&2
  exit 1
fi

umask 077
TMP=""
trap '[[ -z "$TMP" ]] || rm -f "$TMP"' EXIT

# Valor de NOME no arquivo de segredos (vale a última linha), sem executar o arquivo.
ler_segredo() {
  local linha valor=""
  while IFS= read -r linha || [[ -n "$linha" ]]; do
    [[ "$linha" == "$1="* ]] && valor="${linha#*=}"
  done < "$ENV_FILE"
  printf '%s' "$valor"
}

# Grava NOME=valor no arquivo de segredos, no lugar da linha que já existir ou no fim.
gravar_segredo() {
  local nome=$1 valor=$2 linha achou=0
  TMP="$(mktemp "$ENV_FILE.XXXXXX")"
  while IFS= read -r linha || [[ -n "$linha" ]]; do
    if [[ "$linha" == "$nome="* ]]; then
      printf '%s=%s\n' "$nome" "$valor"
      achou=1
    else
      printf '%s\n' "$linha"
    fi
  done < "$ENV_FILE" > "$TMP"
  if (( ! achou )); then
    printf '%s=%s\n' "$nome" "$valor" >> "$TMP"
  fi
  mv -f "$TMP" "$ENV_FILE"
  TMP=""
}

# Escapa barra invertida e aspas para o valor caber numa string JSON.
json_escape() {
  local barra="\\" aspas='"' v=$1
  v=${v//"$barra"/$barra$barra}
  v=${v//"$aspas"/$barra$aspas}
  printf '%s' "$v"
}

for nome in "${SEGREDOS[@]}"; do
  valor="$(ler_segredo "$nome")"
  if [[ -z "$valor" || "$valor" == GERADO ]]; then
    valor="$(openssl rand -hex 24)"
    gravar_segredo "$nome" "$valor"
    echo "▸ $nome gerado e gravado em $ENV_FILE"
  fi
  marcador="\${$nome}"
  escapado="$(json_escape "$valor")"
  realm=${realm//"$marcador"/$escapado}
done

chmod 600 "$ENV_FILE"
TMP="$(mktemp "$OUTPUT.XXXXXX")"
printf '%s\n' "$realm" > "$TMP"
# Realm que não é JSON válido não chega ao Keycloak: o anterior fica como estava.
if ! python3 -I -m json.tool "$TMP" >/dev/null; then
  echo "Realm gerado não é JSON válido; $OUTPUT não foi alterado." >&2
  exit 1
fi
mv -f "$TMP" "$OUTPUT"
TMP=""

echo "Realm gerado: $OUTPUT (APP_URL=$APP_URL)"
echo "Segredos do realm em $ENV_FILE (permissão 600): ${SEGREDOS[*]}"
