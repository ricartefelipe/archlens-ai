#!/usr/bin/env bash
# Cria projeto demo-loja no piloto: zip sample → upload → análise.
#
# As senhas vêm de ARCHLENS_PASSWORD (architect) e ARCHLENS_ADMIN_PASSWORD (admin)
# ou, sem elas, das ARCHLENS_DEMO_*_PASSWORD que o generate-keycloak-realm-prod.sh
# grava no arquivo de segredos (.env.aws-pilot, ou ENV_FILE). Não há senha padrão.
#
# Uso:
#   ./scripts/seed-demo-loja.sh                     # piloto: BASE e senhas do .env.aws-pilot
#   BASE=https://app.seudominio.com.br ./scripts/seed-demo-loja.sh
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
SAMPLE_DIR="$ROOT/samples/demo-loja"
ZIP_FILE="/tmp/demo-loja-$$.zip"
ENV_FILE="${ENV_FILE:-$ROOT/.env.aws-pilot}"

# Valor de NOME no arquivo de segredos (vale a última linha), sem executar o arquivo.
ler_segredo() {
  local linha valor=""
  [[ -f "$ENV_FILE" ]] || return 0
  while IFS= read -r linha || [[ -n "$linha" ]]; do
    [[ "$linha" == "$1="* ]] && valor="${linha#*=}"
  done < "$ENV_FILE"
  printf '%s' "$valor"
}

BASE="${BASE:-}"
if [[ -z "$BASE" ]]; then
  BASE="$(ler_segredo APP_URL)"
fi
if [[ -z "$BASE" && -f "$ROOT/.aws-deploy/last-ec2.env" ]]; then
  # shellcheck disable=SC1091
  source "$ROOT/.aws-deploy/last-ec2.env"
  BASE="http://${PILOT_DOMAIN:-$PUBLIC_IP}"
fi
BASE="${BASE:-http://localhost:8080}"

EMAIL="${ARCHLENS_EMAIL:-architect@archlens.dev}"
PASSWORD="${ARCHLENS_PASSWORD:-$(ler_segredo ARCHLENS_DEMO_ARCHITECT_PASSWORD)}"
ADMIN_EMAIL="${ARCHLENS_ADMIN_EMAIL:-admin@archlens.dev}"
ADMIN_PASSWORD="${ARCHLENS_ADMIN_PASSWORD:-$(ler_segredo ARCHLENS_DEMO_ADMIN_PASSWORD)}"
TENANT="${ARCHLENS_TENANT:-tenant-1}"
PROJECT_NAME="${PROJECT_NAME:-demo-loja}"

if [[ -z "$PASSWORD" || "$PASSWORD" == GERADO ]]; then
  echo "Sem senha para $EMAIL: defina ARCHLENS_PASSWORD ou gere o realm, que grava ARCHLENS_DEMO_ARCHITECT_PASSWORD em $ENV_FILE." >&2
  exit 1
fi
if [[ -z "$ADMIN_PASSWORD" || "$ADMIN_PASSWORD" == GERADO ]]; then
  echo "Sem senha para $ADMIN_EMAIL: defina ARCHLENS_ADMIN_PASSWORD ou gere o realm, que grava ARCHLENS_DEMO_ADMIN_PASSWORD em $ENV_FILE." >&2
  exit 1
fi

cleanup() { rm -f "$ZIP_FILE"; }
trap cleanup EXIT

if [[ ! -d "$SAMPLE_DIR" ]]; then
  echo "Sample não encontrado: $SAMPLE_DIR" >&2
  exit 1
fi

echo "▸ Empacotando sample"
(
  cd "$SAMPLE_DIR"
  zip -qr "$ZIP_FILE" .
)

# O corpo do login vai pela entrada padrão do curl: a senha não aparece na linha de comando.
login() {
  local user=$1 pass=$2
  LOGIN_EMAIL="$user" LOGIN_PASSWORD="$pass" python3 -c \
    'import json, os; print(json.dumps({"email": os.environ["LOGIN_EMAIL"], "password": os.environ["LOGIN_PASSWORD"]}))' \
    | curl -sf -X POST "$BASE/public/auth/login" \
        -H 'Content-Type: application/json' \
        --data-binary @- \
    || { echo "Login de $user falhou em $BASE: senha recusada ou API fora do ar." >&2; return 1; }
}

echo "▸ Login admin (libera quota se necessário)"
ADMIN_JSON=$(login "$ADMIN_EMAIL" "$ADMIN_PASSWORD")
ADMIN_TOKEN=$(python3 -c "import json,sys; print(json.load(sys.stdin)['accessToken'])" <<<"$ADMIN_JSON")

USAGE=$(curl -sf "$BASE/v1/account/usage" \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "X-Tenant-Id: $TENANT")
PROJECTS_USED=$(python3 -c "import json,sys; print(json.load(sys.stdin)['projectsUsed'])" <<<"$USAGE")
PROJECTS_LIMIT=$(python3 -c "import json,sys; print(json.load(sys.stdin)['projectsLimit'])" <<<"$USAGE")
PLAN=$(python3 -c "import json,sys; print(json.load(sys.stdin)['plan'])" <<<"$USAGE")

if [[ "$PLAN" == "PILOT" && "$PROJECTS_USED" -ge "$PROJECTS_LIMIT" ]]; then
  echo "▸ Plano PILOT com projeto cheio — upgrade para DIAGNOSTICO"
  curl -sf -X PUT "$BASE/v1/admin/tenants/$TENANT/plan" \
    -H "Authorization: Bearer $ADMIN_TOKEN" \
    -H "X-Tenant-Id: $TENANT" \
    -H 'Content-Type: application/json' \
    -d '{"plan":"DIAGNOSTICO","notes":"Demo demo-loja"}' >/dev/null
fi

echo "▸ Login architect"
USER_JSON=$(login "$EMAIL" "$PASSWORD")
TOKEN=$(python3 -c "import json,sys; print(json.load(sys.stdin)['accessToken'])" <<<"$USER_JSON")

echo "▸ Criando projeto $PROJECT_NAME"
PROJECT=$(curl -sf -X POST "$BASE/v1/projects" \
  -H "Authorization: Bearer $TOKEN" \
  -H "X-Tenant-Id: $TENANT" \
  -H 'Content-Type: application/json' \
  -d "{\"name\":\"$PROJECT_NAME\",\"description\":\"Sample ArchLens — loja fictícia\"}")
PROJECT_ID=$(python3 -c "import json,sys; print(json.load(sys.stdin)['id'])" <<<"$PROJECT")

echo "▸ Upload $(du -h "$ZIP_FILE" | cut -f1)"
curl -sf -X POST "$BASE/v1/projects/$PROJECT_ID/upload" \
  -H "Authorization: Bearer $TOKEN" \
  -H "X-Tenant-Id: $TENANT" \
  -F "file=@$ZIP_FILE;type=application/zip" >/dev/null

echo "▸ Aguardando ingestão (READY)"
for _ in $(seq 1 60); do
  STATUS=$(curl -sf "$BASE/v1/projects/$PROJECT_ID" \
    -H "Authorization: Bearer $TOKEN" \
    -H "X-Tenant-Id: $TENANT" | python3 -c "import json,sys; print(json.load(sys.stdin)['status'])")
  if [[ "$STATUS" == "READY" ]]; then
    break
  fi
  if [[ "$STATUS" == "FAILED" ]]; then
    echo "Ingestão falhou" >&2
    exit 1
  fi
  sleep 5
done

echo "▸ Iniciando análise"
ANALYSIS=$(curl -sf -X POST "$BASE/v1/projects/$PROJECT_ID/analyses" \
  -H "Authorization: Bearer $TOKEN" \
  -H "X-Tenant-Id: $TENANT")
ANALYSIS_ID=$(python3 -c "import json,sys; print(json.load(sys.stdin)['id'])" <<<"$ANALYSIS")

echo "▸ Aguardando análise"
for _ in $(seq 1 90); do
  A=$(curl -sf "$BASE/v1/projects/$PROJECT_ID/analyses/$ANALYSIS_ID" \
    -H "Authorization: Bearer $TOKEN" \
    -H "X-Tenant-Id: $TENANT")
  STATUS=$(python3 -c "import json,sys; print(json.load(sys.stdin)['status'])" <<<"$A")
  if [[ "$STATUS" == "COMPLETED" ]]; then
    RISKS=$(python3 -c "import json,sys; print(len(json.load(sys.stdin).get('risks',[])))" <<<"$A")
    SUMMARY=$(python3 -c "import json,sys; print(json.load(sys.stdin).get('summary','')[:120])" <<<"$A")
    echo ""
    echo "✔ Demo pronto"
    echo "  Projeto:  $BASE/projects/$PROJECT_ID"
    echo "  Análise:  $BASE/projects/$PROJECT_ID/analyses/$ANALYSIS_ID"
    echo "  Chat:     $BASE/projects/$PROJECT_ID/chat?analysisId=$ANALYSIS_ID"
    echo "  Export:   $BASE/v1/projects/$PROJECT_ID/analyses/$ANALYSIS_ID/report?format=pdf"
    echo "  Riscos:   $RISKS — ${SUMMARY}"
    echo "  Login:    $EMAIL"
    exit 0
  fi
  if [[ "$STATUS" == "FAILED" ]]; then
    echo "Análise falhou" >&2
    exit 1
  fi
  sleep 10
done

echo "Análise ainda em andamento: $BASE/projects/$PROJECT_ID/analyses/$ANALYSIS_ID" >&2
exit 0
