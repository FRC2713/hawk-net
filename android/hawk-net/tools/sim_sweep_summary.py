#!/usr/bin/env python3
"""Summarise a simRun seed sweep written with -Pjson=all (docs/simulation.md, Baselines).

Usage (from android/hawk-net):
    python3 tools/sim_sweep_summary.py build/baselines/<scenario>

Prints, across every seed's metrics JSON in the directory:
  - delivery by shortest hop distance at publish ("none" = no path then), from routingTrace
  - path stretch by hop distance (complete paths only)
  - bytes per delivered Record and p95 Relay Buffer bytes per Peer (relayBuffer.peerBytes.p95)
  - stands-to-pit near / far delivery and latency, when present
  - routing checks for #76: Focus hops that make no progress (receiver minHopsToSubscriber not below the
    sender's), Peers that ever held a second copy of a Record, the largest advertised minHopsToSubscriber,
    and, on seating grids, how close the nearest copy got to each missed subscriber and at what hop count
"""
import glob
import os
import re
import json
import math
import statistics
import sys
from collections import Counter, defaultdict


def seed_of(path):
    # <scenario>-p<peers>-s<seed>-<radio>[-faults][-<routing>].json; routing names may contain "-s".
    return int(re.search(r"-p\d+-s(\d+)-", os.path.basename(path)).group(1))


def pct(values, p):
    values = sorted(values)
    return values[max(0, math.ceil(p * len(values)) - 1)] if values else None


def main(directory):
    files = sorted(glob.glob(directory.rstrip("/") + "/*.json"), key=seed_of)
    if not files:
        sys.exit(f"no metrics JSON in {directory}")
    runs = [json.load(open(f)) for f in files]
    first = runs[0]["run"]
    print(f"{first['scenario']}: {first['peers']} Peers, radio {first['radio']}, faults {first['faults']}, "
          f"seeds {[r['run']['seed'] for r in runs]}")
    print(f"commit {sorted({str(r['run']['commit']) for r in runs})}, wall ms mean {statistics.mean(r['run']['wallMs'] for r in runs):.0f}")

    delivery = defaultdict(lambda: [0, 0])
    stretch = defaultdict(list)
    per_seed = []
    focus = no_progress = second_copies = shorter_later = incomplete = 0
    max_min_hops = 0
    miss_closest = Counter()
    for r in runs:
        rt = r["routingTrace"]
        layout = r.get("scenarioMetrics", {}).get("layout")
        grid = layout if layout and layout.get("units") == "seat" else None
        members = {c["channelIdHex"]: set(c["members"]) for c in rt["channels"]}
        delivered_pairs = pairs = 0
        incomplete += rt.get("incompletePaths", 0)
        for rec in rt["records"]:
            a = rec["arrivals"]
            delivered = {p for p, relay in zip(a["peer"], a["relay"]) if not relay}
            copies_by_peer = defaultdict(list)
            for i, p in enumerate(a["peer"]):
                copies_by_peer[p].append(a["hopCount"][i])
            for hops in copies_by_peer.values():
                if len(hops) > 1:
                    second_copies += 1
                    shorter_later += min(hops[1:]) < hops[0]
            for s in members[rec["channelIdHex"]] - {rec["origin"]}:
                d = rec["hopDistance"][s]
                key = str(d) if d >= 0 else "none"
                delivery[key][0] += 1
                pairs += 1
                if s in delivered:
                    delivery[key][1] += 1
                    delivered_pairs += 1
                elif grid:
                    x, y = grid["x"], grid["y"]
                    dist = lambda p: max(abs(x[p] - x[s]), abs(y[p] - y[s]))
                    i = min(range(len(a["peer"])), key=lambda i: (dist(a["peer"][i]), a["hopCount"][i]))
                    miss_closest[(dist(a["peer"][i]), a["hopCount"][i])] += 1
        per_seed.append(f"{r['run']['seed']}:{delivered_pairs}/{pairs}")
        for c in rt["copies"]:
            if c.get("stretch") is not None:
                stretch[c["hopDistance"]].append(c["stretch"])
            for h in c["hops"]:
                if h["kind"] != "focus":
                    continue
                focus += 1
                sender, receiver = h.get("sender"), h.get("receiver")
                if sender and receiver and receiver["minHopsToSubscriber"] >= sender["minHopsToSubscriber"]:
                    no_progress += 1
                for g in (sender, receiver):
                    if g and g["minHopsToSubscriber"] != 255:
                        max_min_hops = max(max_min_hops, g["minHopsToSubscriber"])

    print("delivered/expected per seed:", " ".join(per_seed))
    order = sorted(delivery, key=lambda k: (k == "none", int(k) if k != "none" else 0))
    print("delivery by hop distance:", ", ".join(f"{k}: {delivery[k][1]}/{delivery[k][0]} = {delivery[k][1] / delivery[k][0]:.3f}" for k in order))
    print("path stretch by hop distance (mean / p95 / max):",
          ", ".join(f"{d}: {statistics.mean(v):.2f} / {pct(v, 0.95)} / {max(v)}" for d, v in sorted(stretch.items())))
    bpd = [r["wire"]["bytesPerDeliveredRecord"] for r in runs if r["wire"]["bytesPerDeliveredRecord"] is not None]
    p95 = [r["relayBuffer"]["peerBytes"]["p95"] for r in runs]
    print(f"bytes per delivered Record: mean {statistics.mean(bpd):.0f}, min {min(bpd):.0f}, max {max(bpd):.0f}")
    print(f"p95 Relay Buffer bytes per Peer: mean {statistics.mean(p95):.0f}, min {min(p95):.0f}, max {max(p95):.0f}")
    sm = [r.get("scenarioMetrics", {}) for r in runs]
    for group in ("near", "far"):
        if group in sm[0]:
            g = [m[group] for m in sm]
            p50 = [x["latencyMs"]["p50"] for x in g if x["latencyMs"]["p50"] is not None]
            p95g = [x["latencyMs"]["p95"] for x in g if x["latencyMs"]["p95"] is not None]
            print(f"{group}: delivery mean {statistics.mean(x['deliveryRatio'] for x in g):.3f} "
                  f"(min {min(x['deliveryRatio'] for x in g):.3f}), within deadline mean "
                  f"{statistics.mean(x['deliveredWithinDeadlineRatio'] for x in g):.3f}, latency p50 median "
                  f"{statistics.median(p50) / 1000:.1f} s, p95 median {statistics.median(p95g) / 1000:.1f} s")
    if "gradientRoutingConverged" in sm[0]:
        print(f"gradient routing converged on {sum(1 for m in sm if m['gradientRoutingConverged'])} of {len(runs)} seeds")
    print(f"incomplete paths: {incomplete}")
    print(f"Focus hops: {focus}, with no progress (receiver minHopsToSubscriber >= sender's): {no_progress}")
    print(f"Peers that held a second copy of a Record: {second_copies} (later copy at a lower hop count: {shorter_later})")
    print(f"largest advertised minHopsToSubscriber: {max_min_hops}")
    if miss_closest:
        print("missed subscribers, (seat distance of the nearest copy, its hop count): count:",
              ", ".join(f"{k}: {v}" for k, v in sorted(miss_closest.items())))


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    main(sys.argv[1])
