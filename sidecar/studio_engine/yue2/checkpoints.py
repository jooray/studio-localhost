"""Checkpoints other than m-a-p's YuE2-3B on mlx-Yue.

lyra (mlx-Yue) accepts exactly one generator: its converter and loaders pin the source files,
the config and the layer count of m-a-p/YuE2-3B. The network code itself builds as many layers
as the config says, so a deeper YuE2 runs unchanged once the pins name it. `use()` swaps the pins
(module globals of lyra, nothing on disk) to the checkpoint a converted folder declares, and back
to m-a-p's for the stock folder. Every check stays on: sizes and hashes of each source file, the
config, every tensor's name, shape and type."""
from __future__ import annotations

import json
from pathlib import Path

FTW_V2 = {
    "repo": "goldhub/YuE2-RS-FTW-4.6B_v2",
    "revision": "622cbab199a8098dfbb45c912c249de541dfd424",
    "config": {"num_hidden_layers": 38},
    "files": {
        "config.json": (958, "8661be8f01a6b4a62de1cf14e6c29d322d1e58f916487041a74446d41955b716"),
        "qwen.tiktoken": (2561218, "b2b1b8dfb5cc5f024bafc373121c6aba3f66f9a5a0269e243470a1de16a33186"),
        "weights_manifest.json": (178, "5e16f5968d331752028adadbab23799a4c43e7adf1d8868c66802f543a5bb428"),
        "model.safetensors": (9274907648, "931726c912d105c115645e6428e49fd53b5c878eff212796212dd2e9ecceadca"),
        "LICENSE": (20850, "e66c269d4819aaab34b49ef5220c4ddab6756f21bb5180761a4eb8561f2b7bbd"),
        "base/LICENSE": (20309, "060985741d20e70613b4c189c7de106cabd3fb2109fbbfb6d705c9d619417dd0"),
        "base/THIRD_PARTY_NOTICES.md": (793, "14d3fd9f6fee86b4260b69b0979735b99ffec8c6b4db254567047a4215cd9af3"),
        "base/licenses/SnakeBeta-NVIDIA-MIT.txt": (1076, "da9858d516047d82096d01c112a61bd67f26d289039464d668a1d45f91738ecc"),
        "base/licenses/stable-audio-tools-MIT.txt": (1069, "a1fac33b7bcd791b74fb33aeb439f825e7277e239fc119fb7d2ab6f084a0c101"),
    },
    # Its decoder: YuE2-VAE-RS x3 v2 (goldhub/YuE2-VAE-RS-x3), see x3.py.
    "decoder": {"bytes": 803071224, "sha256": "114da484c564a265a694f019d0715cde2f87da88815a054f72ce77c5250f1a0c"},
}

CHECKPOINTS = {c["repo"]: c for c in (FTW_V2,)}

_stock = None


def declared_repo(model_dir) -> str | None:
    """The source repository a converted folder names in its conversion.json."""
    try:
        return json.loads((Path(model_dir) / "conversion.json").read_text())["source"]["repository"]
    except (OSError, ValueError, KeyError, TypeError):
        return None


def use(repo: str | None) -> None:
    """Point lyra's pins at [repo] (None or an unknown one: m-a-p's, as shipped)."""
    global _stock
    import lyra.ar as ar
    import lyra.conversion as conv
    import lyra.vae as vae

    from . import x3

    if _stock is None:
        _stock = {"names": {n: getattr(conv, n) for n in (
            "MODEL_REPO", "MODEL_REVISION", "_GENERATOR_SOURCE_FILES", "_EXPECTED_CONFIG", "_COPY_FILES",
            "_BASE_OUTPUT_FILES")}, "validate": ar._validate_protocol_config, "load_decoder": vae.load_decoder}
        stock_decoder = vae.load_decoder
        # The decoder goes by what its folder holds, whichever model is loaded.
        vae.load_decoder = lambda directory: x3.load(directory) if x3.is_x3(directory) else stock_decoder(directory)

    stock, checkpoint = _stock["names"], CHECKPOINTS.get(repo)
    if checkpoint is None:
        for name, value in stock.items():
            setattr(conv, name, value)
        ar._validate_protocol_config = _stock["validate"]
        return

    files = {name: {"bytes": size, "sha256": sha} for name, (size, sha) in checkpoint["files"].items()}
    copied = tuple(n for n in files if n not in ("model.safetensors", "weights_manifest.json"))
    conv.MODEL_REPO, conv.MODEL_REVISION = checkpoint["repo"], checkpoint["revision"]
    conv._GENERATOR_SOURCE_FILES = files
    conv._EXPECTED_CONFIG = {**stock["_EXPECTED_CONFIG"], **checkpoint["config"]}
    conv._COPY_FILES = copied
    conv._BASE_OUTPUT_FILES = frozenset((*copied, "ar-bf16.safetensors", "nar-bf16.safetensors"))
    layers, validate = checkpoint["config"]["num_hidden_layers"], _stock["validate"]

    def validate_grown(config):
        if config.get("num_hidden_layers") != layers:
            raise ValueError(f"Incompatible YuE2 config: num_hidden_layers={config.get('num_hidden_layers')!r}, "
                             f"expected {layers}")
        validate({**config, "num_hidden_layers": stock["_EXPECTED_CONFIG"]["num_hidden_layers"]})

    ar._validate_protocol_config = validate_grown
