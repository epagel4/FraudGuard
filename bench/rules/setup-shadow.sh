#!/usr/bin/env bash
# Usa a API de regras (Fase 9) para montar o experimento de shadow:
#   ativo  = regras do default-ruleset
#   shadow = as mesmas, com a variante da regra em $1 (padrão: amount-anomaly z > 12)
# Uso: bench/rules/setup-shadow.sh [variante.json] [url=http://localhost:8080] [token=$ADMIN_TOKEN]
set -euo pipefail
cd "$(dirname "$0")/../.."
VARIANT=${1:-bench/rules/amount-anomaly-z12.json}; URL=${2:-http://localhost:8080}; TOKEN=${3:-${ADMIN_TOKEN:?}}
api() { curl -sf -X "$1" "$URL$2" -H "Authorization: Bearer $TOKEN" -H "X-Actor: bench" \
  -H 'Content-Type: application/json' ${3:+--data "$3"}; }

DEFAULTS=decision-service/src/main/resources/rules/default-ruleset.json
BASE='[]'
for i in $(seq 0 $(($(jq '.rules | length' $DEFAULTS) - 1))); do
  RULE=$(jq -c ".rules[$i] | del(.version)" $DEFAULTS)
  V=$(api POST /v1/rules "$RULE" | jq '.version')
  BASE=$(jq -c --arg id "$(jq -r .id <<<"$RULE")" --argjson v "$V" '. + [{id: $id, version: $v}]' <<<"$BASE")
done
VID=$(jq -r .id "$VARIANT")
VV=$(api POST /v1/rules "$(jq -c . "$VARIANT")" | jq '.version')
SHADOW=$(jq -c --arg id "$VID" --argjson v "$VV" 'map(if .id == $id then .version = $v else . end)' <<<"$BASE")
TH=$(jq -c .thresholds $DEFAULTS)

A=$(api POST /v1/rule-sets "{\"thresholds\": $TH, \"rules\": $BASE}" | jq '.version')
api POST "/v1/rule-sets/$A/activate" >/dev/null
B=$(api POST /v1/rule-sets "{\"thresholds\": $TH, \"rules\": $SHADOW}" | jq '.version')
api POST "/v1/rule-sets/$B/shadow" >/dev/null
sleep 1
echo "ativo: v$A · shadow: v$B ($VID v$VV) · instância: $(api GET /v1/rule-sets/current)"
