"""ace-gen: make songs with ACE Music V1 Flash from the command line (Apple Silicon, MLX).

The same engine the Mac app runs, without the app. The model loads once; every track of a batch
then reuses it.

  ace-gen --prompt "dark ambient synth, slow pads" --seconds 90 --instrumental --out track.wav
  ace-gen --batch tracks.jsonl --out-dir music/

A batch file has one JSON object per line, with the same keys as the options:
  {"prompt": "...", "seconds": 90, "instrumental": true, "seed": 7, "out": "forest.wav"}
Lines without "out" are named 001.wav, 002.wav, ... in --out-dir. A track whose output already
exists is skipped, so an interrupted batch can be started again.

Output format from the extension: .wav (24-bit), .flac, or .mp3 / .opus / .ogg / .m4a (ffmpeg).
Songs made with ACE Music: ACE Music v1 Flash is licensed under the ACE Music v1 Flash Community
License Agreement, Copyright © 2026 TimeDomain, Inc. All Rights Reserved. Credit: ACE Music,
https://acemusic.ai.
"""
import argparse
import json
import os
import shutil
import subprocess
import sys
import tempfile
import time
from pathlib import Path

APP_DATA = Path.home() / "Library/Application Support/Localhost Recording Studio"
SIDECAR = Path(__file__).resolve().parents[1]


def parse():
    ap = argparse.ArgumentParser(prog="ace-gen", description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--prompt", help="style: genre, instruments, mood, tempo words")
    ap.add_argument("--seconds", type=float, default=60, help="length, up to 600 (default 60)")
    ap.add_argument("--instrumental", action="store_true", help="no vocals (also when no lyrics are given)")
    ap.add_argument("--lyrics", help="lyrics with [Verse] / [Chorus] tags")
    ap.add_argument("--lyrics-file", type=Path)
    ap.add_argument("--seed", type=int, help="default: random")
    ap.add_argument("--steps", type=int, default=15, choices=[8, 15], help="8 sketch, 15 final (default)")
    ap.add_argument("--precision", default="8bit", choices=["4bit", "8bit", "bf16"], help="language model weights")
    ap.add_argument("--plan", default="score", choices=["score", "off"], help="write a score first (default) or not")
    ap.add_argument("--bpm", type=int)
    ap.add_argument("--key", help='e.g. "A minor", "F# major"')
    ap.add_argument("--out", type=Path, help="output file (.wav .flac .mp3 .opus .ogg .m4a)")
    ap.add_argument("--batch", type=Path, help="JSON lines file, one track per line")
    ap.add_argument("--out-dir", type=Path, default=Path("."), help="where batch tracks without 'out' go")
    ap.add_argument("--format", default="wav", help="extension for batch tracks without 'out' (default wav)")
    ap.add_argument("--keep", action="store_true", help="keep each song's folder (song.json, tokens, score) beside the file")
    ap.add_argument("--engine-dir", type=Path, default=Path(os.environ.get("STUDIO_ACE_ENGINE_DIR") or APP_DATA / "engines/acemusic"))
    ap.add_argument("--models-dir", type=Path, default=Path(os.environ.get("STUDIO_ACE_MODELS_DIR") or APP_DATA / "models/ace-music-v1-flash/mlx"))
    a = ap.parse_args()
    if not a.batch and not (a.prompt and a.out):
        ap.error("give --prompt and --out, or --batch")
    return a


def jobs(a):
    base = {k: getattr(a, k) for k in ("prompt", "seconds", "instrumental", "lyrics", "seed", "steps", "precision", "plan", "bpm", "key")}
    if a.lyrics_file:
        base["lyrics"] = a.lyrics_file.read_text()
    if not a.batch:
        yield {**base, "out": a.out}
        return
    for i, line in enumerate(a.batch.read_text().splitlines(), 1):
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        j = {**base, **json.loads(line)}
        j["out"] = Path(j["out"]) if j.get("out") else Path(f"{i:03d}.{a.format}")
        if not j["out"].is_absolute():
            j["out"] = a.out_dir / j["out"]
        yield j


class Engine:
    def __init__(self, a, logs):
        py = a.engine_dir / ".venv/bin/python"
        if not py.exists():
            sys.exit(f"ace-gen: no engine at {a.engine_dir} (run the model setup in the app once, or pass --engine-dir)")
        if not (a.models_dir / "dit").is_dir():
            sys.exit(f"ace-gen: no weights at {a.models_dir} (pass --models-dir)")
        env = {**os.environ, "PYTHONPATH": str(SIDECAR), "PYTHONUNBUFFERED": "1"}
        self.p = subprocess.Popen([str(py), "-m", "studio_engine"], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                  stderr=open(logs / "engine.log", "a"), text=True, env=env, bufsize=1)
        self.n = 0
        self.read(lambda m: m.get("event") == "ready")
        self.call("configure", backend="ace", family="ace", models_dir=str(a.models_dir), logs_dir=str(logs))

    def read(self, pred):
        while True:
            line = self.p.stdout.readline()
            if not line:
                sys.exit("ace-gen: the engine stopped (see engine.log)")
            m = json.loads(line)
            if pred(m):
                return m
            if m.get("event") == "progress":
                yield_progress(m)

    def call(self, cmd, **kw):
        self.n += 1
        rid = f"r{self.n}"
        self.p.stdin.write(json.dumps({"id": rid, "cmd": cmd, **kw}) + "\n")
        self.p.stdin.flush()
        m = self.read(lambda m: m.get("id") == rid)
        if not m.get("ok"):
            raise RuntimeError(m.get("error"))
        return m.get("result")

    def close(self):
        try:
            self.p.stdin.write(json.dumps({"id": "bye", "cmd": "shutdown"}) + "\n")
            self.p.stdin.flush()
            self.p.wait(timeout=30)
        except Exception:
            self.p.kill()


_last = [None]


def yield_progress(m):
    key = (m.get("stage"), m.get("label"))
    if key != _last[0]:
        _last[0] = key
        print(f"    {m.get('elapsed', 0):6.1f}s  {m.get('label') or m.get('stage')}", file=sys.stderr)


def convert(src, dst):
    dst.parent.mkdir(parents=True, exist_ok=True)
    ext = dst.suffix.lower()
    if ext == ".flac":
        shutil.copyfile(src, dst)
        return
    ff = shutil.which("ffmpeg")
    if ff:
        codec = {".wav": ["-c:a", "pcm_s24le"], ".mp3": ["-c:a", "libmp3lame", "-q:a", "2"],
                 ".opus": ["-c:a", "libopus", "-b:a", "160k"], ".ogg": ["-c:a", "libopus", "-b:a", "160k"],
                 ".m4a": ["-c:a", "aac", "-b:a", "256k"]}.get(ext)
        if codec is None:
            raise SystemExit(f"ace-gen: unknown output format {ext}")
        subprocess.run([ff, "-loglevel", "error", "-y", "-i", str(src), *codec, str(dst)], check=True)
        return
    if ext == ".wav" and shutil.which("afconvert"):
        subprocess.run(["afconvert", "-f", "WAVE", "-d", "LEI24", str(src), str(dst)], check=True)
        return
    raise SystemExit(f"ace-gen: {ext} needs ffmpeg (brew install ffmpeg); .flac works without it")


def main():
    a = parse()
    todo = list(jobs(a))
    work = Path(tempfile.mkdtemp(prefix="ace-gen-"))
    eng = None
    made = failed = 0
    try:
        for i, j in enumerate(todo, 1):
            out = Path(j["out"])
            if out.exists():
                print(f"[{i}/{len(todo)}] {out} exists, skipped", file=sys.stderr)
                continue
            if eng is None:
                print("loading the engine ...", file=sys.stderr)
                eng = Engine(a, work)
            seed = j.get("seed") if j.get("seed") is not None else int.from_bytes(os.urandom(4), "big") % 2**31
            lyrics = "" if j.get("instrumental") or not j.get("lyrics") else j["lyrics"]
            song = work / f"song-{i:03d}"
            args = dict(job=f"j{i}", output_dir=str(song), title=out.stem, style=j["prompt"], lyrics=lyrics,
                        instrumental=not lyrics, mode=j.get("plan") or "score", seed=seed, steps=int(j.get("steps") or 15),
                        max_seconds=float(j.get("seconds") or 60), precision=j.get("precision") or "8bit")
            if j.get("bpm"):
                args["bpm"] = int(j["bpm"])
            if j.get("key"):
                args["keyscale"] = j["key"]
            print(f"[{i}/{len(todo)}] {out}  seed {seed}  {args['max_seconds']:.0f}s  {j['prompt'][:70]}", file=sys.stderr)
            t = time.time()
            eng.call("generate", **args)
            res = eng.read(lambda m: m.get("event") in ("job_done", "job_failed"))
            if res["event"] == "job_failed":
                print(f"    FAILED: {res.get('error')}", file=sys.stderr)
                failed += 1
                continue
            audio = next(song.glob("audio.*"))
            convert(audio, out)
            if a.keep:
                shutil.copytree(song, out.with_suffix(".song"), dirs_exist_ok=True)
            r = res.get("result") or {}
            plan = r.get("plan") or {}
            print(f"    done in {time.time() - t:.0f}s: {r.get('audio_seconds', 0):.1f}s of audio"
                  f"{'  ' + str(plan.get('bpm')) + ' BPM ' + str(plan.get('keyscale')) if plan else ''}", file=sys.stderr)
            print(json.dumps({"out": str(out), "seed": seed, "seconds": r.get("audio_seconds"), "plan": plan}), flush=True)
            made += 1
    finally:
        if eng:
            eng.close()
        shutil.rmtree(work, ignore_errors=True)
    print(f"{made} made, {failed} failed", file=sys.stderr)
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
