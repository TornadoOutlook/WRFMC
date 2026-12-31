"""Prepares the large-scale weather of a coming scenario in its own low-priority process. Usage: prespin.py
JSON, a dict with args, kw (for SynopticDriver) and date (ISO)."""
import json, os, sys, time
from datetime import datetime

if __name__ == "__main__":
    if hasattr(os, "nice"): os.nice(10)         # Windows has none: sidecar.py starts this with a low priority there
    from coupling import SynopticDriver
    a = json.loads(sys.argv[1]); d = datetime.fromisoformat(a["date"]); kw = a["kw"]
    if kw.get("sliders"): kw["sliders"] = tuple(kw["sliders"])
    s = SynopticDriver(*a["args"], log=lambda *_: None, date=lambda: d, **kw)
    s.ready.wait()
    for _ in range(600):
        if os.path.exists(a["args"][1]): sys.exit(0)
        time.sleep(0.1)
    sys.exit(1)
