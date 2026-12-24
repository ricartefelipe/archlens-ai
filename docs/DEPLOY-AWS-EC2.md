# Deploy na AWS (EC2 dedicada) — ArchLens AI

Piloto e produção inicial usando **EC2 + Docker Compose + Nginx + Keycloak OIDC**, no mesmo padrão do [Fluxe B2B Suite](../../fluxe-b2b-suite/docs/DEPLOY-AWS-EC2.md) e [ComercialCloud](../../comercial-cloud/docs/DEPLOY-AWS-EC2.md).

**Instância separada** — key pair e security group próprios (`archlens-deploy` / `archlens-prod-sg`).

---

## Arquitetura (um host)

| Rota | Serviço |
|------|---------|
| `/` | Frontend Next.js |
| `/v1/*` | Backend Quarkus |
| `/q/*` | Health, metrics, Swagger |
| `/auth/*` | Keycloak 26 (OIDC + PKCE) |
| `/health` | Alias → `/q/health` |

Serviços internos (não expostos): Postgres+pgvector, RabbitMQ, worker-ai.

---

## Pré-requisitos

| Item | Detalhe |
|------|---------|
| AWS CLI | Configurado (`aws configure`) |
| SSH | Região `sa-east-1` (ou `AWS_REGION`) |
| Python 3 | `python3` na máquina que implanta: o gerador do realm o usa para conferir o JSON |
| OpenAI (opcional) | `OPENAI_API_KEY` em `.env.aws-pilot` para LLM/embeddings reais |

---

## Passo a passo (piloto)

### 1. Provisionar EC2

```bash
cd archlens-ai
chmod +x scripts/*.sh
./scripts/aws-provision-archlens-ec2.sh
```

Cria EC2 `t3.small` (free tier sa-east-1) ou `t3.large` (recomendado p/ produção), 80 GB, Amazon Linux 2023.

### 2. Validar DNS piloto (sslip.io)

```bash
source .aws-deploy/last-ec2.env
./scripts/aws-setup-dns-auto.sh
```

### 3. Deploy da stack

```bash
./scripts/aws-deploy-archlens-ec2.sh
```

Gera `.env.aws-pilot`, realm Keycloak, build Docker na EC2 (~20–35 min).

### 4. HTTPS (Let's Encrypt)

```bash
CERTBOT_EMAIL=seu@email.com ./scripts/aws-setup-tls-ec2.sh
```

Atualiza URLs HTTPS, regenera realm, rebuild frontend e recria serviços.

### 5. Validar

```bash
./scripts/aws-pilot-smoke.sh
```

Browser:

- App: `https://<PILOT_DOMAIN>/login` (OIDC PKCE)
- Keycloak admin: `https://<PILOT_DOMAIN>/auth/admin`

**Login demo (realm importado):**

| E-mail | Senha | Perfil |
|--------|-------|--------|
| `admin@archlens.dev` | `admin123` | platform admin + tenant-1 |
| `architect@archlens.dev` | `arch123` | architect, tenant-1 |
| `viewer@archlens.dev` | `view123` | viewer, tenant-2 |

---

## Keycloak

- Imagem `quay.io/keycloak/keycloak:26.0`
- Path `/auth` via Nginx
- Realm `archlens` — clients `archlens-frontend` (PKCE), `archlens-bff` (login pela API) e `archlens-api` (bearer)
- Claims JWT: `tenant_id`, `realm_roles` e `aud` com `archlens-api`

Regenerar realm para outro domínio:

```bash
./scripts/generate-keycloak-realm-prod.sh https://app.seudominio.com.br
```

Template: `infra/keycloak/realm-prod-template.json`.

### Audiência do token: ordem de implantação

A API só aceita em `/v1` token de acesso com `archlens-api` no `aud`
(`quarkus.oidc.token.audience`); sem isso, responde `401`. Quem põe esse valor no
token é o mapeador `api-audience-mapper` dos clientes `archlens-bff` (login pela API)
e `archlens-frontend` (login PKCE), declarado no template. O template também declara
o `admin-cli` do realm `archlens`, cliente embutido do Keycloak que a aplicação não usa
nesse realm, sem concessão direta e sem fluxo padrão, de modo que ele não emite token;
o do realm `master`, que o console e o `kcadm.sh` usam, não muda.

O `--import-realm` só importa realm que ainda não existe: num Keycloak já em uso,
regenerar o `realm-prod.json` e reimplantar não altera o realm. O
`scripts/aws-reimport-keycloak-realm.sh` também não serve para isso, porque apaga o
banco do Keycloak, com os usuários e as sessões criados depois do import. A ordem é
obrigatória:

1. **Realm primeiro.** Com a API anterior ainda no ar, aplique o mapeador nos dois
   clientes e declare o `admin-cli` sem concessão direta, como no template (comandos
   abaixo). A API anterior ignora o `aud`, e nada muda para quem está usando.
2. **Confira** que um login novo traz `archlens-api` no `aud` (comando abaixo).
3. **Só então implante a API** (`./scripts/aws-deploy-archlens-ec2.sh`).

Na ordem inversa, o Keycloak continua emitindo token sem `aud`, e **todo login
termina em 401** em `/v1` até o realm ser corrigido. Sessões abertas antes do passo 1
se recuperam sozinhas: o token de acesso antigo (até 1 h, `accessTokenLifespan`)
recebe 401 na API nova, o frontend renova a sessão, e o token renovado já sai com o
`aud`.

Passo 1, na EC2. O `kcadm.sh` roda dentro do container do Keycloak e entra no realm
`master` com o usuário e a senha de administração que o próprio container recebeu
(`KEYCLOAK_ADMIN` e `KEYCLOAK_ADMIN_PASSWORD`), sem a senha passar pela linha de
comando; se a senha foi trocada no console depois da primeira subida, rode o
`config credentials` sem `-T` e sem o `KC_CLI_PASSWORD`, e digite-a quando pedida:

```bash
cd /opt/archlens/archlens-ai
CF="--env-file .env.aws-pilot -f docker-compose.prod.yml -f docker-compose.prod.tls.yml"  # sem TLS, sem o último -f
KCADM="sudo docker-compose $CF exec -T keycloak /opt/keycloak/bin/kcadm.sh"

sudo docker-compose $CF exec -T keycloak sh -c 'KC_CLI_PASSWORD="$KEYCLOAK_ADMIN_PASSWORD" \
  /opt/keycloak/bin/kcadm.sh config credentials --server http://localhost:8080/auth --realm master --user "$KEYCLOAK_ADMIN"'

for c in archlens-bff archlens-frontend; do
  id=$($KCADM get clients -r archlens -q clientId=$c --fields id --format csv --noquotes)
  $KCADM create clients/$id/protocol-mappers/models -r archlens \
    -s name=api-audience-mapper -s protocol=openid-connect -s protocolMapper=oidc-audience-mapper \
    -s 'config."included.client.audience"=archlens-api' \
    -s 'config."id.token.claim"=false' -s 'config."access.token.claim"=true'
done

id=$($KCADM get clients -r archlens -q clientId=admin-cli --fields id --format csv --noquotes)
$KCADM update clients/$id -r archlens -s directAccessGrantsEnabled=false
```

Pelo console (`/auth/admin`, realm `archlens`), o equivalente é: em **Clients →
archlens-bff → Client scopes → archlens-bff-dedicated → Add mapper → By
configuration → Audience**, nome `api-audience-mapper`, **Included Client Audience**
`archlens-api`, **Add to access token** ligado e **Add to ID token** desligado; o
mesmo em `archlens-frontend`; e, em **Clients → admin-cli**, **Direct access grants**
deve ficar desmarcado. Salve cada tela com **Save**.

Passo 2, na EC2. Pede e-mail e senha de um usuário do realm; a saída esperada é
`aud: archlens-api`:

```bash
read -rp 'E-mail: ' EMAIL; read -rsp 'Senha: ' SENHA; echo
EMAIL="$EMAIL" SENHA="$SENHA" python3 - <<'PY'
import base64, json, os, urllib.request
corpo = json.dumps({"email": os.environ["EMAIL"], "password": os.environ["SENHA"]}).encode()
pedido = urllib.request.Request("http://127.0.0.1:8080/public/auth/login", corpo, {"Content-Type": "application/json"})
token = json.load(urllib.request.urlopen(pedido))["accessToken"]
carga = token.split(".")[1]
print("aud:", json.loads(base64.urlsafe_b64decode(carga + "=" * (-len(carga) % 4))).get("aud"))
PY
```

Depois do passo 3, faça login na aplicação e abra a lista de projetos. Com o login
PKCE ligado (`NEXT_PUBLIC_OIDC_ENABLED=true`), confira também um login pelo
navegador, que passa pelo mapeador de `archlens-frontend`.

**Reversão.** Volte a API à versão anterior: com ela no checkout local, rode
`./scripts/aws-deploy-archlens-ec2.sh`. A versão anterior aceita token com ou sem
`aud`, então o mapeador pode ficar. Removê-lo só faz sentido com a API anterior já no
ar: com a API nova, sem ele todo login volta a receber 401. Para removê-lo, com o `id`
de cada cliente, `$KCADM get clients/$id/protocol-mappers/models -r archlens` mostra
o `id` do `api-audience-mapper`, e
`$KCADM delete clients/$id/protocol-mappers/models/<id-do-mapeador> -r archlens` o
apaga. O ajuste do `admin-cli` não precisa ser desfeito: nada da aplicação depende
dele.

Em instalação nova, o realm importado do template já traz o mapeador e o `admin-cli`
sem concessão direta; basta o passo 2 depois do deploy.

**Compose local (`docker-compose.yml`).** O compose da raiz roda o backend no perfil
`prod` e guarda o banco do Keycloak no volume `pgdata`; ali também o `--import-realm`
não reimporta o `archlens-realm.json` sobre um realm que já existe. Quem já tem esse
volume e reconstrói o backend depois de atualizar o repositório
(`docker compose up -d --build`) recebe 401 em todo `/v1` até atualizar o realm. O
Keycloak desse compose é o 25.0, sem o caminho `/auth` (porta `8180` no host e `8080`
no container), e os comandos da EC2 não servem como estão. O equivalente do passo 1,
na raiz do repositório e com o Keycloak do compose no ar, usa o usuário e a senha de
administração que o próprio container recebe do `docker-compose.yml`:

```bash
KCADM="docker compose exec -T keycloak /opt/keycloak/bin/kcadm.sh"

docker compose exec -T keycloak sh -c 'KC_CLI_PASSWORD="$KEYCLOAK_ADMIN_PASSWORD" \
  /opt/keycloak/bin/kcadm.sh config credentials --server http://localhost:8080 --realm master --user "$KEYCLOAK_ADMIN"'

for c in archlens-bff archlens-frontend; do
  id=$($KCADM get clients -r archlens -q clientId=$c --fields id --format csv --noquotes)
  $KCADM create clients/$id/protocol-mappers/models -r archlens \
    -s name=api-audience-mapper -s protocol=openid-connect -s protocolMapper=oidc-audience-mapper \
    -s 'config."included.client.audience"=archlens-api' \
    -s 'config."id.token.claim"=false' -s 'config."access.token.claim"=true'
done

id=$($KCADM get clients -r archlens -q clientId=admin-cli --fields id --format csv --noquotes)
$KCADM update clients/$id -r archlens -s directAccessGrantsEnabled=false
```

Pelo console, o caminho é o mesmo do passo 1, em `http://localhost:8180/admin` (sem
`/auth`), realm `archlens`. A conferência é a do passo 2, sem mudança: o backend do
compose também responde em `127.0.0.1:8080`.

Se os dados locais forem descartáveis, recriar os volumes também resolve, porque o
Keycloak importa o `archlens-realm.json` atual na subida seguinte. Isso **apaga os
dados do Keycloak e os da aplicação**: o `pgdata` guarda os dois bancos (`keycloak` e
`archlens`), e o `-v` remove também os demais volumes do compose (`projectdata`,
`rabbitmqdata` e `redisdata`):

```bash
docker compose down -v
docker compose up -d --build
```

---

## Variáveis (`.env.aws-pilot`)

| Variável | Exemplo |
|----------|---------|
| `DOMAIN` | `54-94-52-89.sslip.io` |
| `APP_URL` | `https://54-94-52-89.sslip.io` |
| `KEYCLOAK_PUBLIC_URL` | `https://.../auth` |
| `KEYCLOAK_ISSUER_URL` | `https://.../auth/realms/archlens` |
| `POSTGRES_PASSWORD` | gerado no deploy |
| `OPENAI_API_KEY` | opcional — LLM/embeddings reais |

Ver `.env.aws-pilot.example`.

---

## Domínio próprio

1. Route 53 ou Registro.br → A record para Elastic IP da EC2
2. Atualizar `.env.aws-pilot` com domínio real
3. `./scripts/generate-keycloak-realm-prod.sh https://app.seudominio.com.br`
4. `CERTBOT_EMAIL=... ./scripts/aws-setup-tls-ec2.sh`
5. `./scripts/aws-deploy-archlens-ec2.sh` (se mudou branding/build args)

---

## Comandos úteis na EC2

```bash
ssh -i ~/.ssh/archlens-deploy.pem ec2-user@<IP>
cd /opt/archlens/archlens-ai
sudo docker-compose --env-file .env.aws-pilot -f docker-compose.prod.yml ps
sudo docker-compose --env-file .env.aws-pilot -f docker-compose.prod.yml logs -f backend
./scripts/backup-postgres.sh
```

---

## Referências

- [RUNBOOK-PRODUCAO.md](./RUNBOOK-PRODUCAO.md)
- [DEMO-SCRIPT.md](./DEMO-SCRIPT.md)
- Fluxe AWS: `fluxe-b2b-suite/docs/DEPLOY-AWS-EC2.md`
