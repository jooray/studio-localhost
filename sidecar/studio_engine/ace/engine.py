"""ACE Music V1 Flash through its own Python package (`acemusic`), without modifying it.

Must run inside the ACE environment (`acemusic` importable; on Apple Silicon with its `mlx`
extra). acemusic's Pipeline keeps two resident model processes (the language model, and the DiT
with the audio decoder) and streams: the DiT renders 30.72 s windows while the language model
is still writing music tokens. One Pipeline stays loaded between jobs and is rebuilt only when
the language model's precision changes.

Each song keeps acemusic's own session in `work/ace/` (options, token cursor, latents, the
append-only PCM and events), so a stopped song resumes from its cursor, and a later re-render or
"redo from here" (acemusic's retake) starts from it. The shared song layout is written as for
every other model: audio.flac, tokens.csv (the music tokens), score.abc when the model wrote or
was given a score, work/request.json (which also keeps the DiT condition, so a song made on
another device can be re-rendered here).
"""
from __future__ import annotations

import argparse
import json
import os
import sys
import threading
import time
from copy import deepcopy
from pathlib import Path

import numpy as np

from ..backend_base import Backend
from ..common import Cancelled

FRAME_RATE = 25
SAMPLE_RATE = 48000
MAX_SECONDS = 600
SESSION = "ace"
# An extension of a song the model ended itself starts this far before the end (4 s).
BACK_OFF_FRAMES = 100
# Quality presets map to DiT steps of the AB3 sampler: 15 steps (16 model evaluations) is the
# evaluated recipe; fewer render faster from the same music tokens.
DEFAULT_STEPS = 15
BITS = {"4bit": 4, "8bit": 8, "bf16": 16}


def _session_class():
    """acemusic's Session with our progress hooks and a fixed folder name (work/ace)."""
    from acemusic.session import Session

    class StudioSession(Session):
        backend = None

        def emit(self, event, **fields):
            super().emit(event, **fields)
            if self.backend is not None:
                try:
                    self.backend._on_event(self, event, fields)
                except Exception as error:  # progress must never break a song
                    print(f"[ace] progress hook: {error}", file=sys.stderr)

        def new_branch(self, root, options):
            branch = StudioSession(root, options, SESSION)
            branch.backend = self.backend
            return branch

    return StudioSession


class AceBackend(Backend):
    name = "ace"
    families = ("ace",)
    frame_rate = FRAME_RATE
    sample_rate = SAMPLE_RATE
    # An extend (retake) returns the whole song: acemusic keeps the audio before the cut itself.
    full_timeline = True

    def __init__(self, config, emit):
        super().__init__(config, emit)
        self.models_dir = Path(config.get("models_dir") or ".").expanduser()
        self.audio_backend = config.get("audio_backend") or "mlx"
        self.lm_backend = config.get("lm_backend") or "mlx"
        self.logs_dir = Path(config.get("logs_dir") or (self.models_dir / "logs")).expanduser()
        self._pipe = None
        self._bits = None
        self._live = None  # per-job progress state

    # ------------------------------------------------------------------ status

    def info(self):
        info = {"backend": self.name, "python": sys.executable, "models_dir": str(self.models_dir),
                "resident": self._pipe is not None, "bits": self._bits}
        try:
            import acemusic  # noqa: F401
            from importlib.metadata import version
            names = ["acemusic", "transformers"] + (["mlx", "mlx-lm"] if self.audio_backend == "mlx" else [])
            info["versions"] = {n: version(n) for n in names}
            info["venv_ok"] = True
        except Exception as error:  # pragma: no cover - depends on the environment
            info["venv_ok"] = False
            info["venv_error"] = f"{type(error).__name__}: {error}"
        info["weights"] = {d: (self.models_dir / d).is_dir() for d in ("lm", "drafter", "dit", "decoder")}
        info["capabilities"] = self.capabilities()
        return info

    def doctor(self):
        return self.info()

    def capabilities(self):
        return {"extend": True, "rerender": True, "tokenize_audio": False, "preview": True, "refine": True,
                "retake": True, "cover": False,
                "tokenize_reason": "ACE Music cannot continue an outside recording.",
                "cover_reason": "Covers with ACE Music are not supported in this version."}

    # ------------------------------------------------------------------ pipeline

    def _pipeline(self, bits):
        if self._pipe is not None and self._bits == bits:
            try:
                self._pipe.restart_exited()
                return self._pipe
            except Exception:
                self.unload()
        self.unload()
        from acemusic.backend import add_model_arguments, worker_commands
        from acemusic.pipeline import Pipeline

        parser = argparse.ArgumentParser()
        add_model_arguments(parser)
        argv = ["--models", str(self.models_dir), "--backend", self.audio_backend,
                "--lm-backend", self.lm_backend, "--bits", str(bits)]
        args = parser.parse_args(argv)
        self.progress("load", "Loading ACE Music")
        self.logs_dir.mkdir(parents=True, exist_ok=True)
        self._pipe = Pipeline(worker_commands(args), self.logs_dir, quiet=True)
        self._bits = bits
        return self._pipe

    def unload(self):
        if self._pipe is not None:
            try:
                self._pipe.close()
            except Exception:
                pass
        self._pipe = None
        self._bits = None

    # ------------------------------------------------------------------ progress

    def _on_event(self, session, event, fields):
        live = self._live
        if live is None:
            return
        state = session.state or {}
        if event == "metadata":
            cond = fields.get("condition") or {}
            if cond.get("duration_seconds"):
                live["frames"] = int(float(cond["duration_seconds"]) * FRAME_RATE)
        elif event == "lm_progress":
            stage = fields.get("stage")
            if stage == "plan":
                self.progress("plan", "Planning")
            elif stage == "abc":
                self.progress("plan", "Writing the score", fields.get("tokens"), None, "tokens")
            elif stage == "music":
                live["music"] = True
                done = len(state.get("music_tokens") or ())
                self.progress("semantic", "Recording", done, live["frames"], "tokens")
        elif event == "stage_end" and fields.get("stage") == "music":
            live["lm_done"] = True
            live["frames"] = len(state.get("music_tokens") or ()) or live["frames"]
        elif event == "dit":
            live["rendered"] = int(fields.get("end") or 0)
            if live.get("lm_done") or not live.get("music"):
                self.progress("nar", "Mixing", live["rendered"], live["frames"], "frames")
        elif event == "audio" and not fields.get("retained"):
            self._write_preview(session)

    def _write_preview(self, session):
        """The committed audio so far, to listen while the rest is still being made."""
        live = self._live
        if live is None or self.work_dir is None:
            return
        now = time.monotonic()
        if now - live.get("preview_at", 0) < 5:
            return
        live["preview_at"] = now
        try:
            import soundfile as sf
            from acemusic.audio_output import committed_pcm, processed_range, track_gain
            audio = np.asarray(committed_pcm(session.pcm))
            if len(audio) < SAMPLE_RATE:
                return
            out = processed_range(audio, 0, len(audio), track_gain(audio))
            work = Path(self.work_dir)
            tmp = work / "preview.tmp.flac"
            sf.write(tmp, np.clip(out, -1, 1), SAMPLE_RATE, subtype="PCM_16", format="FLAC")
            tmp.replace(work / "preview.flac")
        except Exception as error:
            print(f"[ace] preview: {error}", file=sys.stderr)

    # ------------------------------------------------------------------ helpers

    @staticmethod
    def _bits_for(args):
        return BITS.get(str(args.get("precision") or "4bit"), 4)

    @staticmethod
    def _duration(args):
        """A length cap below the model's maximum is the requested length; otherwise the model
        plans the length itself (at least 30 s)."""
        value = args.get("max_seconds")
        if value is None:
            return None
        seconds = float(value)
        return None if seconds >= MAX_SECONDS else max(5.0, seconds)

    def _options(self, args, base=None):
        """acemusic's options for a new song, or (with `base`, a source song's options) for a new
        render of it: the song's own words and plan inputs, this job's seed and steps."""
        from acemusic.options import validate_options
        if base is None:
            abc = args.get("abc") if isinstance(args.get("abc"), str) and args["abc"].strip() else None
            values = dict(
                caption=(args.get("style") or "").strip() or "Song",
                lyrics="" if args.get("instrumental") else (args.get("lyrics") or ""),
                duration=self._duration(args),
                abc=bool(abc) or args.get("mode") == "score",
                score=abc,
                # Given values the plan takes instead of choosing them (empty: the model decides).
                bpm=args.get("bpm") or None,
                keyscale=(args.get("keyscale") or "").strip() or None,
                timesignature=(args.get("timesignature") or "").strip() or None,
            )
        else:
            keep = ("caption", "lyrics", "duration", "max_duration", "abc", "bpm", "keyscale", "timesignature",
                    "sampling", "redo", "cfg_scale")
            values = {k: base[k] for k in keep if base.get(k) is not None}
            values.setdefault("caption", "Song")
        values.update(seed=args.get("seed"), steps=int(args.get("steps") or DEFAULT_STEPS), sampler="ab3",
                      music=True, fixed_window=True, streaming=True)
        return validate_options(values)

    def _watch(self, session, cancel):
        """Forward the job's cancel event to the session (pause at the next safe point)."""
        stop = threading.Event()

        def run():
            while not stop.is_set():
                if cancel.wait(0.2):
                    session.request_cancel()
                    return

        threading.Thread(target=run, daemon=True).start()
        return stop

    def _run(self, session, cancel, bits, frames):
        pipe = self._pipeline(bits)
        self._live = {"frames": frames, "rendered": 0}
        session.backend = self
        stop = self._watch(session, cancel)
        started = time.monotonic()
        try:
            pipe.run(session)
        finally:
            stop.set()
            live, self._live = self._live, None
        if session.status == "paused" or cancel.is_set():
            raise Cancelled()
        if session.status != "complete":
            message = next((e.get("message") for e in reversed(session.events) if e.get("event") == "error"), "")
            raise RuntimeError(message or f"generation {session.status}")
        return time.monotonic() - started, live

    def _result(self, session, args, seconds, extra_request=None):
        from acemusic.audio_output import committed_pcm, processed_range, track_gain
        raw = np.asarray(committed_pcm(session.pcm), dtype=np.float32)
        if not len(raw):
            raise ValueError("ACE Music produced no audio")
        gain = track_gain(raw)
        audio = processed_range(raw, 0, len(raw), gain)
        state = session.state or {}
        tokens = list(state.get("music_tokens") or [])
        stage_ends = [e for e in session.events if e.get("event") == "stage_end"]
        music_end = next((e for e in reversed(stage_ends) if e.get("stage") == "music"), {})
        timing = {
            "seconds": round(seconds, 2),
            "semantic": {"output_tokens": music_end.get("tokens"), "seconds": music_end.get("seconds"),
                         "output_tps": (music_end.get("tokens") / music_end["seconds"])
                         if music_end.get("seconds") and music_end.get("tokens") else None},
            "nar_seconds": round(sum(float(e.get("seconds") or 0) for e in session.events
                                     if e.get("event") == "dit"), 2),
            "vae_seconds": round(sum(float(e.get("seconds") or 0) for e in session.events
                                     if e.get("event") == "decoder"), 2),
            "gain": gain,
        }
        meta = state.get("metadata") or {}
        request = {
            "model": "ace-music-v1-flash",
            "style": session.options.get("caption"),
            "lyrics": session.options.get("lyrics"),
            "seed": session.options.get("seed"),
            "steps": session.options.get("steps"),
            "duration": session.options.get("duration"),
            "abc": session.options.get("abc"),
            "plan": state.get("plan"),
            "metadata": meta,
            "condition": state.get("condition"),
            "bits": self._bits,
            **(extra_request or {}),
        }
        abc = state.get("abc")
        return {
            "audio": audio,
            "codes": np.asarray(tokens, dtype=np.int64),
            "abc": abc if abc and abc.strip() else None,
            "request": request,
            "config": {"backend": self.name, "audio_backend": self.audio_backend, "lm_backend": self.lm_backend,
                       "bits": self._bits, "steps": session.options.get("steps"), "sampler": "ab3",
                       "loop_depth": int(os.environ.get("ACEMUSIC_LOOP_DEPTH", "2"))},
            "timing": timing,
            "truncated": {"semantic": music_end.get("reason") == "length" and session.options.get("duration") is None},
            "plan_metadata": meta,
        }

    def _work(self, out_dir):
        work = Path(out_dir) / "work"
        work.mkdir(parents=True, exist_ok=True)
        return work

    # ------------------------------------------------------------------ jobs

    def generate(self, args, out_dir, cancel):
        Session = _session_class()
        work = self._work(out_dir)
        self.work_dir = work
        bits = self._bits_for(args)
        if args.get("resume") and (work / SESSION / "state.npz").is_file():
            session = Session.restore(work, SESSION)
        else:
            if (work / SESSION).exists():
                import shutil
                shutil.rmtree(work / SESSION)
            session = Session(work, self._options(args), SESSION)
        frames = int((session.options.get("duration") or 180) * FRAME_RATE)
        seconds, _ = self._run(session, cancel, bits, frames)
        return self._result(session, args, seconds)

    def _source_session(self, source_dir):
        """The session of a finished song: acemusic's own, or rebuilt from the shared layout."""
        Session = _session_class()
        source_dir = Path(source_dir)
        if (source_dir / "work" / SESSION / "state.npz").is_file():
            return Session.restore(source_dir / "work", SESSION)
        return None

    def _rebuilt_state(self, source):
        request = source.get("request") or {}
        condition = request.get("condition")
        if not condition:
            raise FileNotFoundError("This song has no ACE Music condition to render from")
        return {"stage": "music", "prefix": [], "ids": [], "music_tokens": [int(c) for c in source["codes"]],
                "condition": condition, "metadata": request.get("metadata") or {},
                "plan": request.get("plan") or "", "lm_complete": True}

    def rerender(self, source, args, out_dir, cancel):
        """The same music tokens through the DiT again: another seed or more steps (refine)."""
        Session = _session_class()
        work = self._work(out_dir)
        self.work_dir = work
        bits = self._bits_for(args)
        if args.get("resume") and (work / SESSION / "state.npz").is_file():
            session = Session.restore(work, SESSION)
        else:
            src = self._source_session(source["dir"])
            base = dict(src.options) if src is not None else {
                "caption": source["request"].get("style") or "Song",
                "lyrics": source["request"].get("lyrics") or "",
                "duration": (source["request"].get("condition") or {}).get("duration_seconds"),
            }
            state = deepcopy(src.state) if src is not None else self._rebuilt_state(source)
            state["lm_complete"] = True
            if (work / SESSION).exists():
                import shutil
                shutil.rmtree(work / SESSION)
            session = Session(work, self._options(args, base), SESSION)
            session.state = state
            session.save()
        frames = len((session.state or {}).get("music_tokens") or ())
        seconds, _ = self._run(session, cancel, bits, frames)
        return self._result(session, args, seconds, {"rerender_of": str(source["dir"])})

    def _tokenizer(self):
        """The language model's own tokenizer (the prompt of an extension is written anew)."""
        if getattr(self, "_tok", None) is None:
            from transformers import AutoTokenizer
            self._tok = AutoTokenizer.from_pretrained(str(self.models_dir / "lm"), local_files_only=True)
        return self._tok

    def _encode(self, text):
        return self._tokenizer().encode(text, add_special_tokens=False)

    @staticmethod
    def _chat(options, abc):
        from acemusic.lm import contract
        user = contract.prepare_user_prompt(options["caption"], options["lyrics"])
        return contract.build_chat_prompt(user + f"\n\n# Reference\nnone\nuse_abc: {str(bool(abc)).lower()}")

    @staticmethod
    def _next_section(lyrics, before):
        """The section the extension starts with: the first tag in the words that the song had not
        yet reached (its lyrics before the extension are `before["lyrics"]`), or none."""
        import re
        old = (before.get("lyrics") or "").strip()
        added = lyrics[len(old):] if old and lyrics.startswith(old) else ""
        m = re.search(r"\[([A-Za-z][A-Za-z \-]*)", added)
        return (m.group(1).strip().lower() + "\n") if m else ""

    def _lengthen(self, branch, total, args, work, bits, cancel):
        """Turn a retake at the song's end into an extension: the plan gets the longer length (and
        the words their new verses), the model's score is written on from where it ended, and the
        language model then goes on from the song's last music token."""
        import shutil
        from acemusic.lm import contract
        from acemusic.options import validate_options
        Session = _session_class()
        o = dict(branch.options)
        if not args.get("instrumental") and isinstance(args.get("lyrics"), str) and args["lyrics"].strip():
            o["lyrics"] = args["lyrics"]
        old_words = (branch.options.get("lyrics") or "").strip()
        if old_words and o["lyrics"].strip() == old_words and old_words != "[Instrumental]":
            # Words the song has already sung would make the model end it again: with no new
            # verses the new part is an instrumental section (measured: +1 s of 15 without it).
            o["lyrics"] = old_words + "\n\n[Instrumental]\n"
        o["duration"] = total
        if o.get("max_duration") is not None and o["max_duration"] < total:
            o["max_duration"] = None
        branch.options = validate_options(o)
        o = branch.options
        st = branch.state
        plan = contract.replace_cot_duration(st["plan"], total, units_per_second=1)
        meta = contract.parse_cot_metadata(plan)
        score = st.get("abc")
        chat = self._chat(o, score)
        before = dict(st.get("condition") or {})
        condition = dict(before)
        condition.update(duration_seconds=total, lyrics=o["lyrics"])
        if score:
            # The score first: written on from its last bar under the longer plan (score only).
            tok = self._tokenizer()
            written = tok.decode(st.get("abc_tokens") or self._encode(score + "</abc>"), skip_special_tokens=False)
            written = written.split("</abc>", 1)[0]
            # A finished score would only be closed again: open the next section for the model,
            # named after the first new tag of the words ("[Chorus]" -> "% chorus").
            if not written.endswith("\n"):
                written += "\n"
            written += "% " + self._next_section(o["lyrics"], before)
            if (work / "ace-score").exists():
                shutil.rmtree(work / "ace-score")
            scoring = Session(work, validate_options({**o, "music": False}), "ace-score")
            scoring.state = {"stage": "abc", "prefix": self._encode(chat + plan + "\n<abc>\n"),
                             "ids": self._encode(written), "music_tokens": [], "plan": plan, "metadata": meta,
                             "condition": condition}
            scoring.save()
            self.progress("plan", "Writing the score on")
            self._run(scoring, cancel, bits, 0)
            score = scoring.state.get("abc") or score
            st["abc"] = score
            st["abc_prompt_ids"] = scoring.state.get("abc_prompt_ids")
            st["abc_tokens"] = scoring.state.get("abc_tokens")
        suffix = ("\n<abc>\n" + score + "</abc>\n\n") if score else "\n\n"
        st.update(stage="music", prefix=self._encode(chat + plan + suffix), plan=plan, metadata=meta,
                  condition=condition)
        st.pop("lm_complete", None)
        branch.emit("plan", text=plan)
        branch.emit("metadata", metadata=meta, condition=condition)
        branch.save()

    def continue_song(self, source, a, b, args, cancel):
        """Redo (acemusic's retake): keep the song up to frame `a` and write the rest again.
        Extend: keep the whole song and go on for `add_seconds` more, under a longer plan."""
        work = Path(self.work_dir)  # the server sets it to the new song's work/ folder
        work.mkdir(parents=True, exist_ok=True)
        bits = self._bits_for(args)
        src = self._source_session(source["dir"])
        if src is None:
            raise FileNotFoundError("This needs the song's ACE Music session (work/ace)")
        for name in (SESSION, "ace-score"):
            if (work / name).exists():
                import shutil
                shutil.rmtree(work / name)
        src.backend = None
        seed = int(args.get("seed") or src.options.get("seed") or 0)
        frames_before = len((src.state or {}).get("music_tokens") or ())
        extend = not args.get("redo")
        if extend:
            # Go on from the end of the picked section (the song's end by default). A song the
            # model ended itself would only be ended again there: go back to 4 s before its end,
            # and play those seconds again on the way into the new part.
            a = min(frames_before, b if args.get("section_end") is not None else frames_before)
            ends = [e for e in src.events if e.get("event") == "stage_end" and e.get("stage") == "music"]
            if ends and ends[-1].get("reason") == "stop" and a > frames_before - BACK_OFF_FRAMES:
                a = max(0, frames_before - BACK_OFF_FRAMES)
            add = float(args.get("add_seconds") or 30)
            total = min(MAX_SECONDS, round(a / FRAME_RATE + add, 2))
            if total <= a / FRAME_RATE + 1:
                raise ValueError("This song is already as long as ACE Music songs can be (10 minutes)")
        branch = src.fork(work, seed, a / FRAME_RATE)
        branch.backend = self
        if args.get("steps"):
            branch.options["steps"] = int(args["steps"])
        if extend:
            self._lengthen(branch, total, args, work, bits, cancel)
        frames = int(((branch.state or {}).get("condition") or {}).get("duration_seconds", 180) * FRAME_RATE)
        seconds, _ = self._run(branch, cancel, bits, frames)
        result = self._result(branch, args, seconds, {("extend_of" if extend else "retake_of"): str(source["dir"]),
                                                     "cut_seconds": a / FRAME_RATE})
        result["cut_frame"] = a // 2 * 2  # acemusic cuts at an even frame
        result["new_frames"] = max(0, len(result["codes"]) - result["cut_frame"])
        if extend and result["new_frames"] < FRAME_RATE:
            raise RuntimeError("ACE Music ended the song where the extension should start. "
                               "Pick an earlier point to continue from.")
        return result
