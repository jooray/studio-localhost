#!/usr/bin/env bash
# Rebuild the phone files of ACE Music V1 Flash (the "phone" variant in assets/models/registry.json)
# from the original weights:
#
#   ACE-Music-V1-Flash-LM-Q4_K_M.gguf     lm/ -> llama.cpp GGUF -> looped model -> Q4_K_M
#   ACE-Music-V1-Flash-DiT-Q8_0.gguf      dit/ -> GGUF (F16) -> 2-D matrices in Q8_0 (quantize_dit.py)
#   ACE-Music-V1-Flash-Decoder-F16.gguf   decoder/ -> GGUF, F16
#
# usage: convert-acemusic-gguf.sh <weights dir: lm/ dit/ decoder/> <acemusic checkout> <out dir>
# The acemusic checkout must have src/cpp built for the host (llama-quantize in build-*/bin) with its
# llama.patch, as in its README. A Python venv with torch, safetensors, numpy, transformers and
# gguf (from that llama.cpp's gguf-py) is made in <out dir>/.venv with uv.
set -euo pipefail
W=$(cd "$1" && pwd); A=$(cd "$2" && pwd); mkdir -p "$3"; O=$(cd "$3" && pwd)
HERE=$(cd "$(dirname "$0")" && pwd)
LLAMA=$(find "$A/src/cpp" -maxdepth 3 -type d -name llama.cpp | head -1)
QUANT=$(find "$A/src/cpp" -path '*bin/llama-quantize' -type f | head -1)
[ -n "$LLAMA" ] && [ -x "$QUANT" ] || { echo "build acemusic's src/cpp first (llama.cpp, llama-quantize)" >&2; exit 1; }
if [ ! -x "$O/.venv/bin/python" ]; then
  uv venv -q -p 3.12 "$O/.venv"
  uv pip install -q -p "$O/.venv/bin/python" torch safetensors numpy transformers sentencepiece "$LLAMA/gguf-py"
fi
PY="$O/.venv/bin/python"; T="$O/tmp"; mkdir -p "$T"
"$PY" "$LLAMA/convert_hf_to_gguf.py" "$W/lm" --outtype f16 --outfile "$T/lm-24.gguf"
"$PY" "$A/src/cpp/convert/convert_lm.py" --gguf "$T/lm-24.gguf" --lm "$W/lm" --out "$T/lm.gguf"
"$QUANT" "$T/lm.gguf" "$O/ACE-Music-V1-Flash-LM-Q4_K_M.gguf" Q4_K_M
"$PY" "$A/src/cpp/convert/convert_dit.py" --dit "$W/dit" --out "$T/dit.gguf"
"$PY" "$HERE/quantize_dit.py" "$T/dit.gguf" "$O/ACE-Music-V1-Flash-DiT-Q8_0.gguf"
"$PY" "$A/src/cpp/convert/convert_audio_decoder.py" --decoder "$W/decoder" --f16 --out "$O/ACE-Music-V1-Flash-Decoder-F16.gguf"
rm -rf "$T"
cd "$O" && shasum -a 256 ACE-Music-V1-Flash-*.gguf
