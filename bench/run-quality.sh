#!/usr/bin/env bash
# Qualidade das regras (Fase 6): histórico → perfis, tráfego rotulado pelo gRPC, alertas do stream.
# Uso: bench/run-quality.sh [req/s=1500]
#   SHADOW=bench/rules/<variante>.json → ativa o default e põe a variante em shadow (Fase 9)
# Saída: docs/rule-quality-report.md (dados; a análise fica em docs/rule-quality.md) e bench/results/phase6-quality.jsonl (uma linha por tx).
set -euo pipefail
cd "$(dirname "$0")/.."
[ -z "${CAFFEINATED:-}" ] && exec env CAFFEINATED=1 caffeinate -ims "$0" "$@"
RATE=${1:-1500}
OUT=bench/results; mkdir -p "$OUT"
KT="docker compose exec -T kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092"

docker compose up -d --wait kafka redis timescaledb >/dev/null
export ADMIN_TOKEN="bench-$(date +%s)"
./gradlew -q :decision-service:bootJar :stream-processor:bootJar :traffic-generator:installDist

# estado limpo: tópicos, grupo do sink e Redis
for t in transactions fraud-alerts profile-updates; do $KT --delete --if-exists --topic $t >/dev/null; done
while $KT --list | grep -qE '^(transactions|fraud-alerts|profile-updates)$'; do sleep 1; done
docker compose exec -T kafka /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server localhost:9092 \
  --delete --group fraudguard-redis-sink >/dev/null 2>&1 || true
docker compose exec -T redis redis-cli FLUSHALL >/dev/null
# dispositivos bloqueados do cenário BLOCKED_DEVICE
docker compose exec -T redis redis-cli SADD bl:device $(seq -f 'dev-blocked-%g' 0 49) >/dev/null

GROUP="quality-$(date +%s)"
java -jar "$(ls stream-processor/build/libs/stream-processor*.jar | head -1)" --logging.level.root=WARN \
  --fraudguard.stream.application-id="$GROUP" --fraudguard.stream.state-dir="/tmp/fraudguard-$GROUP" \
  >"$OUT/phase6-stream.log" 2>&1 &
SP=$!
java -Xms1g -Xmx1g -jar "$(ls decision-service/build/libs/decision-service*.jar | grep -v -- -jmh | head -1)" \
  --logging.level.root=WARN --fraudguard.admin.token="$ADMIN_TOKEN" >"$OUT/phase6-decision.log" 2>&1 &
DS=$!
trap 'kill $SP $DS 2>/dev/null; wait $SP $DS 2>/dev/null || true; rm -rf /tmp/fraudguard-$GROUP' EXIT
for _ in $(seq 60); do curl -sf localhost:8080/actuator/health >/dev/null && curl -sf localhost:8081/actuator/health >/dev/null && break; sleep 1; done
if [ -n "${SHADOW:-}" ]; then
  # o esquema migra em segundo plano: espera a API de regras responder
  for _ in $(seq 30); do curl -sf -H "Authorization: Bearer $ADMIN_TOKEN" localhost:8080/v1/rule-sets/current >/dev/null && break; sleep 1; done
  bench/rules/setup-shadow.sh "$SHADOW"
fi

traffic-generator/build/install/traffic-generator/bin/traffic-generator quality \
  --stream-group "$GROUP" --rate "$RATE" --report docs/rule-quality-report.md --raw "$OUT/phase6-quality.jsonl"
# por que houve decisões degradadas (timeout, circuito, prazo...), para o relatório
curl -s localhost:8080/actuator/prometheus | grep -E '^fraudguard_redis_total' >"$OUT/phase6-redis-metrics.txt" || true
cat "$OUT/phase6-redis-metrics.txt"
