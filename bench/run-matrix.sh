#!/usr/bin/env bash
# Fase 8: platform vs virtual threads × G1 vs ZGC, mesma carga, 2 execuções cada (vale a pior).
# Uso: bench/run-matrix.sh [req/s=2000] [duração=2m]   (pré-requisito: máquina sem swap ativo)
# (bash 3.2 do macOS: sem arrays associativos)
set -euo pipefail
cd "$(dirname "$0")/.."
RATE=${1:-2000}; DUR=${2:-2m}
threads_args() {
  case $1 in
    virtual) echo "--fraudguard.threads.mode=virtual --spring.threads.virtual.enabled=true" ;;
    platform) echo "--fraudguard.threads.mode=platform --fraudguard.threads.platform-pool-size=200 --spring.threads.virtual.enabled=false --server.tomcat.threads.max=200" ;;
  esac
}
gc_opts() {
  case $1 in
    g1) echo "-XX:+UseG1GC" ;;
    zgc) echo "-XX:+UseZGC -XX:+ZGenerational" ;;
  esac
}
for t in virtual platform; do
  for g in g1 zgc; do
    for r in 1 2; do
      APP_ARGS="$(threads_args $t)" JAVA_OPTS="$(gc_opts $g)" bench/run-sync.sh "phase8-$t-$g-r$r" "$RATE" "$DUR" >/dev/null 2>&1 || true
      echo "== $t + $g (execução $r)"; grep -E '^\| (grpc|rest)' "bench/results/phase8-$t-$g-r$r.md"
    done
  done
done
