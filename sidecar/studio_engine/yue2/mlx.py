"""YuE2 on MLX: wraps lyra (vanch007/mlx-Yue) without modifying it.

Must run inside the mlx-Yue virtual environment (lyra + yue2 importable). The pipeline stays
resident between jobs; it is rebuilt only when the AR precision or the model paths change.
Progress comes from overriding the pipeline's `_status` context manager (the single place every
stage reports through: token advance, ODE step updates and VAE tile updates).
"""
from __future__ import annotations

import contextlib
import dataclasses
import json
import os
import subprocess
import sys
import threading
import time
from pathlib import Path

import numpy as np

from ..backend_base import Backend
from ..common import Cancelled, Shown, memory_message, mlx_memory_budget, use_system_ffmpeg, wait_for_memory
from .prompt import (FRAME_RATE, SAMPLE_RATE, continuation_budget, guidance, shape_request,
                     whole_song_frames)

_STAGES = {
    "Verifying model files": "load",
    "Planning score": "plan",
    "Using provided score": "plan",
    "Generating song": "semantic",
    "Synthesizing audio": "nar",
    "Loading MLX audio decoder": "load",
    "Decoding audio": "vae",
}


def _stage_key(label: str) -> str:
    if label in _STAGES:
        return _STAGES[label]
    if label.startswith("Loading"):
        return "load"
    return "other"


class _StageProxy:
    """Duck-types yue2.progress._Stage (advance/update/set_total/token/finish)."""

    def __init__(self, backend, label, total, unit):
        self.backend, self.label, self.total, self.unit = backend, label, total, unit
        self.done = 0
        self.stage = _stage_key(label)
        if self.stage in ("plan", "semantic") and total is None:
            self.total = backend._token_totals.get(self.stage)
        self._last = 0.0
        self._send(force=True)

    def _send(self, force=False):
        now = time.monotonic()
        if force or now - self._last >= 0.2:
            self._last = now
            self.backend.progress(self.stage, self.label, self.done, self.total, self.unit)

    def advance(self, count=1):
        self.done += count
        self._send()

    def update(self, completed, total=None):
        self.done = completed
        if total is not None:
            self.total = total
        self._send(force=self.stage in ("nar", "vae"))

    def set_total(self, total):
        self.total = total

    def token(self, phase, token):
        self.advance()

    def finish(self, status="completed"):
        self._send(force=True)


class MLXBackend(Backend):
    name = "mlx"
    families = ("yue2",)
    frame_rate = FRAME_RATE
    sample_rate = SAMPLE_RATE

    def __init__(self, config, emit):
        super().__init__(config, emit)
        self.engine_dir = Path(config.get("engine_dir") or ".").expanduser()
        self.model_dir = Path(config.get("model_dir") or self.engine_dir / "models/mlx-Yue2-3B").expanduser()
        self.vae_dir = Path(config.get("vae_dir") or self.engine_dir / "models/vae").expanduser()
        self.memory_budget_gib = float(config.get("memory_budget_gib") or 0) or mlx_memory_budget()
        self._pipe = None
        self._pipe_key = None
        self._token_totals = {}

    # ------------------------------------------------------------------ status

    def info(self):
        info = {"backend": self.name, "engine_dir": str(self.engine_dir), "python": sys.executable,
                "model_dir": str(self.model_dir), "vae_dir": str(self.vae_dir),
                "resident": self._pipe_key is not None}
        try:
            import lyra  # noqa: F401
            import mlx.core as mx
            from importlib.metadata import version
            info["versions"] = {n: version(n) for n in ("mlx-yue", "mlx", "mlx-lm")}
            info["metal"] = bool(mx.metal.is_available())
            info["venv_ok"] = True
        except Exception as error:  # pragma: no cover - depends on the environment
            info["venv_ok"] = False
            info["venv_error"] = f"{type(error).__name__}: {error}"
        info["weights"] = _weights(self.model_dir, self.vae_dir)
        info["capabilities"] = self.capabilities()
        return info

    def doctor(self):
        exe = Path(sys.executable).parent / "mlx-yue"
        cmd = [str(exe) if exe.exists() else sys.executable, *([] if exe.exists() else ["-m", "lyra.cli"]),
               "doctor", "--model", str(self.model_dir), "--vae", str(self.vae_dir)]
        proc = subprocess.run(cmd, capture_output=True, text=True, cwd=str(self.engine_dir), timeout=300,
                              env={**os.environ, "MLX_ENABLE_TF32": "0"})
        try:
            report = json.loads(proc.stdout)
        except json.JSONDecodeError:
            report = {"status": "error", "stdout": proc.stdout[-2000:], "stderr": proc.stderr[-2000:]}
        report["exit_code"] = proc.returncode
        return report

    def capabilities(self):
        ra = self.engine_dir / "models/realaudio-v4/converted"
        mert = self.engine_dir / "models/hf-cache"
        present = (ra / "nar_lora.safetensors").exists() or any(ra.glob("*.safetensors")) if ra.is_dir() else False
        present = present and mert.is_dir()
        cover = _transcriber_ready(self.hf_cache)
        return {"extend": True, "rerender": True, "tokenize_audio": bool(present), "preview": True, "refine": True,
                "cover": cover,
                "cover_reason": None if cover else (
                    "Covers need the SheetSage2 transcriber and its MERT-v2 parent (about 2.8 GB) "
                    f"in {self.hf_cache}, and mlx-Yue's transcription extras."),
                "tokenize_reason": None if present else (
                    "Extending external audio needs the RealAudio v4 tokenizer head "
                    f"({ra}) and MERT-v2 weights ({mert}), about 3 GB, which are not installed. "
                    "They are not downloaded automatically.")}

    @property
    def hf_cache(self) -> Path:
        """The Hugging Face cache mlx-Yue's audio tools read (transcriber, MERT)."""
        return self.engine_dir / "models/hf-cache"

    # ------------------------------------------------------------------ pipeline

    def _pipeline(self, precision):
        key = (str(self.model_dir), str(self.vae_dir), precision)
        if self._pipe is not None and self._pipe_key == key:
            try:
                self._pipe._check_execution()
                return self._pipe
            except Exception:
                self.unload()
        self.unload()
        os.environ["MLX_ENABLE_TF32"] = "0"
        from lyra import YuE2Pipeline

        from . import checkpoints
        checkpoints.use(checkpoints.declared_repo(self.model_dir))

        backend = self

        class StudioPipeline(YuE2Pipeline):
            @contextlib.contextmanager
            def _status(self, label, *, total=None, unit=None):
                yield _StageProxy(backend, label, total, unit)

        self.progress("load", "Loading pipeline")
        self._pipe = StudioPipeline(self.model_dir, self.vae_dir, precision=precision, progress=True,
                                    memory_budget_gib=self.memory_budget_gib)
        self._pipe_key = key
        return self._pipe

    def unload(self):
        if self._pipe is not None:
            try:
                self._pipe.close()
            except Exception:
                pass
        self._pipe = None
        self._pipe_key = None

    # ------------------------------------------------------------------ helpers

    def _cancel_fn(self, cancel):
        return lambda: cancel.is_set()

    def _config(self, pipe, steps, sampling=None):
        """The solver steps and the model's own sampling (registry "sampling"; default m-a-p's)."""
        from yue2.protocol import GenerationConfig
        sampling = sampling or {}
        pipe.generation_config = GenerationConfig.from_dict(
            {"ode_steps": int(steps), **{k: dict(sampling[k]) for k in ("abc", "semantic") if sampling.get(k)}})

    def _render(self, pipe, semantic, seed, cancel, start=None, start_t=1.0):
        """NAR + VAE for a SemanticResult; returns (audio, latents, timing).

        Partway through a long solve a preview goes to work/preview.flac. With `start`, the solve
        refines those latents from `start_t` (see flow.solve)."""
        from . import flow
        cancelled = self._cancel_fn(cancel)
        steps = pipe.generation_config.ode_steps
        t0 = time.perf_counter()
        with pipe._status("Synthesizing audio", unit="steps") as status:
            def report(done, total):
                pipe._check_execution()
                status.update(done, total=total)

            latents = flow.solve(pipe, semantic, seed, steps, cancelled=cancelled, on_progress=report,
                                 preview_at=None if start is not None else flow.preview_step(steps),
                                 on_preview=self._write_preview, start=start, start_t=start_t)
        nar_seconds = time.perf_counter() - t0
        if cancel.is_set():
            raise Cancelled()
        t1 = time.perf_counter()
        audio = pipe.decode(latents, cancelled=cancelled)
        return audio, latents, {"nar_seconds": nar_seconds, "vae_seconds": time.perf_counter() - t1}

    def _write_preview(self, latents):
        """Decode a mid-solve estimate to work/preview.flac without touching the stage progress."""
        if self.work_dir is None:
            return
        import soundfile as sf
        from lyra.vae import load_decoder
        pipe = self._pipe
        if pipe._vae is None:
            pipe._vae = load_decoder(pipe.vae_dir)
        audio = np.clip(pipe._vae.decode(latents, full=False, core_frames=pipe.vae_core_frames), -1, 1)
        work = Path(self.work_dir)
        work.mkdir(parents=True, exist_ok=True)
        tmp = work / "preview.tmp.flac"
        sf.write(tmp, audio.T if audio.ndim == 2 and audio.shape[0] == 2 else audio, SAMPLE_RATE, subtype="PCM_16")
        tmp.replace(work / "preview.flac")

    def _run(self, fn, cancel=None):
        if cancel is not None:
            wait_for_memory(self.progress, cancel)
        try:
            return fn()
        except InterruptedError as error:
            raise Cancelled() from error
        except MemoryError as error:
            self.unload()
            raise Shown(memory_message(error)) from error

    # ------------------------------------------------------------------ jobs

    def tokenize_audio(self, path, cancel):
        if not self.capabilities()["tokenize_audio"]:
            raise RuntimeError(self.capabilities()["tokenize_reason"])
        from lyra.realaudio.pipeline import RealAudioPipeline
        self.progress("plan", "Tokenizing audio")
        ra = RealAudioPipeline(self._pipeline("bf16"),
                               converted_dir=self.engine_dir / "models/realaudio-v4/converted")
        tokens, _meta = ra.tokenize_audio(path)
        return [int(t) for t in tokens]

    def transcribe(self, audio, mode, out_dir, cancel):
        """The score SheetSage2 hears in a recording (ABC). mode full keeps the chords and the
        melody, melody only the melody. The transcriber is freed again afterwards."""
        caps = self.capabilities()
        if not caps["cover"]:
            raise RuntimeError(caps["cover_reason"])
        use_system_ffmpeg(self.config.get("ffmpeg"))
        import gc
        import shutil

        import mlx.core as mx
        from lyra.transcription.pipeline import transcribe
        out_dir = Path(out_dir)
        shutil.rmtree(out_dir, ignore_errors=True)
        self.progress("listen", "Listening", 0, None, "windows")

        def progress(event):
            if event.get("stage") == "encoding":
                self.progress("listen", "Listening", event["window"] - 1, event["windows"], "windows")

        try:
            result = self._run(lambda: transcribe(
                audio, out_dir, offline=True, cache_dir=str(self.hf_cache),
                task="full" if mode == "full" else "melody-full", cancelled=cancel.is_set, progress=progress))
        finally:
            gc.collect()
            mx.clear_cache()
        if cancel.is_set():
            raise Cancelled()
        score = out_dir / "score.abc"
        if result.get("status") != "complete" or result.get("truncated") or not score.is_file():
            raise ValueError("The recording could not be transcribed completely; no score to cover")
        self.progress("listen", "Listening", 1, 1, "windows")
        return score.read_text(encoding="utf-8")

    def generate(self, args, out_dir, cancel):
        return self._run(lambda: self._generate(args, cancel), cancel)

    def _generate(self, args, cancel):
        from yue2.protocol import SongRequest
        shaped = shape_request(args)
        pipe = self._pipeline(args.get("precision") or "bf16")
        self._config(pipe, args.get("steps") or 32, args.get("sampling"))
        request = SongRequest(style=shaped["style"], lyrics=shaped["lyrics"], cot=shaped["cot"],
                              seed=int(args["seed"]), abc=shaped["abc"], cfg_scale=guidance(args),
                              id=args.get("request_id") or "song")
        base = pipe.generation_config.semantic
        max_tokens = base.max_tokens
        if args.get("max_seconds"):
            max_tokens = max(1, min(max_tokens, int(round(float(args["max_seconds"]) * FRAME_RATE))))
        self._token_totals = {"plan": pipe.generation_config.abc.max_tokens, "semantic": max_tokens}
        cancelled = self._cancel_fn(cancel)
        start = time.perf_counter()
        plan = pipe.plan(request=request, cancelled=cancelled)
        # A long song has to leave room for its prompt and score in the model's context.
        max_tokens = min(max_tokens, whole_song_frames(len(plan.prefix)))
        self._token_totals["semantic"] = max_tokens
        semantic_sampling = {"max_tokens": max_tokens, "min_tokens": min(base.min_tokens, max_tokens)}
        config = pipe.effective_config(request, None, semantic_sampling)
        semantic = pipe.generate_semantic(plan, sampling=semantic_sampling, cancelled=cancelled)
        self.checkpoint(semantic.tokens, plan.abc, getattr(plan, "abc_ids", None), request.to_dict())
        audio, latents, render_timing = self._render(pipe, semantic, request.seed, cancel)
        timing = {"abc": plan.timing, "semantic": semantic.timing, **render_timing,
                  "load": dict(pipe.load_timing), "e2e_seconds": time.perf_counter() - start}
        return {"audio": audio, "codes": semantic.tokens, "abc": plan.abc, "plan": plan,
                "request": request.to_dict(), "config": config, "timing": timing, "latents": latents,
                "truncated": {"abc": bool(plan.truncated), "semantic": bool(semantic.truncated)}}

    def _source_plan(self, pipe, source, request, reuse_score=True):
        """A SymbolicPlan for `request` that carries the source's exact ABC ids when wanted."""
        from yue2.pipeline import SymbolicPlan
        from yue2.protocol import token_prefixes
        if request.cot == "off":
            return SymbolicPlan(request, None, [], token_prefixes(request, pipe.tokenizer)), False
        ids = source.get("abc_ids") if reuse_score else None
        if ids is None and reuse_score and source.get("abc"):
            ids = pipe.tokenizer.encode(source["abc"])
        if ids:
            return SymbolicPlan(request, source.get("abc") or pipe.tokenizer.decode(ids), list(ids),
                                token_prefixes(request, pipe.tokenizer, list(ids)),
                                {"seconds": 0.0, "output_tokens": 0, "reused_source_score": True}), False
        return None, True

    def rerender(self, source, args, out_dir, cancel):
        return self._run(lambda: self._rerender(source, args, cancel), cancel)

    def _rerender(self, source, args, cancel):
        from yue2.pipeline import SemanticResult
        from yue2.protocol import SongRequest
        pipe = self._pipeline(args.get("precision") or "bf16")
        self._config(pipe, args.get("steps") or 32, args.get("sampling"))
        src = source["request"]
        request = SongRequest(style=src.get("style", ""), lyrics=src.get("lyrics", ""),
                              cot=src.get("cot", "off"), seed=int(args["seed"]), abc=None,
                              cfg_scale=src.get("cfg_scale"), id=src.get("id") or "song")
        if source.get("abc") is None and src.get("abc"):
            source = {**source, "abc": src["abc"]}
        plan, needs_plan = self._source_plan(pipe, source, request)
        if needs_plan:
            raise ValueError("Source has no saved score; re-render needs the exact ABC of a cot=full/melody song")
        request = plan.request
        codes = [int(c) for c in source["codes"]]
        semantic = SemanticResult(plan, codes, {"reused_source_semantic": True}, False)
        start = time.perf_counter()
        begin, begin_t = None, 1.0
        if args.get("refine"):
            # Refine a finished mix: its latents, pulled back to refine_t on the path from its own noise.
            from . import flow
            begin, info = flow.read_latents(Path(source["dir"]) / "work")
            if int(info["seed"]) != request.seed:
                raise ValueError("Refining needs the source's seed")
            begin_t = float(args.get("refine_t") or 0.25)
        audio, latents, render_timing = self._render(pipe, semantic, request.seed, cancel, begin, begin_t)
        timing = {"abc": plan.timing, "semantic": semantic.timing, **render_timing,
                  "load": dict(pipe.load_timing), "e2e_seconds": time.perf_counter() - start}
        return {"audio": audio, "codes": codes, "abc": plan.abc, "request": request.to_dict(),
                "config": pipe.effective_config(request), "timing": timing, "latents": latents,
                "truncated": {"abc": False, "semantic": False}}

    def continue_song(self, source, a, b, args, cancel):
        return self._run(lambda: self._continue(source, a, b, args, cancel), cancel)

    def _continue(self, source, a, b, args, cancel):
        """yue2.cpp pipeline_continue_codes on lyra: the section codes follow the normal prompt
        prefix (style + lyrics + ABC) and the AR keeps sampling semantic tokens from there."""
        from lyra.ar import generate_tokens  # noqa: F401  (import check)
        from yue2.pipeline import SemanticResult, SymbolicPlan
        from yue2.protocol import CODEC_OFFSET, SongRequest, negative_prefix, resolve_sampling
        shaped = shape_request(args)
        pipe = self._pipeline(args.get("precision") or "bf16")
        self._config(pipe, args.get("steps") or 32, args.get("sampling"))
        request = SongRequest(style=shaped["style"], lyrics=shaped["lyrics"], cot=shaped["cot"],
                              seed=int(args["seed"]), abc=None, cfg_scale=guidance(args),
                              id=args.get("request_id") or "song")
        cancelled = self._cancel_fn(cancel)
        start = time.perf_counter()
        plan, needs_plan = self._source_plan(pipe, source, request, args.get("reuse_score", True))
        if needs_plan:
            self._token_totals = {"plan": pipe.generation_config.abc.max_tokens}
            plan = pipe.plan(request=request, cancelled=cancelled)
        section = [int(c) + CODEC_OFFSET for c in source["codes"][a:b]]
        base = resolve_sampling(None, pipe.generation_config.semantic)
        budget = continuation_budget(len(section), args.get("add_seconds"), prefix_len=len(plan.prefix),
                                     max_tokens=base.max_tokens)
        sampling = dataclasses.replace(base, max_tokens=budget, min_tokens=min(base.min_tokens, budget))
        self._token_totals = {"semantic": budget}
        negative = None
        if request.guidance != 1:
            negative = negative_prefix(request, pipe.tokenizer, plan.abc_ids) + section
        drawn, sem_timing, truncated = pipe._generate(
            plan.prefix + section, sampling, request.seed, "semantic", negative=negative,
            cfg_scale=request.guidance, legacy_off=request.cot == "off", cancelled=cancelled)
        new_codes = [int(t) - CODEC_OFFSET for t in drawn]
        codes = [int(c) for c in source["codes"][a:b]] + new_codes
        sem_timing = {**sem_timing, "section_frames": len(section), "new_frames": len(new_codes),
                      "budget": budget}
        semantic = SemanticResult(plan, codes, sem_timing, truncated)
        audio, latents, render_timing = self._render(pipe, semantic, request.seed, cancel)
        config = pipe.effective_config(request, None, dataclasses.asdict(sampling))
        timing = {"abc": plan.timing, "semantic": sem_timing, **render_timing,
                  "load": dict(pipe.load_timing), "e2e_seconds": time.perf_counter() - start}
        return {"audio": audio, "codes": codes, "abc": plan.abc, "request": request.to_dict(),
                "config": config, "timing": timing, "latents": latents,
                "truncated": {"abc": bool(plan.truncated), "semantic": bool(truncated)},
                "new_frames": len(new_codes)}


def _transcriber_ready(cache: Path) -> bool:
    """Transcription extras importable and both checkpoints cached (no network)."""
    try:
        import importlib
        importlib.invalidate_caches()  # the extras may have been installed while this ran
        import pretty_midi  # noqa: F401
        from ..cover_setup import present
        return present(cache)
    except Exception:
        return False


def _weights(model_dir: Path, vae_dir: Path):
    files = []
    for directory, names in ((model_dir, ("ar-bf16.safetensors", "ar-8bit.safetensors", "ar-4bit.safetensors",
                                          "nar-bf16.safetensors", "qwen.tiktoken", "conversion.json")),
                             (vae_dir, ("model.safetensors", "config.json"))):
        for name in names:
            path = directory / name
            files.append({"name": f"{directory.name}/{name}", "path": str(path), "present": path.is_file(),
                          "bytes": path.stat().st_size if path.is_file() else 0})
    return files
