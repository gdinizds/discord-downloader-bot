#!/usr/bin/env bash
# Renova os cookies do yt-dlp e do Cobalt guardados no Vault (secret/discord-downloader-bot/cookies).
#
# Os cookies nunca vão para o git nem para Secrets do k8s: ficam no Vault (KV v2, versionado) e
# o Vault Agent Injector os entrega aos pods:
#   - bot:    /vault/secrets/cookies.txt  (campo cookies_txt; o sidecar re-renderiza em até ~5 min)
#   - Cobalt: /vault/secrets/cookies.json (campo cobalt_json; lido no start, por isso o restart)
#
# Uso:
#   1. No navegador logado na conta SECUNDÁRIA, exporte os cookies no formato Netscape com a
#      extensão "Get cookies.txt LOCALLY". Pode exportar só o site que expirou (ex.: tiktok.com):
#      os outros sites guardados no Vault são mantidos.
#   2. Rode (o token é pedido no terminal e vai pelo stdin, nunca na linha de comando):
#        KUBECTL="ssh root@SEU_SERVIDOR snap run k8s kubectl" scripts/update-cookies.sh ~/Downloads/cookies.txt
#   3. Apague o arquivo exportado. Não clique em "Sair" nessa sessão do navegador: logout invalida
#      o sessionid exportado. Feche a janela/perfil sem deslogar.
#   Desfazer: vault kv rollback -mount=secret -version=N discord-downloader-bot/cookies
#
# Na primeira execução (Vault ainda vazio) os cookies atuais do Secret ytdlp-cookies são migrados.
#
# Variáveis:
#   KUBECTL          comando kubectl (padrão: kubectl)
#   NAMESPACE        padrão: discord-downloader-bot
#   VAULT_NAMESPACE  padrão: vault       VAULT_POD  padrão: vault-0
#   VAULT_TOKEN      token com escrita em secret/discord-downloader-bot/cookies (senão é pedido)
#   COBALT_SERVICES  serviços do Cobalt que recebem cookies (padrão: instagram,tiktok,twitter;
#                    serviços sem cookies são ignorados). Suportados: instagram, tiktok, twitter, reddit.
#   DRY_RUN=1        só mostra o resumo, sem gravar nada
set -euo pipefail

INPUT="${1:-}"
KUBECTL="${KUBECTL:-kubectl}"
NAMESPACE="${NAMESPACE:-discord-downloader-bot}"
VAULT_NAMESPACE="${VAULT_NAMESPACE:-vault}"
VAULT_POD="${VAULT_POD:-vault-0}"
VAULT_PATH="discord-downloader-bot/cookies"
COBALT_SERVICES="${COBALT_SERVICES:-instagram,tiktok,twitter}"

if [[ -z "$INPUT" || ! -f "$INPUT" ]]; then
  echo "uso: $0 cookies.txt (formato Netscape)" >&2
  exit 1
fi

umask 077
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

kc() { $KUBECTL -n "$NAMESPACE" "$@"; }

if [[ -z "${VAULT_TOKEN:-}" ]]; then
  read -rsp "VAULT_TOKEN: " VAULT_TOKEN
  echo
fi
[[ "$VAULT_TOKEN" =~ ^[A-Za-z0-9._-]+$ ]] || { echo "token inválido" >&2; exit 1; }

# Roda o script sh recebido no stdin dentro do pod do Vault. O token vai na primeira linha do
# stdin, então não aparece em argv/ps nem no histórico do shell remoto.
vault_sh() {
  { printf 'VAULT_TOKEN=%s; export VAULT_TOKEN\n' "$VAULT_TOKEN"; cat; } \
    | $KUBECTL -n "$VAULT_NAMESPACE" exec -i "$VAULT_POD" -- sh -s
}

echo "→ conferindo token do Vault"
echo 'vault token lookup >/dev/null' | vault_sh

echo "→ lendo cookies atuais do Vault"
printf 'vault kv get -mount=secret -field=cookies_txt %s 2>/dev/null || true\n' "$VAULT_PATH" \
  | vault_sh > "$WORK/current.txt"
if [[ ! -s "$WORK/current.txt" ]]; then
  echo "  Vault vazio: migrando do Secret ytdlp-cookies (se existir)"
  kc get secret ytdlp-cookies -o json 2>/dev/null \
    | python3 -c 'import base64, json, sys; sys.stdout.write(base64.b64decode(json.load(sys.stdin)["data"]["cookies.txt"]).decode())' 2>/dev/null \
    > "$WORK/current.txt" || true
fi

python3 - "$INPUT" "$WORK/current.txt" "$WORK/cookies.txt" "$WORK/cookies.json" "$COBALT_SERVICES" <<'PY'
import json, sys, time

new_path, current_path, out_txt, out_json, services = sys.argv[1:6]
services = [s.strip() for s in services.split(",") if s.strip()]
SERVICE_DOMAINS = {"instagram": "instagram.com", "tiktok": "tiktok.com", "twitter": "x.com",
                   "reddit": "reddit.com"}
REQUIRED = {"instagram": {"sessionid", "ds_user_id", "csrftoken"}, "tiktok": {"sessionid"},
            "twitter": {"auth_token", "ct0"}, "reddit": set()}


def parse(path):
    rows = []
    try:
        lines = open(path, encoding="utf-8").read().splitlines()
    except FileNotFoundError:
        return rows
    for line in lines:
        http_only = line.startswith("#HttpOnly_")
        if http_only:
            line = line[len("#HttpOnly_"):]
        if not line.strip() or line.startswith("#"):
            continue
        parts = line.split("\t")
        if len(parts) != 7:
            # copy/paste often turns the tabs into spaces; cookie fields never contain whitespace
            parts = line.split()
        if len(parts) != 7:
            continue
        rows.append(("#HttpOnly_" if http_only else "", parts))
    return rows


def base_domain(domain):
    d = domain.lstrip(".").lower()
    if d.startswith("www."):
        d = d[4:]
    labels = d.split(".")
    # google.com.br, bbc.co.uk: keep the label before the two-part public suffix
    keep = 3 if len(labels) >= 3 and len(labels[-1]) == 2 and labels[-2] in {"com", "co", "net", "org", "gov", "edu"} else 2
    return ".".join(labels[-keep:])


new_rows = parse(new_path)
if not new_rows:
    sys.exit("arquivo sem cookies no formato Netscape (exporte com 'Get cookies.txt LOCALLY')")

now = time.time()
expired = [p[5] for _, p in new_rows if p[4].isdigit() and 0 < int(p[4]) < now]
if expired:
    print(f"  aviso: {len(expired)} cookies já expirados no arquivo novo (ignorados)")
new_rows = [(h, p) for h, p in new_rows if not (p[4].isdigit() and 0 < int(p[4]) < now)]

new_sites = {base_domain(p[0]) for _, p in new_rows}
kept = [(h, p) for h, p in parse(current_path) if base_domain(p[0]) not in new_sites]
merged = kept + new_rows

with open(out_txt, "w", encoding="utf-8") as f:
    f.write("# Netscape HTTP Cookie File\n")
    for h, p in merged:
        f.write(h + "\t".join(p) + "\n")

print(f"  sites atualizados: {', '.join(sorted(new_sites))}")
print(f"  sites mantidos do Vault: {', '.join(sorted({base_domain(p[0]) for _, p in kept})) or '-'}")

cobalt = {}
for service in services:
    domain = SERVICE_DOMAINS.get(service)
    if not domain:
        sys.exit(f"serviço do Cobalt não suportado: {service}")
    cookies = {p[5]: p[6] for _, p in merged if base_domain(p[0]) == domain}
    missing = REQUIRED[service] - cookies.keys()
    if not cookies:
        print(f"  aviso: nenhum cookie de {domain}; Cobalt fica sem cookies de {service}")
        continue
    if missing:
        sys.exit(f"cookies de {service} incompletos (faltam: {', '.join(sorted(missing))}). "
                 "Exporte com a conta logada.")
    cobalt[service] = ["; ".join(f"{k}={v}" for k, v in cookies.items())]
    print(f"  Cobalt/{service}: {len(cookies)} cookies")

with open(out_json, "w", encoding="utf-8") as f:
    json.dump(cobalt, f, indent=2)
PY

if [[ "${DRY_RUN:-}" == "1" ]]; then
  echo "DRY_RUN=1: nada aplicado"
  exit 0
fi

echo "→ gravando no Vault (secret/$VAULT_PATH)"
python3 - "$WORK/cookies.txt" "$WORK/cookies.json" > "$WORK/payload.json" <<'PY2'
import json, sys, datetime
txt, cobalt = (open(p, encoding="utf-8").read() for p in sys.argv[1:3])
print(json.dumps({"cookies_txt": txt, "cobalt_json": cobalt,
                  "updated_at": datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds")}))
PY2
{
  printf "vault kv put -mount=secret %s - >/dev/null <<'__COOKIES_JSON__'\n" "$VAULT_PATH"
  cat "$WORK/payload.json"
  printf '__COOKIES_JSON__\n'
  printf 'vault kv metadata get -mount=secret %s | grep -E "^current_version"\n' "$VAULT_PATH"
} | vault_sh

# O bot recebe o cookies.txt novo pelo sidecar do Vault Agent (até ~5 min) e copia o arquivo a
# cada download. O Cobalt só lê o cookies.json na inicialização.
echo "→ reiniciando Cobalt"
kc rollout restart deploy/cobalt
kc rollout status deploy/cobalt --timeout=180s
echo "✓ cookies atualizados"
