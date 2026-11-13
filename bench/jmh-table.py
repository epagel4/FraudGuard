#!/usr/bin/env python3
"""Tabela Markdown de um ou mais results.json do JMH (com -prof gc, mostra B/op)."""
import json, sys
print("| benchmark | parâmetros | tempo | alocação/op |")
print("|---|---|---|---|")
for path in sys.argv[1:]:
    for b in json.load(open(path)):
        p = b["primaryMetric"]
        norm = b.get("secondaryMetrics", {}).get("gc.alloc.rate.norm", {}).get("score")
        params = ", ".join(f"{k}={v}" for k, v in b.get("params", {}).items()) or "—"
        print(f"| {b['benchmark'].split('.')[-1]} | {params} | {p['score']:.1f} ± {p['scoreError']:.1f} {p['scoreUnit']} | "
              + (f"{norm:,.0f} B" if norm is not None else "—") + " |")
