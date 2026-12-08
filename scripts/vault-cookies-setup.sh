#!/usr/bin/env bash
# Configuração única no Vault para os cookies do yt-dlp/Cobalt (rode uma vez, com um token admin).
#
# Cria:
#   - policy  discord-downloader-bot-cookies  (read em secret/discord-downloader-bot/cookies)
#   - role    auth/kubernetes/role/cobalt-role (ServiceAccount cobalt, só essa policy)
#   - anexa a policy à role existente discord-downloader-bot-role (mantém as policies atuais)
#
# Uso:
#   KUBECTL="ssh root@SEU_SERVIDOR snap run k8s kubectl" scripts/vault-cookies-setup.sh
#   O token é pedido no terminal (ou VAULT_TOKEN no ambiente) e vai pelo stdin do kubectl exec,
#   nunca na linha de comando.
set -euo pipefail

KUBECTL="${KUBECTL:-kubectl}"
VAULT_NAMESPACE="${VAULT_NAMESPACE:-vault}"
VAULT_POD="${VAULT_POD:-vault-0}"

if [[ -z "${VAULT_TOKEN:-}" ]]; then
  read -rsp "VAULT_TOKEN (admin): " VAULT_TOKEN
  echo
fi
[[ "$VAULT_TOKEN" =~ ^[A-Za-z0-9._-]+$ ]] || { echo "token inválido" >&2; exit 1; }

{
  printf 'VAULT_TOKEN=%s; export VAULT_TOKEN\n' "$VAULT_TOKEN"
  cat <<'SH'
set -eu
vault token lookup >/dev/null

echo "→ policy discord-downloader-bot-cookies"
vault policy write discord-downloader-bot-cookies - <<'HCL'
path "secret/data/discord-downloader-bot/cookies" {
  capabilities = ["read"]
}
HCL

BOT_ROLE=auth/kubernetes/role/discord-downloader-bot-role
audience=$(vault read -field=audience "$BOT_ROLE" 2>/dev/null || true)

echo "→ role cobalt-role"
set -- bound_service_account_names=cobalt \
       bound_service_account_namespaces=discord-downloader-bot \
       token_policies=discord-downloader-bot-cookies \
       token_ttl=1h token_max_ttl=4h
[ -n "$audience" ] && set -- "$@" audience="$audience"
vault write auth/kubernetes/role/cobalt-role "$@" >/dev/null

echo "→ discord-downloader-bot-role"
current=$(vault read -field=token_policies "$BOT_ROLE" | tr -d '[]')
case " $current " in
  *" discord-downloader-bot-cookies "*) echo "  já tinha a policy" ;;
  *)
    policies=$(echo "$current discord-downloader-bot-cookies" | xargs | tr ' ' ',')
    vault write "$BOT_ROLE" token_policies="$policies" >/dev/null
    echo "  token_policies=$policies"
    ;;
esac
echo "✓ Vault pronto"
SH
} | $KUBECTL -n "$VAULT_NAMESPACE" exec -i "$VAULT_POD" -- sh -s
