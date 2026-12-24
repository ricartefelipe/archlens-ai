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

Gera `.env.aws-pilot`, realm Keycloak (com as senhas dos [usuários de demonstração](#usuários-de-demonstração)), build Docker na EC2 (~20–35 min).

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

**Login demo (realm importado):** `admin@archlens.dev`, `architect@archlens.dev` e
`viewer@archlens.dev`, com as senhas geradas no deploy; ver
[Usuários de demonstração](#usuários-de-demonstração).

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
| `KEYCLOAK_BFF_CLIENT_SECRET` | gerado no deploy (secret do client `archlens-bff`) |
| `ARCHLENS_DEMO_ADMIN_PASSWORD`, `ARCHLENS_DEMO_ARCHITECT_PASSWORD`, `ARCHLENS_DEMO_VIEWER_PASSWORD` | gerados no deploy ([usuários de demonstração](#usuários-de-demonstração)) |
| `OPENAI_API_KEY` | opcional — LLM/embeddings reais |

Ver `.env.aws-pilot.example`.

---

## Usuários de demonstração

O realm gerado do template traz três usuários, usados no roteiro de demonstração e pelo
`scripts/seed-demo-loja.sh`:

| E-mail | Papéis do realm | Tenant |
|--------|-----------------|--------|
| `admin@archlens.dev` | `admin` (platform admin) e `architect` | `tenant-1` |
| `architect@archlens.dev` | `architect` | `tenant-1` |
| `viewer@archlens.dev` | `viewer` | `tenant-2` |

As senhas não ficam no repositório. No template, cada uma é um marcador
(`${ARCHLENS_DEMO_ADMIN_PASSWORD}`, `${ARCHLENS_DEMO_ARCHITECT_PASSWORD}` e
`${ARCHLENS_DEMO_VIEWER_PASSWORD}`), que o `scripts/generate-keycloak-realm-prod.sh`
(chamado pelo deploy e pelo `aws-setup-tls-ec2.sh`) preenche com a variável de mesmo nome
do `.env.aws-pilot`. A que faltar, ou estiver como `GERADO`, é gerada ali
(`openssl rand -hex 24`, 48 caracteres) e gravada no arquivo; as gerações seguintes
reaproveitam o que já está lá, e reimplantar não troca senha. O secret do `archlens-bff`
(`KEYCLOAK_BFF_CLIENT_SECRET`) segue a mesma regra. O script não imprime esses valores nem
os passa na linha de comando de outro programa, e deixa o `.env.aws-pilot` e o
`infra/keycloak/realm-prod.json` com permissão 600; os dois ficam fora do controle de
versão.

**Onde ficam.** No `.env.aws-pilot` da máquina que implanta (raiz do repositório) e na
cópia que o deploy envia à EC2, `/opt/archlens/archlens-ai/.env.aws-pilot`, junto com as
demais senhas da implantação; o realm gerado vai para
`/opt/archlens/archlens-ai/infra/keycloak/realm-prod.json`. Para lê-las, em qualquer dos
dois lugares:

```bash
grep '^ARCHLENS_DEMO_' .env.aws-pilot
```

O Keycloak do container roda com o uid 1000 e lê o `realm-prod.json` pela montagem do
compose: com permissão 600, o arquivo precisa pertencer a esse uid na EC2. O `rsync` do
deploy o grava como o usuário do SSH; confira com `id -u ec2-user`, que deve dar `1000`.

O `scripts/seed-demo-loja.sh` lê do mesmo arquivo as senhas de `admin@` e `architect@`
(ou usa `ARCHLENS_ADMIN_PASSWORD` e `ARCHLENS_PASSWORD`, se definidas) e falha se não
houver senha; não existe senha padrão.

### Trocar as senhas

**Instalação nova** (o Keycloak ainda não tem o realm `archlens`): mude os valores no
`.env.aws-pilot`, ou ponha `GERADO` para gerar outros, e rode o deploy; o realm sai com
eles e é importado na primeira subida.

**Keycloak já em uso.** O `--import-realm` só importa realm que ainda não existe: o deploy
grava as senhas no `.env.aws-pilot` e no `realm-prod.json`, mas o Keycloak continua com as
que tinha. Numa instalação anterior a esta mudança, o primeiro deploy depois dela gera as
três senhas, e elas só passam a valer no passo 3.

1. Para trocar, na máquina que implanta, ponha `GERADO` nas três variáveis (ou os valores
   que quiser) e gere o realm de novo. Para só aplicar as que o deploy acabou de gerar,
   pule este passo.

   ```bash
   sed -i 's/^\(ARCHLENS_DEMO_[A-Z]*_PASSWORD\)=.*/\1=GERADO/' .env.aws-pilot
   ./scripts/generate-keycloak-realm-prod.sh "$(grep '^APP_URL=' .env.aws-pilot | cut -d= -f2-)"
   ```

2. Leve os dois arquivos à EC2. O `./scripts/aws-deploy-archlens-ec2.sh` faz isso, e
   também reconstrói as imagens; para copiar só os arquivos:

   ```bash
   source .aws-deploy/last-ec2.env
   scp -p -i "$KEY_FILE" .env.aws-pilot "ec2-user@$PUBLIC_IP:/opt/archlens/archlens-ai/.env.aws-pilot"
   scp -p -i "$KEY_FILE" infra/keycloak/realm-prod.json "ec2-user@$PUBLIC_IP:/opt/archlens/archlens-ai/infra/keycloak/realm-prod.json"
   ```

3. Na EC2, aplique ao Keycloak as senhas do `.env.aws-pilot`. O `kcadm.sh` roda dentro
   do container e entra no realm `master` com o usuário e a senha de administração que o
   próprio container recebeu (`KEYCLOAK_ADMIN` e `KEYCLOAK_ADMIN_PASSWORD`); cada senha
   sai do arquivo pela entrada padrão do `kcadm.sh`, sem passar pela linha de comando. Se a
   senha de administração foi trocada no console depois da primeira subida, rode o
   `config credentials` sem `-T` e sem o `KC_CLI_PASSWORD`, e digite-a quando pedida.

   ```bash
   cd /opt/archlens/archlens-ai
   CF="--env-file .env.aws-pilot -f docker-compose.prod.yml -f docker-compose.prod.tls.yml"  # sem TLS, sem o último -f
   KCADM="sudo docker-compose $CF exec -T keycloak /opt/keycloak/bin/kcadm.sh"

   sudo docker-compose $CF exec -T keycloak sh -c 'KC_CLI_PASSWORD="$KEYCLOAK_ADMIN_PASSWORD" \
     /opt/keycloak/bin/kcadm.sh config credentials --server http://localhost:8080/auth --realm master --user "$KEYCLOAK_ADMIN"'

   for papel in admin architect viewer; do
     id=$($KCADM get users -r archlens -q username="$papel@archlens.dev" -q exact=true --fields id --format csv --noquotes)
     python3 - "$papel" <<'PY' | $KCADM update "users/$id/reset-password" -r archlens -n -f -
   import json, sys
   nome = "ARCHLENS_DEMO_%s_PASSWORD" % sys.argv[1].upper()
   valores = [l.rstrip("\n").split("=", 1)[1] for l in open(".env.aws-pilot") if l.startswith(nome + "=")]
   if not valores or valores[-1] in ("", "GERADO"):
       sys.exit(nome + " ausente do .env.aws-pilot")
   print(json.dumps({"type": "password", "value": valores[-1], "temporary": False}))
   PY
   done
   ```

4. Confira, na EC2: cada usuário entra pela API com a senha do arquivo. A saída esperada é
   `200` nos três.

   ```bash
   python3 - <<'PY'
   import json, urllib.error, urllib.request
   env = dict(l.rstrip("\n").split("=", 1) for l in open(".env.aws-pilot") if "=" in l and not l.startswith("#"))
   for papel in ("admin", "architect", "viewer"):
       corpo = {"email": papel + "@archlens.dev", "password": env["ARCHLENS_DEMO_%s_PASSWORD" % papel.upper()]}
       pedido = urllib.request.Request("http://127.0.0.1:8080/public/auth/login", json.dumps(corpo).encode(),
                                       {"Content-Type": "application/json"})
       try:
           status = urllib.request.urlopen(pedido).status
       except urllib.error.HTTPError as erro:
           status = erro.code
       print(papel + "@archlens.dev:", status)
   PY
   ```

Pelo console (`/auth/admin`, realm `archlens`), o equivalente do passo 3 é, para cada
usuário: **Users** → e-mail do usuário → aba **Credentials** → **Reset password**, com
**Temporary** desligado. Use a senha do `.env.aws-pilot`; se digitar outra, grave-a também
na variável correspondente (na máquina que implanta) e gere o realm de novo, para o seed e
uma futura reimportação usarem a mesma.

O `scripts/aws-reimport-keycloak-realm.sh` recria o banco do Keycloak e importa o
`realm-prod.json` que estiver na EC2: os usuários voltam com as senhas da última geração.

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
