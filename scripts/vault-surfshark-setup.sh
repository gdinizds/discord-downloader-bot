#!/usr/bin/env bash
# Guarda a chave WireGuard da Surfshark no Vault e dá acesso só ao pod surfshark-proxy.
#
# Cria/atualiza:
#   - secret  secret/discord-downloader-bot/surfshark  (campo wireguard_private_key)
#   - policy  discord-downloader-bot-surfshark          (read nesse caminho)
#   - role    auth/kubernetes/role/surfshark-proxy-role (ServiceAccount surfshark-proxy)
#
# Uso (rode de novo para trocar a chave; depois: kubectl rollout restart deploy/surfshark-proxy):
#   KUBECTL="ssh root@SEU_SERVIDOR snap run k8s kubectl" scripts/vault-surfshark-setup.sh
#   O token do Vault e a chave privada são pedidos no terminal (sem eco) e vão pelo stdin do
#   kubectl exec, nunca na linha de comando. Pegue a chave em Surfshark > VPN > Manual setup >
#   WireGuard (linha PrivateKey do arquivo .conf).
set -euo pipefail

KUBECTL="${KUBECTL:-kubectl}"
VAULT_NAMESPACE="${VAULT_NAMESPACE:-vault}"
VAULT_POD="${VAULT_POD:-vault-0}"

if [[ -z "${VAULT_TOKEN:-}" ]]; then
  read -rsp "VAULT_TOKEN (admin): " VAULT_TOKEN
  echo
fi
[[ "$VAULT_TOKEN" =~ ^[A-Za-z0-9._-]+$ ]] || { echo "token inválido" >&2; exit 1; }

read -rsp "WireGuard PrivateKey (Surfshark): " WG_KEY
echo
# chave WireGuard: 32 bytes em base64 (44 caracteres terminando em '=')
[[ "$WG_KEY" =~ ^[A-Za-z0-9+/]{43}=$ ]] || { echo "chave WireGuard inválida" >&2; exit 1; }

{
  printf 'VAULT_TOKEN=%s; export VAULT_TOKEN\n' "$VAULT_TOKEN"
  cat <<'SH'
set -eu
vault token lookup >/dev/null
SH
  printf "vault kv put -mount=secret discord-downloader-bot/surfshark - >/dev/null <<'__WG_JSON__'\n"
  printf '{"wireguard_private_key":"%s"}\n' "$WG_KEY"
  printf '__WG_JSON__\n'
  cat <<'SH'
echo "→ chave gravada em secret/discord-downloader-bot/surfshark"

vault policy write discord-downloader-bot-surfshark - >/dev/null <<'HCL'
path "secret/data/discord-downloader-bot/surfshark" {
  capabilities = ["read"]
}
HCL
echo "→ policy discord-downloader-bot-surfshark"

vault write auth/kubernetes/role/surfshark-proxy-role \
  bound_service_account_names=surfshark-proxy \
  bound_service_account_namespaces=discord-downloader-bot \
  token_policies=discord-downloader-bot-surfshark \
  token_ttl=1h token_max_ttl=4h >/dev/null
echo "→ role surfshark-proxy-role"
echo "✓ Vault pronto"
SH
} | $KUBECTL -n "$VAULT_NAMESPACE" exec -i "$VAULT_POD" -- sh -s
