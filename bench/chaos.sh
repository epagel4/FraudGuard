#!/usr/bin/env bash
# Caos no caminho síncrono: carga constante no gRPC enquanto o Redis e depois o Kafka congelam
# (docker pause: conexão aberta e muda, o pior caso). Critério: nenhum erro para o cliente.
# Uso: bench/chaos.sh [req/s=1000]
set -euo pipefail
cd "$(dirname "$0")/.."
[ -z "${CAFFEINATED:-}" ] && exec env CAFFEINATED=1 caffeinate -ims "$0" "$@"
RATE=${1:-1000}; OUT=bench/results; mkdir -p "$OUT"
docker compose up -d --wait redis kafka >/dev/null
./gradlew -q :decision-service:bootJar
JAR=$(ls decision-service/build/libs/decision-service*.jar | grep -v -- -jmh | head -1)
java -Xms1g -Xmx1g -jar "$JAR" --logging.level.root=WARN >"$OUT/chaos-app.log" 2>&1 &
APP=$!
trap 'docker compose unpause redis kafka >/dev/null 2>&1 || true; kill $APP 2>/dev/null; wait $APP 2>/dev/null || true' EXIT
for _ in $(seq 60); do curl -sf localhost:8080/actuator/health >/dev/null && break; sleep 1; done

metrics() { curl -s localhost:8080/actuator/prometheus | grep -E '^fraudguard_(redis_total|spool_total|kafka_publish_total)' | sed -E 's/\{application="decision-service",/{/'; }
(cd bench/k6 && PROTOCOL=grpc RATE=$RATE DURATION=150s k6 run -q --no-thresholds \
  --summary-export "../../$OUT/chaos-k6.json" decision.js >"../../$OUT/chaos-k6.log" 2>&1) &
K6=$!
sleep 30; echo "t=30s  Redis congelado por 20 s"; docker compose pause redis >/dev/null
sleep 20; docker compose unpause redis >/dev/null; echo "t=50s  Redis de volta"
sleep 20; echo "t=70s  Kafka congelado por 40 s"; docker compose pause kafka >/dev/null
sleep 40; docker compose unpause kafka >/dev/null; echo "t=110s Kafka de volta"
wait $K6 || true
sleep 15 # o spool drena
python3 - "$OUT/chaos-k6.json" <<'PY'
import json, sys
m = json.load(open(sys.argv[1]))["metrics"]
d, c = m["grpc_req_duration"], m["checks"]
print(f"k6: {m['iterations']['count']:,} chamadas · erros {c['fails']:,} · descartadas {m.get('dropped_iterations', {}).get('count', 0):,} · p99 {d['p(99)']:.1f} ms · máx {d['max']:.1f} ms")
PY
metrics | tee "$OUT/chaos-metrics.txt"
