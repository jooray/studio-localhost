# Part of android/tools/convert-acemusic-gguf.sh (Localhost Recording Studio, MIT).
"""Write a copy of the ACE DiT GGUF with its linear-layer matrices in Q8_0.

Kept as they are: every tensor read raw on the CPU (prompt.embed, lyric.embed, silence), the
row-lookup tables (mask/time/music embeddings), the time MLP, and every non-F16 or non-2D tensor.
"""
import argparse
import sys

import numpy as np
from gguf import GGUFReader, GGUFWriter, GGMLQuantizationType, GGUFValueType
from gguf.quants import quantize

KEEP = ("prompt.embed", "lyric.embed", "silence", "mask_embed", "time_embed", "ace_music_token_embed", "t_embed.")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("src")
    ap.add_argument("dst")
    ap.add_argument("--type", default="Q8_0", choices=["Q8_0"])
    a = ap.parse_args()
    r = GGUFReader(a.src)
    arch = r.fields["general.architecture"]
    arch_name = bytes(arch.parts[arch.data[0]]).decode()
    w = GGUFWriter(a.dst, arch_name)
    for name, field in r.fields.items():
        if name.startswith("GGUF.") or name == "general.architecture":
            continue
        vt = field.types[0]
        if vt == GGUFValueType.STRING:
            w.add_string(name, bytes(field.parts[field.data[0]]).decode())
        elif vt == GGUFValueType.ARRAY:
            sub = field.types[1]
            if sub == GGUFValueType.STRING:
                vals = [bytes(field.parts[i]).decode() for i in field.data]
            else:
                vals = [field.parts[i].tolist()[0] for i in field.data]
            w.add_array(name, vals)
        else:
            w.add_key_value(name, field.parts[field.data[0]].tolist()[0], vt)
    kept = quantized = 0
    for t in r.tensors:
        data = t.data
        shape = [int(x) for x in reversed(t.shape.tolist())]  # numpy order (rows, cols)
        if (t.tensor_type == GGMLQuantizationType.F16 and len(shape) == 2 and shape[-1] % 32 == 0
                and not t.name.startswith(KEEP)):
            q = quantize(np.asarray(data, dtype=np.float16).astype(np.float32).reshape(shape),
                         GGMLQuantizationType.Q8_0)
            w.add_tensor(t.name, q, raw_shape=q.shape, raw_dtype=GGMLQuantizationType.Q8_0)
            quantized += 1
        else:
            arr = np.asarray(data)
            if t.tensor_type in (GGMLQuantizationType.F16, GGMLQuantizationType.F32):
                arr = arr.reshape(shape)
                w.add_tensor(t.name, arr, raw_dtype=t.tensor_type)
            else:
                w.add_tensor(t.name, arr, raw_shape=arr.shape, raw_dtype=t.tensor_type)
            kept += 1
    w.write_header_to_file()
    w.write_kv_data_to_file()
    w.write_tensors_to_file(progress=False)
    w.close()
    print({"quantized": quantized, "kept": kept}, file=sys.stderr)


if __name__ == "__main__":
    main()
