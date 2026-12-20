"""studio-gen: make songs from the command line with the models the app installed.

The same engines the desktop app runs, without the app. The model loads once; every track of a
batch then reuses it (yue2.cpp on Linux loads it for each song).

  studio-gen --prompt "doom jazz, female vocal" --lyrics-file moon.txt --out moon.flac
  studio-gen --model yue2 --prompt "fast punk rock" --lyrics-file song.txt --steps 8 --out sketch.wav
  studio-gen --model ace --prompt "dark ambient synth, slow pads" --seconds 90 --instrumental --out track.wav
  studio-gen --batch tracks.jsonl --out-dir music/
  studio-gen --list

Models:
  ftw    YuE2-RS-FTW-4.6B v2 by Ruach Studio (default), up to 8 minutes
  yue2   YuE2-3B by M-A-P, faster, up to 6 minutes
  ace    ACE Music V1 Flash by ACE Music, up to 10 minutes; Apple Silicon only; takes --bpm and --key

--seconds: ACE Music plans a song of that length. The YuE2 models end a song themselves, and
--seconds only cuts it off there. Without it they run as long as they like.

A batch file has one JSON object per line, with the same keys as the options:
  {"prompt": "...", "lyrics": "[Verse]\\n...", "seconds": 90, "seed": 7, "out": "forest.wav"}
Lines without "out" are named 001.wav, 002.wav, ... in --out-dir. A track whose output already
exists is skipped, so an interrupted batch can be started again. One model makes the whole batch.

Output format from the extension: .wav (24-bit), .flac, or .mp3 / .opus / .ogg / .m4a (ffmpeg).

Each model has its own licence, which you accept in the app's model setup; --list shows them.
Songs made with ACE Music: ACE Music v1 Flash is licensed under the ACE Music v1 Flash Community
License Agreement, Copyright © 2026 TimeDomain, Inc. All Rights Reserved. Credit: ACE Music,
https://acemusic.ai.
"""
import argparse
import json
import os
import platform
import shutil
import subprocess
import sys
import tempfile
import time
from pathlib import Path

SIDECAR = Path(__file__).resolve().parents[1]
REGISTRY = SIDECAR.parent / "assets/models/registry.json"
MODELS = {"ftw": "yue2-rs-ftw-4.6b-v2", "yue2": "yue2-3b", "ace": "ace-music-v1-flash"}
OPTIONS = ("prompt", "seconds", "instrumental", "lyrics", "seed", "steps", "precision", "plan", "bpm", "key", "guidance")
FORMATS = (".wav", ".flac", ".mp3", ".opus", ".ogg", ".m4a")
MAC = platform.system() == "Darwin"


def data_dir():
    """The app's data folder (lib/core/paths.dart)."""
    if os.environ.get("STUDIO_DATA_DIR"):
        return Path(os.environ["STUDIO_DATA_DIR"])
    if MAC:
        return Path.home() / "Library/Application Support/Localhost Recording Studio"
    return Path(os.environ.get("XDG_DATA_HOME") or Path.home() / ".local/share") / "localhost-recording-studio"


def memory_bytes():
    return os.sysconf("SC_PAGE_SIZE") * os.sysconf("SC_PHYS_PAGES")


class Setup:
    """Where one model's engine and weights are, the way the app finds them
    (lib/core/engine/sidecar_runtimes.dart), and its own defaults from the registry."""

    def __init__(self, name, a):
        self.name = name
        self.spec = next(m for m in json.loads(REGISTRY.read_text())["models"] if m["id"] == MODELS[name])
        self.ace = self.spec["family"] == "ace"
        self.limits = self.spec["limits"]
        self.data = data_dir()
        try:
            settings = json.loads((self.data / "settings.json").read_text())
        except (OSError, ValueError):
            settings = {}
        self.runtime = lambda key: settings.get(f"runtime.{key}") or None
        self.cpp = not self.ace and not (MAC and platform.machine() == "arm64")
        kind = "gguf" if self.cpp else "mlx"
        self.format = next(f for f in self.spec["formats"] if f["id"] == kind)
        own = self.data / "models" / self.spec["id"] / kind
        engines = self.data / "engines"
        pick = lambda *choices: Path(next(c for c in choices if c)).expanduser().absolute()
        env = os.environ.get
        if self.ace:
            self.engine = pick(a.engine_dir, self.runtime("acemlx.dir"), env("STUDIO_ACE_ENGINE_DIR"), engines / "acemusic")
            self.weights = pick(a.models_dir, env("STUDIO_ACE_MODELS_DIR"), self.runtime("acemlx.modelDir"), own)
            self.python = self.engine / ".venv/bin/python"
            self.files = [self.weights / d for d in ("lm", "dit", "decoder")]
            self.config = {"backend": "ace", "models_dir": str(self.weights)}
            self.precisions, self.modes, precision, mode = ("4bit", "8bit", "bf16"), ("score", "off"), "8bit", "score"
        elif self.cpp:
            self.engine = pick(a.engine_dir, self.runtime("yue2cpp.binDir"), engines / "yue2.cpp/build")
            self.weights = pick(a.models_dir, self.runtime("gguf.dir"), own)
            self.python = self.data / "sidecar-venv/bin/python"
            variants = [{f["role"]: self.weights / f["name"] for f in v["files"]} for v in self.format["variants"]]
            there = [v for v in variants if all(f.exists() for f in v.values())]
            files = (there or variants)[-1]
            self.files = [self.engine / "yue-synth", *files.values()]
            self.config = {"backend": "yue2cpp", "yue2cpp_bin_dir": str(self.engine),
                           "gguf_model": str(files["backbone"]), "gguf_vae": str(files["vae"])}
            if self.runtime("yue2cpp.device"):
                self.config["device"] = self.runtime("yue2cpp.device")
            self.precisions, self.modes, precision, mode = (), ("full", "melody", "off"), None, "full"
        else:
            repo = self.format["repo"].split("/")[-1]
            self.engine = pick(a.engine_dir, self.runtime("mlx.dir"), env("STUDIO_MLX_ENGINE_DIR"), engines / "mlx-Yue")
            # A folder the user brought holds YuE2-3B, no other model.
            brought = None if self.format.get("convert") else self.runtime("mlx.modelDir")
            checkout = self.engine / "models" / repo
            model = (pick(a.models_dir) / repo if a.models_dir else Path(brought).expanduser() if brought
                     else checkout if not own.exists() and checkout.is_dir() else own / repo)
            vae = None if a.models_dir or self.format.get("convert") else self.runtime("mlx.vaeDir")
            vae = Path(vae).expanduser() if vae else model.parent / "vae"
            self.weights = model.parent
            self.python = self.engine / ".venv/bin/python"
            self.files = [model / "conversion.json", model / "nar-bf16.safetensors", vae / "model.safetensors"]
            self.config = {"backend": "mlx", "engine_dir": str(self.engine), "model_dir": str(model), "vae_dir": str(vae)}
            self.precisions, self.modes, precision, mode = ("8bit", "bf16"), ("full", "melody", "off"), "8bit", "full"
        self.config["family"] = self.spec["family"]
        if shutil.which("ffmpeg"):
            self.config["ffmpeg"] = shutil.which("ffmpeg")
        self.defaults = {"steps": self.limits["default_steps"], "precision": precision, "plan": mode,
                         "seconds": 60 if self.ace else self.limits["max_seconds"]}

    def problem(self):
        """Why this model cannot run here, or None."""
        if self.ace and not (MAC and platform.machine() == "arm64"):
            return "needs a Mac with Apple Silicon"
        need = (self.format.get("requires") or {}).get("memory_bytes", 0)
        if memory_bytes() < need:
            return f"needs a computer with more memory (about {need / 1e9:.0f} GB)"
        if not self.python.exists():
            return f"no engine: {self.python} is missing"
        gone = [f for f in self.files if not f.exists()]
        return f"not installed: {gone[0]} is missing" if gone else None

    def check(self, j):
        """What is wrong with one track's options for this model, or None."""
        if not isinstance(j.get("prompt"), str) or not j["prompt"].strip():
            return "no prompt"
        if j["steps"] not in self.limits["steps"]:
            return f"steps must be one of {', '.join(map(str, self.limits['steps']))}"
        if not isinstance(j["seconds"], (int, float)) or not 5 <= j["seconds"] <= self.limits["max_seconds"]:
            return f"seconds must be 5 to {self.limits['max_seconds']}"
        if j["plan"] not in self.modes:
            return f"plan must be one of {', '.join(self.modes)}"
        if j.get("precision") and j["precision"] not in self.precisions:
            return f"precision must be one of {', '.join(self.precisions)}" if self.precisions else "precision is fixed by the GGUF file"
        if not self.ace and (j.get("bpm") or j.get("key")):
            return "bpm and key are for ACE Music; write the tempo into the prompt"
        if self.ace and j.get("guidance") is not None:
            return "guidance is for the YuE2 models"
        if j["out"].suffix.lower() not in FORMATS:
            return f"unknown output format {j['out'].suffix or '(no extension)'}"
        return None

    def args(self, j, seed):
        lyrics = "" if j.get("instrumental") else j.get("lyrics") or ""
        args = dict(style=j["prompt"], lyrics=lyrics, instrumental=not lyrics.strip(), mode=j["plan"], seed=seed,
                    steps=j["steps"], max_seconds=float(j["seconds"]))
        if j.get("precision"):
            args["precision"] = j["precision"]
        if j.get("bpm"):
            args["bpm"] = int(j["bpm"])
        if j.get("key"):
            args["keyscale"] = j["key"]
        if self.spec.get("sampling"):
            args["sampling"] = self.spec["sampling"]
        if j.get("guidance") is not None:
            args["cfg_scale"] = float(j["guidance"])
        return args


def list_models(a):
    for name in MODELS:
        s = Setup(name, a)
        print(f"{name:5}  {s.spec['name']}  ({s.spec['licence']['name']})\n       {s.problem() or 'ready'}")


def parse():
    ap = argparse.ArgumentParser(prog="studio-gen", description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--model", default="ftw", choices=list(MODELS), help="default: ftw")
    ap.add_argument("--list", action="store_true", help="show the models and whether they are installed")
    ap.add_argument("--prompt", help="style: genre, instruments, voice, mood, tempo words")
    ap.add_argument("--lyrics", help="lyrics with [Verse] / [Chorus] tags")
    ap.add_argument("--lyrics-file", type=Path)
    ap.add_argument("--instrumental", action="store_true", help="no vocals (also when no lyrics are given)")
    ap.add_argument("--seconds", type=float, help="length, see above (default: ace 60, the others as long as the song needs)")
    ap.add_argument("--seed", type=int, help="default: random")
    ap.add_argument("--steps", type=int, help="ftw 8, 32, 64; yue2 8, 16, 32; ace 8, 15. 8 is a sketch (default: ftw and yue2 32, ace 15)")
    ap.add_argument("--plan", help="score written first: full, melody or off; ace: score or off (default: full / score)")
    ap.add_argument("--precision", help="language model weights on a Mac: 8bit (default), bf16; ace also 4bit")
    ap.add_argument("--guidance", type=float, help="yue2 and ftw: pull of the style and words (default: the model's own)")
    ap.add_argument("--bpm", type=int, help="ace only")
    ap.add_argument("--key", help='ace only, e.g. "A minor", "F# major"')
    ap.add_argument("--out", type=Path, help="output file (.wav .flac .mp3 .opus .ogg .m4a)")
    ap.add_argument("--batch", type=Path, help="JSON lines file, one track per line")
    ap.add_argument("--out-dir", type=Path, default=Path("."), help="where batch tracks without 'out' go")
    ap.add_argument("--format", default="wav", help="extension for batch tracks without 'out' (default wav)")
    ap.add_argument("--keep", action="store_true", help="keep each song's folder (song.json, tokens, score) beside the file")
    ap.add_argument("--engine-dir", type=Path, help="the engine, when it is not the app's own")
    ap.add_argument("--models-dir", type=Path, help="the model's weights, when they are not the app's own")
    a = ap.parse_args()
    if not a.list and not a.batch and not (a.prompt and a.out):
        ap.error("give --prompt and --out, or --batch")
    return a


def jobs(a, setup):
    base = {k: getattr(a, k) for k in OPTIONS}
    if a.lyrics_file:
        base["lyrics"] = a.lyrics_file.read_text(encoding="utf-8")
    rows = [(None, {"out": a.out})]
    if a.batch:
        rows = [(i, line) for i, line in enumerate(a.batch.read_text(encoding="utf-8").splitlines(), 1)
                if line.strip() and not line.lstrip().startswith("#")]
    for i, row in rows:
        where = f"{a.batch} line {i}: " if i else ""
        if i:
            try:
                row = json.loads(row)
                if not isinstance(row, dict):
                    raise ValueError("not a JSON object")
            except ValueError as e:
                sys.exit(f"studio-gen: {where}{e}")
            if row.pop("model", setup.name) != setup.name:
                sys.exit(f"studio-gen: {where}one model makes the whole batch; choose it with --model")
            unknown = set(row) - set(OPTIONS) - {"out"}
            if unknown:
                sys.exit(f"studio-gen: {where}unknown key {', '.join(sorted(unknown))}")
        j = {**base, **row}
        for k, v in setup.defaults.items():
            if j.get(k) is None:
                j[k] = v
        j["out"] = Path(j["out"]) if j.get("out") else Path(f"{i:03d}.{a.format}")
        if i and not j["out"].is_absolute():
            j["out"] = a.out_dir / j["out"]
        wrong = setup.check(j)
        if wrong:
            sys.exit(f"studio-gen: {where}{wrong}")
        yield j


class Engine:
    def __init__(self, setup, logs):
        env = {**os.environ, "PYTHONPATH": str(SIDECAR), "PYTHONUNBUFFERED": "1", "MLX_ENABLE_TF32": "0"}
        self.log = logs / "engine.log"
        self.p = subprocess.Popen([str(setup.python), "-m", "studio_engine"], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                  stderr=open(self.log, "a"), text=True, encoding="utf-8", env=env, bufsize=1)
        self.n = 0
        self.read(lambda m: m.get("event") == "ready")
        self.call("configure", **setup.config, **({"logs_dir": str(logs)} if setup.ace else {}))

    def read(self, pred):
        while True:
            line = self.p.stdout.readline()
            if not line:
                tail = self.log.read_text(errors="replace")[-1500:]
                sys.exit(f"{tail}\nstudio-gen: the engine stopped")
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
            raise SystemExit(f"studio-gen: unknown output format {ext}")
        subprocess.run([ff, "-loglevel", "error", "-y", "-i", str(src), *codec, str(dst)], check=True)
        return
    if ext == ".wav" and shutil.which("afconvert"):
        subprocess.run(["afconvert", "-f", "WAVE", "-d", "LEI24", str(src), str(dst)], check=True)
        return
    raise SystemExit(f"studio-gen: {ext} needs ffmpeg (brew install ffmpeg); .flac works without it")


def main():
    a = parse()
    if a.list:
        return list_models(a)
    setup = Setup(a.model, a)
    todo = list(jobs(a, setup))
    problem = setup.problem()
    if problem:
        sys.exit(f"studio-gen: {setup.spec['name']} {problem}\n"
                 "Install the model in the app's model setup, or pass --engine-dir and --models-dir. studio-gen --list shows what is ready.")
    work = Path(tempfile.mkdtemp(prefix="studio-gen-"))
    eng = None
    made = failed = 0
    try:
        for i, j in enumerate(todo, 1):
            out = j["out"]
            if out.exists():
                print(f"[{i}/{len(todo)}] {out} exists, skipped", file=sys.stderr)
                continue
            if eng is None:
                print(f"{setup.spec['name']}: loading the engine ...", file=sys.stderr)
                eng = Engine(setup, work)
            seed = j["seed"] if j.get("seed") is not None else int.from_bytes(os.urandom(4), "big") % 2**31
            song = work / f"song-{i:03d}"
            print(f"[{i}/{len(todo)}] {out}  seed {seed}  {j['steps']} steps  {j['prompt'][:70]}", file=sys.stderr)
            t = time.time()
            eng.call("generate", job=f"j{i}", output_dir=str(song), title=out.stem, **setup.args(j, seed))
            res = eng.read(lambda m: m.get("event") in ("job_done", "job_failed"))
            if res["event"] == "job_failed":
                print(f"    FAILED: {res.get('error')}", file=sys.stderr)
                failed += 1
                continue
            convert(next(song.glob("audio.*")), out)
            if a.keep:
                shutil.copytree(song, out.with_suffix(".song"), dirs_exist_ok=True)
            r = res.get("result") or {}
            plan = r.get("plan") or {}
            cut = bool((r.get("truncated") or {}).get("semantic")) and not setup.ace
            print(f"    done in {time.time() - t:.0f}s: {r.get('audio_seconds', 0):.1f}s of audio"
                  f"{'  ' + str(plan.get('bpm')) + ' BPM ' + str(plan.get('keyscale')) if plan else ''}"
                  f"{', cut off at the length limit' if cut else ''}", file=sys.stderr)
            print(json.dumps({"out": str(out), "model": setup.spec["id"], "seed": seed, "seconds": r.get("audio_seconds"),
                              "plan": plan, "cut": cut}), flush=True)
            made += 1
    finally:
        if eng:
            eng.close()
        shutil.rmtree(work, ignore_errors=True)
    print(f"{made} made, {failed} failed", file=sys.stderr)
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
