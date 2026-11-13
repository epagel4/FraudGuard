#!/usr/bin/env python3
"""Resume um perfil 'collapsed' do async-profiler por componente (a 1ª regra que casa vence).
Uso: bench/flame-breakdown.py <arquivo.collapsed> [req_total]"""
import re, sys

RULES = [  # (componente, regex sobre a pilha inteira)
    ("Kafka producer: compressão LZ4", r"[Ll]z4|jpountz"),
    ("Kafka producer (resto)", r"org/apache/kafka|org\.apache\.kafka"),
    ("Lettuce / Redis", r"io/lettuce|io\.lettuce"),
    ("Caffeine", r"benmanes"),
    ("validação (regex)", r"TransactionValidator|java/util/regex|java\.util\.regex"),
    ("motor de regras", r"dev/fraudguard/rules|dev\.fraudguard\.rules"),
    ("Micrometer / Prometheus", r"micrometer|prometheus"),
    ("gRPC / Netty", r"io/grpc|io\.grpc|netty"),
    ("Tomcat / Spring MVC", r"tomcat|springframework"),
    ("GC", r"G1|GCTaskThread|ConcurrentGCThread|gc_"),
    ("JIT", r"C2Compiler|C1Compiler|CompileBroker"),
    ("virtual threads / FJP", r"VirtualThread|Continuation|ForkJoin"),
]

def main(path, reqs=None):
    tot = 0
    by = {}
    for line in open(path):
        stack, _, n = line.rstrip().rpartition(" ")
        n = int(n)
        tot += n
        for name, rx in RULES:
            if re.search(rx, stack):
                by[name] = by.get(name, 0) + n
                break
        else:
            by["outros"] = by.get("outros", 0) + n
    unit = "bytes" if "alloc" in path else "amostras"
    print(f"total: {tot:,} {unit}" + (f" · {tot / reqs:,.0f} {unit}/decisão" if reqs else ""))
    for k, v in sorted(by.items(), key=lambda kv: -kv[1]):
        print(f"  {100 * v / tot:5.1f} %  {k}" + (f"  ({v / reqs:,.0f} {unit}/decisão)" if reqs and unit == "bytes" else ""))

main(sys.argv[1], int(sys.argv[2]) if len(sys.argv) > 2 else None)
