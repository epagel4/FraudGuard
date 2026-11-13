#!/usr/bin/env bash
# Throughput do caminho assíncrono (Kafka Streams, exactly_once_v2).
# Uso: bench/run-stream.sh <rótulo> [eventos=3000000] [threads=4]
#   Pré-carrega o tópico transactions (limpo) e só então sobe o stream-processor com um
#   application.id novo: mede processamento puro, sem disputar CPU com o produtor.
#   Requer: docker compose up -d --wait kafka redis
set -euo pipefail
cd "$(dirname "$0")/.."
[ -z "${CAFFEINATED:-}" ] && exec env CAFFEINATED=1 caffeinate -ims "$0" "$@"
LABEL=${1:?rótulo}; EVENTS=${2:-3000000}; THREADS=${3:-4}
OUT=bench/results; mkdir -p "$OUT"
KT="docker compose exec -T kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092"

./gradlew -q :stream-processor:bootJar :traffic-generator:installDist
GEN=traffic-generator/build/install/traffic-generator/bin/traffic-generator
JAR=$(ls stream-processor/build/libs/stream-processor*.jar | head -1)

for t in transactions fraud-alerts profile-updates; do $KT --delete --if-exists --topic $t >/dev/null; done
while $KT --list | grep -qE '^(transactions|fraud-alerts|profile-updates)$'; do sleep 1; done
$KT --create --topic transactions --partitions 12 --config retention.ms=604800000 >/dev/null
$KT --create --topic fraud-alerts --partitions 12 >/dev/null
$KT --create --topic profile-updates --partitions 12 --config cleanup.policy=compact >/dev/null

$GEN flood --events "$EVENTS" | tee "$OUT/$LABEL-flood.log"

APP_ID="bench-$(date +%s)"
java -Xms1g -Xmx1g ${JAVA_OPTS:-} -jar "$JAR" --logging.level.root=WARN \
  --fraudguard.stream.application-id="$APP_ID" --fraudguard.stream.threads="$THREADS" \
  --fraudguard.stream.state-dir="/tmp/fraudguard-$APP_ID" >"$OUT/$LABEL-app.log" 2>&1 &
APP=$!
trap 'kill $APP 2>/dev/null; wait $APP 2>/dev/null || true; rm -rf /tmp/fraudguard-$APP_ID' EXIT

cpu_secs() { ps -o cputime= -p "$1" | awk -F'[:.]' '{ if (NF==4) print $1*3600+$2*60+$3; else print $1*60+$2 }'; }
( while kill -0 $APP 2>/dev/null; do docker stats --no-stream --format '{{.CPUPerc}}' fraudguard-kafka-1 | tr -d '%'; sleep 5; done ) >"$OUT/$LABEL-kafka-cpu.txt" &
A0=$(cpu_secs $APP); T0=$(date +%s)
$GEN lag --group "$APP_ID" | tee "$OUT/$LABEL-lag.log"
A1=$(cpu_secs $APP); T1=$(date +%s)

KCPU=$(awk '{s+=$1; n++} END { if (n) printf "%.2f", s/n/100; else print "n/a" }' "$OUT/$LABEL-kafka-cpu.txt")
{
  echo "# $LABEL"
  echo
  echo "- data: $(date -u +%Y-%m-%dT%H:%MZ) · eventos: $EVENTS · stream threads: $THREADS · 12 partições · exactly_once_v2"
  echo "- máquina: $(sysctl -n machdep.cpu.brand_string), $(sysctl -n hw.ncpu) núcleos · JVM -Xms1g -Xmx1g ${JAVA_OPTS:-(G1)}"
  echo "- $(grep '^flood:' "$OUT/$LABEL-flood.log")"
  echo "- $(grep '^stream:' "$OUT/$LABEL-lag.log")"
  echo "- CPU stream-processor (inclui o redis-sink): $(awk -v a="$A0" -v b="$A1" -v w=$((T1-T0)) 'BEGIN { printf "%.2f", (b-a)/w }') núcleos · CPU do Kafka (container): $KCPU núcleos"
} >"$OUT/$LABEL.md"
cat "$OUT/$LABEL.md"
