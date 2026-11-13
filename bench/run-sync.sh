#!/usr/bin/env bash
# Benchmark do caminho síncrono: sobe o decision-service, aquece, mede gRPC e REST na mesma taxa.
# Uso: bench/run-sync.sh <rótulo> [RATE] [DURATION]
#   JAVA_OPTS extras pelo ambiente (ex.: JAVA_OPTS="-XX:+UseZGC"); APP_ARGS = propriedades Spring.
#   Requer o Redis local: docker compose up -d --wait redis
# Saída: bench/results/<rótulo>-{grpc,rest}.json (resumo do k6) e <rótulo>.md (tabela).
set -euo pipefail
cd "$(dirname "$0")/.."
# a máquina não pode dormir no meio da medição (aconteceu na Fase 4: 2 min viraram 17)
[ -z "${CAFFEINATED:-}" ] && exec env CAFFEINATED=1 caffeinate -ims "$0" "$@"
LABEL=${1:?rótulo}; RATE=${2:-2000}; DURATION=${3:-2m}; WARMUP=${WARMUP:-30s}
OUT=bench/results; mkdir -p "$OUT"
HEAP=${HEAP:-1g}

./gradlew -q :decision-service:bootJar
JAR=$(ls decision-service/build/libs/decision-service*.jar | grep -v -- -jmh | head -1)

# shellcheck disable=SC2086
java -Xms$HEAP -Xmx$HEAP ${JAVA_OPTS:-} -Xlog:gc:file="$OUT/$LABEL-gc.log":uptime -jar "$JAR" --logging.level.root=WARN ${APP_ARGS:-} >"$OUT/$LABEL-app.log" 2>&1 &
APP=$!
trap 'kill $APP 2>/dev/null; wait $APP 2>/dev/null || true' EXIT
for _ in $(seq 60); do curl -sf localhost:8080/actuator/health >/dev/null && break; sleep 1; done
curl -sf localhost:8080/actuator/health >/dev/null || { echo "serviço não subiu; veja $OUT/$LABEL-app.log" >&2; exit 1; }

# decisões degradadas (sem estado) = timeout + erro + pulada, entre dois instantes
redis_counts() { curl -s localhost:8080/actuator/prometheus | python3 -c '
import re, sys
v = {m[1]: float(m[2]) for m in re.finditer(r"^fraudguard_redis_total\{.*result=\"(\w+)\".*\} (\S+)$", sys.stdin.read(), re.M)}
print(int(v.get("ok", 0)), int(sum(v.get(k, 0) for k in ("timeout", "error", "circuit_open", "no_budget", "disconnected"))))'; }
cpu_secs() { ps -o cputime= -p "$1" | awk -F'[:.]' '{ if (NF==4) print $1*3600+$2*60+$3; else print $1*60+$2 }'; }

{
  echo "# $LABEL"
  echo
  echo "- data: $(date -u +%Y-%m-%dT%H:%MZ) · taxa: $RATE req/s · duração: $DURATION (aquecimento $WARMUP)"
  echo "- máquina: $(sysctl -n machdep.cpu.brand_string), $(sysctl -n hw.ncpu) núcleos, $(($(sysctl -n hw.memsize)/1073741824)) GB · $(java -version 2>&1 | head -1)"
  echo "- JVM: -Xms$HEAP -Xmx$HEAP ${JAVA_OPTS:-(G1 padrão)} · app: ${APP_ARGS:-(padrão)}"
  echo
  echo "| protocolo | req/s obtidas | p50 | p90 | p99 | p99.9 | máx | erros / descartadas | degradadas | CPU app (núcleos) | CPU k6 (núcleos) |"
  echo "|---|---|---|---|---|---|---|---|---|---|---|"
} >"$OUT/$LABEL.md"

for P in grpc rest; do
  (cd bench/k6 && PROTOCOL=$P RATE=$RATE DURATION=$WARMUP k6 run -q --no-thresholds decision.js >/dev/null 2>&1) || true
  read -r OK0 DG0 < <(redis_counts)
  A0=$(cpu_secs $APP); T0=$(date +%s)
  (cd bench/k6 && PROTOCOL=$P RATE=$RATE DURATION=$DURATION exec k6 run -q \
      --summary-export "../../$OUT/$LABEL-$P.json" decision.js) >"$OUT/$LABEL-$P-k6.log" 2>&1 &
  K6=$!
  sleep 2; K0=$(cpu_secs $K6)
  K1=$K0; while kill -0 $K6 2>/dev/null; do K1=$(cpu_secs $K6 2>/dev/null || echo "$K1"); sleep 1; done
  wait $K6 && PASS=ok || PASS=FALHOU
  A1=$(cpu_secs $APP); T1=$(date +%s)
  read -r OK1 DG1 < <(redis_counts)
  DURATION=$DURATION python3 - "$OUT/$LABEL-$P.json" "$P" "$A0" "$A1" "$K0" "$K1" "$T0" "$T1" "$PASS" "$((OK1-OK0))" "$((DG1-DG0))" >>"$OUT/$LABEL.md" <<'PY'
import json, sys
f, p, a0, a1, k0, k1, t0, t1, ok, nok, ndg = sys.argv[1:]
tot = int(nok) + int(ndg)
deg = f"{100 * int(ndg) / tot:.2f} %" if tot else "n/a"
m = json.load(open(f))["metrics"]
d = m["grpc_req_duration" if p == "grpc" else "http_req_duration"]
it = m["iterations"]; checks = m["checks"]
dropped = m.get("dropped_iterations", {}).get("count", 0)
wall = int(t1) - int(t0)
dur = __import__("os").environ["DURATION"]
expected = int(dur[:-1]) * (60 if dur.endswith("m") else 1)
# suspensão da máquina (tampa fechada) estica a medição: o resultado não vale
if wall > expected * 1.1 + 5:
    ok = f"INVÁLIDA: {wall}s em vez de {expected}s"
# suspensões curtas (DarkWake de madrugada) quase não esticam a medição, mas derrubam a CPU:
# qualquer Sleep no log de energia dentro da janela invalida o resultado
import datetime, subprocess
log = subprocess.run(["pmset", "-g", "log"], capture_output=True, text=True).stdout
for line in log.splitlines():
    if " Sleep  " not in line and " DarkWake " not in line:
        continue
    try:
        ts = datetime.datetime.strptime(line[:25], "%Y-%m-%d %H:%M:%S %z").timestamp()
    except ValueError:
        continue
    if int(t0) <= ts <= int(t1):
        ok = "INVÁLIDA: máquina suspensa (pmset)"
        break
fmt = lambda v: f"{v:.2f} ms"
print(f"| {p} ({ok}) | {it['rate']:.0f} | {fmt(d['med'])} | {fmt(d['p(90)'])} | {fmt(d['p(99)'])} | {fmt(d['p(99.9)'])} | {fmt(d['max'])} "
      f"| {checks['fails']} / {dropped} | {deg} | {(float(a1)-float(a0))/wall:.2f} | {(float(k1)-float(k0))/(wall-2):.2f} |")
PY
done
curl -s localhost:8080/actuator/prometheus | grep -E '^fraudguard_redis_total|^cache_gets_total|^fraudguard_redis_circuit' >"$OUT/$LABEL-metrics.txt" || true
cat "$OUT/$LABEL.md"
