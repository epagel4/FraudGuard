#!/usr/bin/env bash
# Contraprova do limite do k6: mesma carga com geradores nativos (ghz para gRPC, oha para HTTP).
# ghz: cartão novo por requisição. shortcut: o oha não tem template no corpo, então manda sempre
# o mesmo cartão (ZSET de velocidade no teto de 1.000 membros): mede um cartão quente, o pior caso.
# oha com --latency-correction (corrige coordinated omission); ghz não corrige: a cauda é otimista.
# Requer o Redis local: docker compose up -d --wait redis
# Uso: bench/crosscheck-native.sh "5000 10000 20000" [duração]
set -euo pipefail
cd "$(dirname "$0")/.."
RATES=${1:-"5000 10000 20000"}; DUR=${2:-40s}
./gradlew -q :decision-service:bootJar
JAR=$(ls decision-service/build/libs/decision-service*.jar | grep -v -- -jmh | head -1)
java -Xms1g -Xmx1g -jar "$JAR" --logging.level.root=WARN >/dev/null 2>&1 &
APP=$!; trap 'kill $APP 2>/dev/null' EXIT
for _ in $(seq 60); do curl -sf localhost:8080/actuator/health >/dev/null && break; sleep 1; done
cpu() { ps -o cputime= -p "$APP" | awk -F'[:.]' '{print $1*60+$2}'; }

TX='{"txId":"t-{{.RequestNumber}}","cardId":"card-{{.RequestNumber}}","customerId":"cust-1","merchantId":"m-1","mcc":5411,"amountMinor":12345,"currency":"BRL","eventTimeMs":"{{.TimestampUnixMilli}}","lat":-23.5,"lon":-46.6,"country":"BR","deviceId":"dev-1","ip":"10.0.0.1","channel":"ECOMMERCE"}'
ghz_run() { ghz --insecure --proto decision-service/src/main/proto/fraudguard/v1/decision.proto \
  --import-paths decision-service/src/main/proto --call fraudguard.v1.DecisionService.Evaluate \
  -d "$TX" -c 200 --connections 8 --rps "$1" -z "$2" localhost:9090; }
oha_run() { oha --no-tui --latency-correction -c 200 -q "$1" -z "$2" -m POST \
  -H 'Content-Type: application/json' -d "$(echo "$TX" | sed "s/{{.RequestNumber}}/1/g; s/\"{{.TimestampUnixMilli}}\"/$(date +%s)000/")" http://localhost:8080/v1/decisions; }

ghz_run 5000 20s >/dev/null; oha_run 5000 20s >/dev/null
for r in $RATES; do
  c0=$(cpu); echo "== gRPC (ghz) alvo $r req/s"
  ghz_run "$r" "$DUR" | grep -E "Requests/sec|  (50|90|99) % in|Slowest|\[OK\]|\[Unavailable\]|\[DeadlineExceeded\]" || true
  echo "   CPU do serviço: $(( ($(cpu)-c0) / ${DUR%s} )) núcleos (aprox.)"
  c0=$(cpu); echo "== REST (oha) alvo $r req/s"
  oha_run "$r" "$DUR" | grep -E "Requests/sec|  (50|90|99|99.90)\.?0?0?% in|Slowest|\[200\]" || true
  echo "   CPU do serviço: $(( ($(cpu)-c0) / ${DUR%s} )) núcleos (aprox.)"
done
