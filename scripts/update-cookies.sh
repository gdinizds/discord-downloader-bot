#!/usr/bin/env bash
# Renova os cookies usados pelo yt-dlp (secret ytdlp-cookies) e pelo Cobalt (secret cobalt-cookies).
#
# Uso:
#   1. No navegador logado na conta (de preferência uma conta secundária), exporte os cookies
#      no formato Netscape com a extensão "Get cookies.txt LOCALLY". Pode exportar só o site
#      que expirou (ex.: instagram.com) — os outros domínios do secret atual são mantidos.
#   2. Rode:
#        KUBECTL="ssh root@SEU_SERVIDOR snap run k8s kubectl" scripts/update-cookies.sh ~/Downloads/cookies.txt
#      (ou só scripts/update-cookies.sh arquivo.txt se o kubectl local já aponta pro cluster)
#   3. Não clique em "Sair" nessa sessão do navegador: logout invalida o sessionid exportado.
#      Feche a janela/aba anônima ou o perfil, sem deslogar.
#
# Variáveis:
#   KUBECTL          comando kubectl (padrão: kubectl)
#   NAMESPACE        padrão: discord-downloader-bot
#   COBALT_SERVICES  serviços do Cobalt que recebem cookies (padrão: instagram).
#                    Suportados pelo Cobalt: instagram, twitter, reddit.
#   DRY_RUN=1        só mostra o resumo, sem aplicar nada
set -euo pipefail

INPUT="${1:-}"
KUBECTL="${KUBECTL:-kubectl}"
NAMESPACE="${NAMESPACE:-discord-downloader-bot}"
COBALT_SERVICES="${COBALT_SERVICES:-instagram}"

if [[ -z "$INPUT" || ! -f "$INPUT" ]]; then
  echo "uso: $0 cookies.txt (formato Netscape)" >&2
  exit 1
fi

umask 077
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

kc() { $KUBECTL -n "$NAMESPACE" "$@"; }

echo "→ lendo secret atual ytdlp-cookies"
kc get secret ytdlp-cookies -o json 2>/dev/null \
  | python3 -c 'import base64, json, sys; sys.stdout.write(base64.b64decode(json.load(sys.stdin)["data"]["cookies.txt"]).decode())' \
  > "$WORK/current.txt" || true

python3 - "$INPUT" "$WORK/current.txt" "$WORK/cookies.txt" "$WORK/cookies.json" "$COBALT_SERVICES" <<'PY'
import json, sys, time

new_path, current_path, out_txt, out_json, services = sys.argv[1:6]
services = [s.strip() for s in services.split(",") if s.strip()]
SERVICE_DOMAINS = {"instagram": "instagram.com", "twitter": "x.com", "reddit": "reddit.com"}
REQUIRED = {"instagram": {"sessionid", "ds_user_id", "csrftoken"}, "twitter": {"auth_token", "ct0"},
            "reddit": set()}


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
print(f"  sites mantidos do secret atual: {', '.join(sorted({base_domain(p[0]) for _, p in kept})) or '-'}")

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

# Builds the manifest locally and sends it over stdin, so it also works when KUBECTL runs over ssh.
secret_manifest() {
  python3 - "$1" "$2" "$3" "$NAMESPACE" <<'PY'
import base64, json, sys
name, key, path, namespace = sys.argv[1:5]
data = base64.b64encode(open(path, "rb").read()).decode()
print(json.dumps({"apiVersion": "v1", "kind": "Secret", "type": "Opaque",
                  "metadata": {"name": name, "namespace": namespace}, "data": {key: data}}))
PY
}

echo "→ aplicando secrets"
secret_manifest ytdlp-cookies cookies.txt "$WORK/cookies.txt" | kc apply -f -
secret_manifest cobalt-cookies cookies.json "$WORK/cookies.json" | kc apply -f -

# O bot copia o cookies.txt a cada download, então pega o secret novo sozinho (~1 min).
# O Cobalt só lê o arquivo na inicialização.
echo "→ reiniciando Cobalt"
kc rollout restart deploy/cobalt
kc rollout status deploy/cobalt --timeout=180s
echo "✓ cookies atualizados"
