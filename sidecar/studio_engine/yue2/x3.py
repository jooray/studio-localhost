"""YuE2-VAE-RS x3 on MLX: Ruach Studio's grown decoder for YuE2's latents.

It is lyra's OobleckDecoder (m-a-p's Standard) with three more residual units at the latent rate
and three more in each upsampling block (dilations 1, 3, 9 again). The latents are the same, so
it replaces the decoder and nothing else. It sees further than Standard: a tile needs 60 latent
frames of context on each side (Standard: 12) to equal the whole decode.

Layout of the weights: goldhub/YuE2-VAE-RS-x3, docs/VAE-RS-x3-integration.md, section 2."""
from __future__ import annotations

import json
import re
from pathlib import Path

PRE_UNITS = 3
EXTRA_UNITS = 3
DILATIONS = (1, 3, 9)
HALO_FRAMES = 60

# vae/config.json of a decoder folder that holds x3 weights (written by mlx_convert).
CONFIG = {
    "model_type": "yue2_vae_rs_x3",
    "decoder_config": {
        "c_mults": [1, 2, 4, 8, 16, 32], "channels": 64, "final_tanh": False, "latent_dim": 64,
        "out_channels": 2, "snake_type": "vanilla", "strides": [2, 2, 4, 4, 5, 6],
        "use_filter": False, "use_snake": True,
        "pre_units": PRE_UNITS, "extra_units": EXTRA_UNITS,
    },
    "sample_rate": 48000,
    "decode_halo_frames": HALO_FRAMES,
}

_UNIT = {"snake1": "layers.0", "conv1": "layers.1", "snake2": "layers.2", "conv2": "layers.3"}


def is_x3(directory) -> bool:
    try:
        return json.loads((Path(directory) / "config.json").read_text()).get("model_type") == CONFIG["model_type"]
    except (OSError, ValueError):
        return False


def target_name(name: str) -> str:
    """A tensor's module path in `decoder_class()` (without the weight-norm suffix)."""
    if m := re.fullmatch(r"pre\.(\d+)\.(\w+)", name):
        return f"pre.{m[1]}.{_UNIT[m[2]]}"
    if m := re.fullmatch(r"blocks\.(\d+)\.units\.(\d+)\.(\w+)", name):
        return f"layers.{int(m[1]) + 1}.layers.{int(m[2]) + 2}.{_UNIT[m[3]]}"
    if m := re.fullmatch(r"blocks\.(\d+)\.(snake1|conv_t1)", name):
        return f"layers.{int(m[1]) + 1}.layers.{0 if m[2] == 'snake1' else 1}"
    return {"conv1": "layers.0", "snake1": "layers.7", "conv2": "layers.8"}[name]


def decoder_class():
    import mlx.core as mx
    from lyra.vae import OobleckDecoder, ResidualUnit

    class X3Decoder(OobleckDecoder):
        def __init__(self, config):
            super().__init__(config)
            width = config["channels"] * config["c_mults"][-1]
            self.pre = [ResidualUnit(width, DILATIONS[i % 3], True) for i in range(config["pre_units"])]
            widths = [config["channels"] * m for m in (1, *config["c_mults"])]
            count = len(config["c_mults"])
            for block in range(count):
                out = widths[count - 1 - block]
                self.layers[block + 1].layers += [
                    ResidualUnit(out, DILATIONS[i % 3], True) for i in range(config["extra_units"])]

        def __call__(self, x):
            x = self.layers[0](x)
            for unit in self.pre:
                x = unit(x)
            for layer in self.layers[1:]:
                x = layer(x)
            return x

        def decode(self, latents, *, halo_frames=HALO_FRAMES, **kw):
            try:
                return super().decode(latents, halo_frames=max(halo_frames, HALO_FRAMES), **kw)
            finally:
                mx.clear_cache()

    return X3Decoder


def load(directory):
    import mlx.core as mx
    import numpy as np
    from safetensors import safe_open

    directory = Path(directory)
    config = json.loads((directory / "config.json").read_text())
    model = decoder_class()(config["decoder_config"])
    weights = {}
    with safe_open(directory / "model.safetensors", framework="numpy") as reader:
        for key in reader.keys():
            if key.endswith(".parametrizations.weight.original0"):
                continue
            value = reader.get_tensor(key)
            if value.dtype != np.float32:
                raise ValueError(f"The x3 decoder is float32 only; {key} is {value.dtype}")
            if key.endswith(".parametrizations.weight.original1"):
                name = key.removesuffix(".parametrizations.weight.original1")
                gain = reader.get_tensor(key[:-1] + "0")
                norm = np.sqrt(np.sum(value * value, axis=(1, 2), keepdims=True))
                value = value * (gain / norm)
                # Torch keeps channels first; a transposed convolution also swaps in and out.
                value = value.transpose(1, 2, 0) if name.endswith("conv_t1") else value.transpose(0, 2, 1)
                weights[target_name(name) + ".weight"] = mx.array(value)
            else:
                name, leaf = key.rsplit(".", 1)
                weights[f"{target_name(name)}.{leaf}"] = mx.array(value)
    model.load_weights(list(weights.items()), strict=True)
    mx.eval(model.parameters())
    return model
