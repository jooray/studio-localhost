"""Convert an original YuE2-family checkpoint for mlx-Yue on this Mac (desktop setup).

The app downloads the author's own files (sha256 checked) into ROOT/source and ROOT/vae. This
step splits the checkpoint with mlx-Yue's converter into ROOT/<model-name>/ (the score and music
tower in bf16 and 8 bits, the sound tower in bf16), verifies the result and removes the source
weights, which are no longer needed.

usage: python -m studio_engine.mlx_convert --repo R --root DIR --model-name N [--keep-source]

Prints plain lines and a final `@result {json}` like mlx_setup. Runs inside the mlx-Yue venv."""
from __future__ import annotations

import argparse
import json
import shutil
import sys
import time
from pathlib import Path

from .common import mlx_memory_budget
from .mlx_setup import MIN_FREE, SetupError, emit, prune, say, sha256_file


def gpu():
    """mlx-Yue's GPU guard, sized for this Mac (the converter opens more of its own with the
    default budget). Waits while a song that is being made holds the GPU."""
    from lyra.measure import GPUExecution

    budget = mlx_memory_budget()
    GPUExecution.__init__.__defaults__ = ("mlx", budget, *GPUExecution.__init__.__defaults__[2:])
    waiting = False
    while True:
        guard = GPUExecution()
        try:
            return guard.__enter__(), guard
        except RuntimeError as error:
            if "Another Lyra process" not in str(error):
                raise
        if not waiting:
            say("Waiting for the song that is being made")
            waiting = True
        time.sleep(3)


def convert(repo, root, model_name, keep_source=False):
    from .yue2 import checkpoints, x3

    checkpoint = checkpoints.CHECKPOINTS.get(repo)
    if checkpoint is None:
        raise SetupError(f"No conversion for {repo}")
    checkpoints.use(repo)
    from lyra.conversion import prepare, verify_conversion

    source, model, vae, marker = root / "source", root / model_name, root / "vae", root / ".verified.json"
    marker.unlink(missing_ok=True)

    weight, decoder = vae / "model.safetensors", checkpoint["decoder"]
    if not weight.is_file() or weight.stat().st_size != decoder["bytes"] or sha256_file(weight) != decoder["sha256"]:
        weight.unlink(missing_ok=True)
        raise SetupError("The audio decoder is missing or damaged. Run setup again to download it.")
    (vae / "config.json").write_text(json.dumps(x3.CONFIG, indent=2) + "\n")

    # Half-made folders of a stopped conversion (mlx-Yue builds beside the target, then renames).
    for left in (*root.glob(f".{model_name}.fresh.*"), *root.glob(f".{model_name}.incremental.*")):
        shutil.rmtree(left, ignore_errors=True)

    if model.exists():
        say("Checking the converted model (hashes every file)")
        try:
            manifest = verify_conversion(model)
        except (ValueError, OSError) as error:
            shutil.rmtree(model)
            if not (source / "model.safetensors").is_file():
                raise SetupError(f"The converted model was damaged ({error}) and was removed. "
                                 "Run setup again to download it.") from error
            manifest = None
    else:
        manifest = None

    if manifest is None or "8bit" not in manifest["precisions"]:
        weights = source / "model.safetensors"
        if not weights.is_file():
            raise SetupError("The original weights are missing. Run setup again to download them.")
        # A copy split in two towers, and the first of them again in 8 bits (about a third).
        need, free = int(weights.stat().st_size * 1.35), shutil.disk_usage(root).free
        if free - need < MIN_FREE:
            raise SetupError(f"Not enough disk space to convert: {need / 1e9:.1f} GB needed, {free / 1e9:.1f} GB free")
        prune(source, set(checkpoint["files"]))
        say("Converting for MLX (checks the original weights, then splits and quantizes them)")
        _, guard = gpu()
        try:
            prepare(source, model, precision="8bit")
        finally:
            guard.__exit__(None, None, None)
        say("Checking the converted model (hashes every file)")
        manifest = verify_conversion(model)

    marker.write_text(json.dumps({"repo": repo, "revision": checkpoint["revision"], "model_dir": str(model),
                                  "vae_dir": str(vae), "precisions": sorted(manifest["precisions"]),
                                  "verified_at": time.strftime("%Y-%m-%dT%H:%M:%S%z")}, indent=2) + "\n")
    if not keep_source:
        shutil.rmtree(source, ignore_errors=True)
    for lock in root.glob(f".{model_name}.conversion.lock"):
        lock.unlink(missing_ok=True)
    return {"ok": True, "model_dir": str(model), "vae_dir": str(vae)}


def main(argv=None):
    ap = argparse.ArgumentParser(prog="studio_engine.mlx_convert")
    ap.add_argument("--repo", required=True)
    ap.add_argument("--root", type=Path, required=True)
    ap.add_argument("--model-name", required=True)
    ap.add_argument("--keep-source", action="store_true")
    args = ap.parse_args(argv)
    try:
        result = convert(args.repo, args.root.expanduser(), args.model_name, args.keep_source)
        say("Model files verified.")
        emit("result", result)
        return 0
    except (SetupError, ValueError, OSError, RuntimeError) as error:
        say(f"ERROR: {error}")
        emit("result", {"ok": False, "error": str(error)})
        return 1


if __name__ == "__main__":
    sys.exit(main())
