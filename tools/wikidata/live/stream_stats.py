#!/usr/bin/env python3
"""Summarise a make_patch stats file: batches, changes per batch distribution, shape-predicate share."""
import sys, json, statistics
from datetime import datetime, timezone
for f in sys.argv[1:]:
    st = json.load(open(f)); b = [x for x in st["batches"] if not x["empty"]]
    n = [x["D"] + x["A"] for x in b]; s = sorted(n)
    q = lambda p: s[min(len(s) - 1, int(p * (len(s) - 1) + 0.5))]
    touch = sum(1 for x in b if x["shapeD"] + x["shapeA"] > 0)
    tot = sum(n); sh = sum(x["shapeD"] + x["shapeA"] for x in b)
    first = datetime.fromtimestamp(b[0]["window"], timezone.utc).isoformat(); last = datetime.fromtimestamp(b[-1]["window"], timezone.utc).isoformat()
    print(json.dumps(dict(file=f, window_s=st["window_s"], windows=len(st["batches"]), batches=len(b), first_window=first, last_window=last,
        revisions=sum(x["revisions"] for x in b), D=sum(x["D"] for x in b), A=sum(x["A"] for x in b), changes=tot,
        min=s[0], p10=q(.1), p25=q(.25), p50=q(.5), p75=q(.75), p90=q(.9), p99=q(.99), max=s[-1], mean=round(tot / len(b), 1),
        frac_batches_touching_shape_preds=round(touch / len(b), 4), frac_changes_on_shape_preds=round(sh / tot, 4),
        cancelled_within_batch=sum(x["cancelled"] for x in b))))
