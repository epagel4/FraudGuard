#!/usr/bin/env bash
# Perfil do caminho síncrono sob carga: async-profiler (CPU e alocação → SVG) + JFR + log de GC.
# Uso: bench/profile-sync.sh <rótulo> [req/s=2000] [segundos=60]
#   Carga: k6 gRPC em taxa constante. Infra: docker compose (Redis + Kafka), como no uso normal.
# Saída: docs/flamegraphs/<rótulo>-{cpu,alloc}.svg e bench/results/<rótulo>-{jfr.txt,gc.log,k6.json}
set -euo pipefail
cd "$(dirname "$0")/.."
[ -z "${CAFFEINATED:-}" ] && exec env CAFFEINATED=1 caffeinate -ims "$0" "$@"
LABEL=${1:?rótulo}; RATE=${2:-2000}; SECS=${3:-60}
OUT=bench/results; FG=docs/flamegraphs; mkdir -p "$OUT" "$FG"
JFR="$(/usr/libexec/java_home -v 21)/bin/jfr"
docker compose up -d --wait redis kafka >/dev/null
./gradlew -q :decision-service:bootJar
JAR=$(ls decision-service/build/libs/decision-service*.jar | grep -v -- -jmh | head -1)

# shellcheck disable=SC2086
java -Xms1g -Xmx1g ${JAVA_OPTS:-} -Xlog:gc:file="$OUT/$LABEL-gc.log":uptime \
  -XX:+UnlockDiagnosticVMOptions -XX:+DebugNonSafepoints \
  -jar "$JAR" --logging.level.root=WARN >"$OUT/$LABEL-app.log" 2>&1 &
APP=$!
trap 'kill $APP 2>/dev/null; wait $APP 2>/dev/null || true' EXIT
for _ in $(seq 60); do curl -sf localhost:8080/actuator/health >/dev/null && break; sleep 1; done

K6="env PROTOCOL=grpc RATE=$RATE"
(cd bench/k6 && $K6 DURATION=30s k6 run -q --no-thresholds decision.js >/dev/null 2>&1) # aquecimento
(cd bench/k6 && $K6 DURATION=$((SECS * 2 + 20))s k6 run -q --no-thresholds --summary-export "../../$OUT/$LABEL-k6.json" decision.js >/dev/null 2>&1) &
K6P=$!
sleep 5
jcmd $APP JFR.start name=p settings=profile filename="$PWD/$OUT/$LABEL.jfr" duration=${SECS}s >/dev/null
asprof -e cpu -d "$SECS" -i 1ms -o collapsed -f "$PWD/$OUT/$LABEL-cpu.collapsed" $APP
asprof -e alloc -d "$SECS" -o collapsed -f "$PWD/$OUT/$LABEL-alloc.collapsed" $APP
wait $K6P || true
curl -s localhost:8080/actuator/prometheus | grep -E '^fraudguard_redis_total' >"$OUT/$LABEL-redis-metrics.txt" || true

flamegraph.pl --title "$LABEL: CPU ($RATE req/s gRPC)" --width 1600 "$OUT/$LABEL-cpu.collapsed" >"$FG/$LABEL-cpu.svg"
flamegraph.pl --title "$LABEL: alocação ($RATE req/s gRPC)" --colors mem --countname bytes --width 1600 \
  "$OUT/$LABEL-alloc.collapsed" >"$FG/$LABEL-alloc.svg"
{
  echo "## jfr view allocation-by-class"; "$JFR" view --width 160 allocation-by-class "$OUT/$LABEL.jfr" | head -25
  echo "## jfr view allocation-by-site"; "$JFR" view --width 160 allocation-by-site "$OUT/$LABEL.jfr" | head -25
  echo "## jfr view hot-methods"; "$JFR" view --width 160 hot-methods "$OUT/$LABEL.jfr" | head -25
  echo "## jfr view gc-pauses"; "$JFR" view --width 160 gc-pauses "$OUT/$LABEL.jfr" | head -20
} >"$OUT/$LABEL-jfr.txt" 2>&1
rm -f "${OUT:?}/${LABEL:?}.jfr"
python3 - "$OUT/$LABEL-k6.json" <<'PY'
import json, sys
d = json.load(open(sys.argv[1]))["metrics"]["grpc_req_duration"]
print("k6 gRPC: p50 %.2f ms · p99 %.2f ms · p99.9 %.2f ms · máx %.2f ms" % (d["med"], d["p(99)"], d["p(99.9)"], d["max"]))
PY
cat "$OUT/$LABEL-redis-metrics.txt"
echo "flame graphs: $FG/$LABEL-cpu.svg $FG/$LABEL-alloc.svg · JFR: $OUT/$LABEL-jfr.txt"
