"""Drive the sidecar's ACE Music backend like the app does (JSON lines over stdio): generate,
stop and resume, re-render at more steps (refine), redo from a point (retake).

usage: python tools/e2e_ace.py <python-of-the-ACE-env> <out-root> <models-dir> [precision]
"""
import json
import os
import subprocess
import sys
import time
from pathlib import Path

py, root, models = sys.argv[1], Path(sys.argv[2]), sys.argv[3]
precision = sys.argv[4] if len(sys.argv) > 4 else "4bit"
root.mkdir(parents=True, exist_ok=True)
here = Path(__file__).resolve().parents[1]
env = {**os.environ, "PYTHONPATH": str(here), "PYTHONUNBUFFERED": "1"}
proc = subprocess.Popen([py, "-m", "studio_engine"], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                        stderr=open(root / "sidecar.log", "w"), text=True, env=env, bufsize=1)
n = 0
STYLE = "Energetic synthwave pop, female vocal, driving bass, 120 BPM"
LYRICS = ("[Verse]\nNeon rain on an empty street\nI hear the city skip a beat\n"
          "[Chorus]\nRun, run, run into the light\nNobody sleeps in the city tonight\n")


def call(cmd, **kw):
    global n
    n += 1
    proc.stdin.write(json.dumps({"id": f"r{n}", "cmd": cmd, **kw}) + "\n")
    proc.stdin.flush()
    while True:
        msg = json.loads(proc.stdout.readline())
        if msg.get("id") == f"r{n}":
            if not msg["ok"]:
                raise RuntimeError(msg["error"])
            return msg["result"]
        print("  evt", msg)


def wait(job, cancel_at=None):
    last = None
    while True:
        msg = json.loads(proc.stdout.readline())
        if msg.get("event") == "progress":
            key = (msg["stage"], msg["label"])
            if key != last or msg["stage"] in ("nar",):
                print(f"  [{msg['elapsed']:7.1f}s] {msg['stage']:8s} {msg['label']} "
                      f"{msg.get('done')}/{msg.get('total')} {msg.get('unit') or ''}")
                last = key
            if cancel_at and msg["stage"] == cancel_at[0] and (msg.get("done") or 0) >= cancel_at[1]:
                n_before = n
                proc.stdin.write(json.dumps({"id": "c", "cmd": "cancel", "job": job}) + "\n")
                proc.stdin.flush()
                cancel_at = None
        elif msg.get("event") == "job_done":
            return msg["result"]
        elif msg.get("event") == "job_failed":
            return {"failed": msg["error"], "cancelled": msg.get("cancelled")}
        elif msg.get("id") == "c":
            print("  cancel ->", msg)


def show(label, t, res):
    keys = ("audio_seconds", "truncated", "token_frames", "seam", "section")
    print(label, round(time.time() - t, 1), "s", json.dumps({k: res.get(k) for k in keys if k in res}))
    timing = res.get("engine_timing") or {}
    print("  timing", json.dumps(timing, default=str)[:400])


print(json.loads(proc.stdout.readline()))
print(call("configure", backend="ace", family="ace", models_dir=models, logs_dir=str(root / "logs")))
info = call("info")
print({k: info[k] for k in ("backend", "venv_ok", "versions", "weights") if k in info})
common = dict(style=STYLE, lyrics=LYRICS, mode="off", precision=precision)

# 1. generate, stopped partway through the music tokens, then resumed
t = time.time()
call("generate", job="g1", output_dir=str(root / "gen"), title="E2E", seed=42, steps=8, max_seconds=40, **common)
res = wait("g1", cancel_at=("semantic", 300))
print("STOPPED", round(time.time() - t, 1), "s", res)
assert res.get("cancelled"), res
t = time.time()
call("generate", job="g1", output_dir=str(root / "gen"), title="E2E", seed=42, steps=8, max_seconds=40,
     resume=True, **common)
gen = wait("g1")
show("GENERATE (resumed)", t, gen)
assert "failed" not in gen, gen

# 2. refine: the same tokens at the full 15 steps
t = time.time()
call("rerender", job="r1", source_dir=str(root / "gen"), output_dir=str(root / "refine"), seed=42, steps=15,
     **common)
ref = wait("r1")
show("REFINE", t, ref)
assert "failed" not in ref, ref

# 3. redo from 16 s (retake) with another seed
t = time.time()
call("extend", job="e1", source_dir=str(root / "gen"), output_dir=str(root / "retake"), section_start=16.0,
     section_end=None, seed=4243, steps=8, **common)
ext = wait("e1")
show("RETAKE", t, ext)
assert "failed" not in ext, ext

for d in ("gen", "refine", "retake"):
    print(d, call("stats", path=str(root / d / "audio.flac")))
call("shutdown")
