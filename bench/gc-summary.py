#!/usr/bin/env python3
"""Taxa de alocação e pausas a partir de um log -Xlog:gc (uptime), numa janela de tempo.
Uso: bench/gc-summary.py <gc.log> <início_s> <fim_s> [req/s]"""
import re, sys

path, t0, t1 = sys.argv[1], float(sys.argv[2]), float(sys.argv[3])
rate = float(sys.argv[4]) if len(sys.argv) > 4 else None
rx = re.compile(r"\[([\d,.]+)s\].*Pause (Young|Full|Remark|Cleanup)[^\n]*?(\d+)M->(\d+)M\(\d+M\) ([\d,.]+)ms")
pauses, allocated, last_after = [], 0, None
for line in open(path):
    m = rx.search(line)
    if not m:
        continue
    t = float(m[1].replace(",", "."))
    before, after, ms = int(m[3]), int(m[4]), float(m[5].replace(",", "."))
    if t0 <= t <= t1:
        pauses.append(ms)
        if last_after is not None:
            allocated += before - last_after  # o que encheu desde a última coleta
    last_after = after
secs = t1 - t0
pauses.sort()
print(f"janela {secs:.0f} s: {len(pauses)} pausas ({len(pauses) / secs * 60:.0f}/min), "
      f"mediana {pauses[len(pauses) // 2]:.1f} ms, máx {pauses[-1]:.1f} ms, total {sum(pauses):.0f} ms")
print(f"alocação: {allocated / secs:.0f} MB/s" + (f" ≈ {allocated * 1024 * 1024 / secs / rate / 1024:.0f} KB/decisão" if rate else ""))
