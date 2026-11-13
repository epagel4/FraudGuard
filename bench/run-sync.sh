#!/usr/bin/env bash
# Benchmark do caminho síncrono: sobe o decision-service, aquece, mede gRPC e REST na mesma taxa.
# Uso: bench/run-sync.sh <rótulo> [RATE] [DURATION]
#   JAVA_OPTS extras pelo ambiente (ex.: JAVA_OPTS="-XX:+UseZGC").
# Saída: bench/results/<rótulo>-{grpc,rest}.json (resumo do k6) e <rótulo>.md (tabela).
set -euo pipefail
cd "$(dirname "$0")/.."
LABEL=${1:?rótulo}; RATE=${2:-2000}; DURATION=${3:-2m}; WARMUP=${WARMUP:-30s}
OUT=bench/results; mkdir -p "$OUT"
HEAP=${HEAP:-1g}

./gradlew -q :decision-service:bootJar
JAR=$(ls decision-service/build/libs/decision-service*.jar | head -1)

# shellcheck disable=SC2086
java -Xms$HEAP -Xmx$HEAP ${JAVA_OPTS:-} -jar "$JAR" --logging.level.root=WARN >"$OUT/$LABEL-app.log" 2>&1 &
APP=$!
trap 'kill $APP 2>/dev/null; wait $APP 2>/dev/null || true' EXIT
for _ in $(seq 60); do curl -sf localhost:8080/actuator/health >/dev/null && break; sleep 1; done

cpu_secs() { ps -o cputime= -p "$1" | awk -F'[:.]' '{ if (NF==4) print $1*3600+$2*60+$3; else print $1*60+$2 }'; }

{
  echo "# $LABEL"
  echo
  echo "- data: $(date -u +%Y-%m-%dT%H:%MZ) · taxa: $RATE req/s · duração: $DURATION (aquecimento $WARMUP)"
  echo "- máquina: $(sysctl -n machdep.cpu.brand_string), $(sysctl -n hw.ncpu) núcleos, $(($(sysctl -n hw.memsize)/1073741824)) GB · $(java -version 2>&1 | head -1)"
  echo "- JVM: -Xms$HEAP -Xmx$HEAP ${JAVA_OPTS:-(G1 padrão)}"
  echo
  echo "| protocolo | req/s obtidas | p50 | p90 | p99 | p99.9 | máx | erros / descartadas | CPU app (núcleos) | CPU k6 (núcleos) |"
  echo "|---|---|---|---|---|---|---|---|---|---|"
} >"$OUT/$LABEL.md"

for P in grpc rest; do
  (cd bench/k6 && PROTOCOL=$P RATE=$RATE DURATION=$WARMUP k6 run -q --no-thresholds decision.js >/dev/null 2>&1) || true
  A0=$(cpu_secs $APP); T0=$(date +%s)
  (cd bench/k6 && PROTOCOL=$P RATE=$RATE DURATION=$DURATION exec k6 run -q \
      --summary-export "../../$OUT/$LABEL-$P.json" decision.js) >"$OUT/$LABEL-$P-k6.log" 2>&1 &
  K6=$!
  sleep 2; K0=$(cpu_secs $K6)
  K1=$K0; while kill -0 $K6 2>/dev/null; do K1=$(cpu_secs $K6 2>/dev/null || echo "$K1"); sleep 1; done
  wait $K6 && PASS=ok || PASS=FALHOU
  A1=$(cpu_secs $APP); T1=$(date +%s)
  python3 - "$OUT/$LABEL-$P.json" "$P" "$A0" "$A1" "$K0" "$K1" "$T0" "$T1" "$PASS" >>"$OUT/$LABEL.md" <<'PY'
import json, sys
f, p, a0, a1, k0, k1, t0, t1, ok = sys.argv[1:]
m = json.load(open(f))["metrics"]
d = m["grpc_req_duration" if p == "grpc" else "http_req_duration"]
it = m["iterations"]; checks = m["checks"]
dropped = m.get("dropped_iterations", {}).get("count", 0)
wall = int(t1) - int(t0)
fmt = lambda v: f"{v:.2f} ms"
print(f"| {p} ({ok}) | {it['rate']:.0f} | {fmt(d['med'])} | {fmt(d['p(90)'])} | {fmt(d['p(99)'])} | {fmt(d['p(99.9)'])} | {fmt(d['max'])} "
      f"| {checks['fails']} / {dropped} | {(float(a1)-float(a0))/wall:.2f} | {(float(k1)-float(k0))/(wall-2):.2f} |")
PY
done
cat "$OUT/$LABEL.md"
