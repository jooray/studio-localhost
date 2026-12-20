# Third-party components

Localhost Recording Studio is MIT-licensed (see `LICENSE`). It builds on the components
below. Model weights are not part of this repository or of the app packages; each model is
downloaded by the user after accepting its own licence (see "Models").

## Compiled into the app

| Component | Use | Licence |
|---|---|---|
| [Flutter](https://flutter.dev) engine and framework | UI on every platform | BSD-3-Clause |
| [yue2.cpp](https://github.com/ServeurpersoCom/yue2.cpp) (git submodule, `android/app/src/main/cpp/yue2.cpp`) | YuE2 inference on Android (JNI) | MIT |
| [ggml](https://github.com/ServeurpersoCom/ggml) (submodule of yue2.cpp) | tensor library | MIT |
| yyjson (vendored in yue2.cpp) | JSON parsing | MIT |
| minimp3 (vendored in yue2.cpp) | MP3 decoding | CC0-1.0 |
| mp3enc (in yue2.cpp) | MP3 encoding | MIT |
| [dr_flac](https://github.com/mackron/dr_libs) (vendored, `android/app/src/main/cpp/vendor/dr_flac.h`, dr_libs commit `dfe8377`) | FLAC decoding on Android (extend a library song) | Public domain (Unlicense) or MIT-0 |
| `android/patches/yue2-android-hooks.patch` | progress hooks and thread override for yue2.cpp | MIT (this project) |
| [acemusic](https://github.com/ACE-Music/ACE-Music-V1-Flash) C++ programs `acemusic-lm` and `acemusic-audio` (git submodule, `android/app/src/main/cpp/acemusic`), built by `android/tools/build-acemusic.sh` | ACE Music inference on Android | Apache-2.0 (its DiT and decoder code from acestep.cpp: MIT, `src/cpp/src/acestep.cpp.LICENSE`) |
| [llama.cpp](https://github.com/ggml-org/llama.cpp) at revision `ed2153e` with acemusic's `llama.patch`, and the ggml inside it (linked statically into the acemusic programs) | ACE Music's language model and tensors | MIT (json.hpp: MIT) |
| [py3langid](https://github.com/adbar/py3langid) model, cut to its 50 training languages (`android/app/src/main/resources/…/ace/langid.bin.gz`) and its classifier ported to Kotlin | the song's language when ACE's plan names none (Android) | BSD-3-Clause |
| `android/patches/acemusic-android.patch` | thread count from the service; the decoder loads on first use and the DiT can be released, so a phone never holds both | Apache-2.0, a modification of acemusic (this project) |
| [media_kit](https://github.com/media-kit/media-kit) and `media_kit_libs_macos_audio` / `media_kit_libs_linux` | audio playback on macOS and Linux | MIT |
| [AndroidX Media3 ExoPlayer](https://github.com/androidx/media) | audio playback on Android | Apache-2.0 |
| libmpv and FFmpeg (prebuilt, shipped by `media_kit_libs_*`; desktop only) | audio decoding and output | LGPL-2.1-or-later builds, dynamically linked |
| [provider](https://pub.dev/packages/provider) | state management | MIT |
| [file_selector](https://pub.dev/packages/file_selector) | open/save dialogs | BSD-3-Clause |
| [crypto](https://pub.dev/packages/crypto), [path](https://pub.dev/packages/path) | SHA-256, paths | BSD-3-Clause |
| [Geist and Geist Mono](https://github.com/vercel/geist-font) (bundled in `assets/fonts`, licence text in `assets/fonts/OFL.txt`) | UI typefaces | SIL Open Font License 1.1 |
| AndroidX Core | FileProvider, compat helpers | Apache-2.0 |

The Flutter "Licences" page in About lists every Dart package with its full licence text.

## Installed at setup time on desktop (not shipped in the app)

| Component | Use | Licence |
|---|---|---|
| `sidecar/studio_engine` (this repository) | engine sidecar, JSON lines over stdio | MIT |
| [numpy](https://numpy.org), [soundfile](https://github.com/bastibe/python-soundfile) (libsndfile) | sidecar audio I/O | BSD-3-Clause (libsndfile: LGPL-2.1-or-later) |
| [mlx-Yue](https://github.com/vanch007/mlx-Yue) (cloned at a pinned commit into the app data folder) | YuE2 on MLX, Apple Silicon | Apache-2.0 |
| [MLX](https://github.com/ml-explore/mlx), mlx-lm | Apple Silicon arrays | MIT |
| huggingface_hub (in the mlx-Yue venv) | model download | Apache-2.0 |
| [acemusic](https://github.com/ACE-Music/ACE-Music-V1-Flash) (cloned at a pinned commit, its own venv with the `mlx` extra: mlx, mlx-lm, mlx-dspark, transformers, scipy, pyyaml, loguru, py3langid and the rest of its `uv.lock`) | ACE Music on MLX, Apple Silicon | Apache-2.0 (dependencies: MIT, BSD, Apache-2.0) |
| [yue2.cpp](https://github.com/ServeurpersoCom/yue2.cpp) (cloned and built locally on Linux / Intel Macs) | YuE2 with CUDA, Vulkan, Metal or CPU | MIT |
| [uv](https://github.com/astral-sh/uv) (user-installed) | Python environments | MIT / Apache-2.0 |

## Models

Model weights carry their own licences, recorded in `assets/models/registry.json`, shown in the
setup flow and accepted before download. Each song stores the model id and licence it was made with.

| Model | Files | Licence |
|---|---|---|
| YuE2-3B by M-A-P | [Serveurperso/YuE2-GGUF](https://huggingface.co/Serveurperso/YuE2-GGUF) (GGUF), [vanch007/mlx-Yue2-3B](https://huggingface.co/vanch007/mlx-Yue2-3B) (MLX) | CC BY-NC 4.0 (non-commercial) |
| YuE2-RS-FTW-4.6B v2 by Ruach Studio, grown from YuE2-3B | [goldhub/YuE2-RS-FTW-4.6B_v2](https://huggingface.co/goldhub/YuE2-RS-FTW-4.6B_v2) (original weights, converted to MLX on the user's Mac; GGUF for yue2.cpp), audio decoder [YuE2-VAE-RS-x3](https://huggingface.co/goldhub/YuE2-VAE-RS-x3) v2 on Macs, M-A-P's YuE2-Vae elsewhere | CC BY-NC-SA 4.0 (the authors let individual creators publish and sell their songs); both decoders CC BY-NC 4.0 |
| ACE Music V1 Flash by [ACE Music](https://acemusic.ai) (TimeDomain, Inc.) | [ACE-Music/ACE-Music-V1-Flash](https://huggingface.co/ACE-Music/ACE-Music-V1-Flash) (original weights, desktop); [joorei/ACE-Music-V1-Flash-GGUF](https://huggingface.co/joorei/ACE-Music-V1-Flash-GGUF), a GGUF conversion for phones (language model Q4_K_M, DiT Q8_0, decoder F16) based on ACE Music v1 Flash, made by `android/tools/convert-acemusic-gguf.sh` | ACE Music v1 Flash Community License Agreement, with its Acceptable Use Policy; the language model derives from Qwen3.5-2B-Base (Apache-2.0) |

NOTICE for ACE Music: "ACE Music v1 Flash is licensed under the ACE Music v1 Flash Community
License Agreement, Copyright © 2026 TimeDomain, Inc. All Rights Reserved." The app shows the
credit "ACE Music" linked to https://acemusic.ai on the recording screen, on every ACE Music song
and in Settings > About.

None of the vendored code is under a copyleft licence that would conflict with distributing the
app under MIT; the LGPL libraries (libmpv, FFmpeg, libsndfile) are used as separate, dynamically
linked libraries.
