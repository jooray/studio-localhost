# Localhost Recording Studio

Make full songs from a style description and lyrics on your own hardware: a phone, a foldable,
a Mac or a Linux PC. No server, no account, no upload; after the model download it works offline.

The app is free. A few times at most (never during a recording, and never after "Don't ask
again") it asks whether you want to support it, with an e-book as thanks; Settings > About keeps a
"Support the project" link. Either one only opens a page in your browser: the app itself sends nothing.

The app is model-agnostic. Models come from a registry (`assets/models/registry.json`) that
declares each model's files, licence, features and limits. Three models are in it, and you pick
one in the recording settings; every song keeps the model it was made with:

- [YuE2-3B](https://huggingface.co/m-a-p/YuE2-3B) by M-A-P: 48 kHz stereo songs with vocals, up
  to 6 minutes, covers of a recording.
- [YuE2-RS-FTW-4.6B v2](https://huggingface.co/goldhub/YuE2-RS-FTW-4.6B_v2) by Ruach Studio: YuE2
  grown from 28 to 38 layers and trained further, songs up to 8 minutes. The default on a new
  install on a computer with enough memory; phones start with the faster YuE2-3B. Slower than YuE2-3B and
  needs more memory (24 GB on a Mac, 12 GB on a phone, where songs go up to 4 minutes). On a Mac the app downloads the original
  weights and converts them to MLX itself.
- ACE Music V1 Flash by [ACE Music](https://acemusic.ai) (acemusic.ai, TimeDomain, Inc.): songs
  up to 10 minutes with vocals in 30 languages, 48 kHz stereo. It plans the song (tempo, key,
  metre, length), can write a score first, then records. You can set the tempo and key
  yourself, extend a song with new verses, and redo it from any point with a new take of the rest.

What you can do: generate one or several variants, queue work and walk away, play and export,
re-render with another seed or step count, extend a song from any section (chained extends;
with ACE Music also redo it from any point), reuse a song's prompt for a new take, and rename songs.

Website, with a short ad and a song the app made: **https://cypherpunk.today/studio-localhost/**

## Screenshots

<p>
  <img src="site/assets/img/desktop-idle.webp" alt="Studio on desktop: catalogue index, polar plot of the last song, style and lyrics" width="640">
</p>
<p>
  <img src="site/assets/img/phone-idle.webp" alt="Studio on a phone" width="200">
  <img src="site/assets/img/phone-playing.webp" alt="Playing a song on a phone" width="200">
  <img src="site/assets/img/setup-phone.webp" alt="Model setup with licence on a phone" width="200">
</p>

## Platforms and engines

The engine is chosen by hardware (you can override it in the model setup):

| Hardware | Engine | Notes |
|---|---|---|
| Apple Silicon Mac | YuE2: [mlx-Yue](https://github.com/vanch007/mlx-Yue) (MLX) in a Python sidecar. ACE Music: [acemusic](https://github.com/ACE-Music/ACE-Music-V1-Flash) (MLX) in the same sidecar | Measured on an M2 Max: YuE2, a 25 s song in ~23 s at 8 steps (8-bit AR). ACE Music, a 25 s song in ~20 s at 8 steps, ~10 s more for the first song after start; 16 GB of memory or more |
| Linux, Intel Mac | YuE2: [yue2.cpp](https://github.com/ServeurpersoCom/yue2.cpp) (ggml: CUDA, Vulkan, Metal or CPU) via the same sidecar | built locally by the setup flow |
| Android (arm64, Android 14+) | YuE2: yue2.cpp in-process (JNI, CPU); the CPU kernels (armv8.0 up to armv8.6 with i8mm) are picked at run time. ACE Music: its two C++ programs (llama.cpp and ggml, CPU) driven from the service; armv8.2 with dotprod, 12 GB of memory. Measured on a Pixel 10 Pro Fold: a 20 s song in about 45 min at 8 steps | jobs run in a foreground service and resume after being killed |

## Models and licences

The app is free software under the [MIT licence](LICENSE). Each model has its own licence,
shown in the model setup and accepted before anything is downloaded; every song records the
model and licence it was made with. **YuE2-3B weights are CC BY-NC 4.0 (non-commercial use,
attribution to M-A-P).** **ACE Music V1 Flash is licensed under the ACE Music v1 Flash Community
License Agreement** (commercial use allowed up to USD 500,000 yearly revenue, with its Acceptable
Use Policy; see the [licence](https://huggingface.co/ACE-Music/ACE-Music-V1-Flash/blob/main/LICENSE)).
The app shows the credit [ACE Music](https://acemusic.ai) where songs are made and played.
Third-party code is listed in [THIRD_PARTY.md](THIRD_PARTY.md).

Download sizes: YuE2, about 3.5 GB on Android (Q6_K GGUF + VAE), about 10.5 GB on Apple Silicon
(MLX; mlx-Yue checks both AR precisions, so both are downloaded), 3.2–4.3 GB for GGUF on Linux.
ACE Music, about 13.7 GB on Apple Silicon (the original weights; the language model is quantized
to 4 or 8 bits when it loads) and 5.6 GB on Android (GGUF: language model Q4_K_M, DiT Q8_0,
decoder F16). YuE2-RS-FTW-4.6B takes 10.1 GB on a Mac (24 GB free while it converts), 4.3 GB on
Android and 5.4 GB on Linux.

## Install

- **Android:** [Zapstore](https://zapstore.dev/apps/io.github.jooray.localhoststudio), or the signed APK from the releases page. arm64-v8a, Android 14+.
- **macOS:** `Localhost Recording Studio.app` (Apple Silicon recommended). Not notarized yet:
  right-click > Open the first time.
- **Linux:** the x86_64 tarball from the releases page (unpack it and run `localhost-studio`; needs GTK 3 and
  libmpv), or build from source (below).

On first start the app opens the model setup: pick the weights, read and accept the licence,
and it downloads them (and on desktop installs the engine runtime) for you.

## Build from source

Requirements: Flutter 3.47 (Dart 3.13), git with submodules.

```sh
git clone --recurse-submodules https://github.com/jooray/studio-localhost
cd studio-localhost
flutter pub get
flutter test
```

**macOS:** Xcode, then `flutter build macos --release`.
At runtime the setup flow needs `git` (Xcode command line tools). It uses
[uv](https://docs.astral.sh/uv/) if you have it; otherwise it fetches the pinned standalone uv
binary (sha256 checked) into the app's data folder, `~/Library/Application Support/Localhost
Recording Studio/bin`. Nothing is installed system-wide. The weights land in
`models/yue2-3b/mlx/` as `mlx-Yue2-3B/` (exactly the converted file set) plus `vae/` beside it,
and setup runs mlx-Yue's `verify_conversion` before the first song. A folder left by 0.4.4 is
repaired in place. An existing mlx-Yue checkout can be used via
"Use an existing mlx-Yue folder" in the setup, or `STUDIO_MLX_ENGINE_DIR=/path/to/mlx-Yue`.
ACE Music installs [acemusic](https://github.com/ACE-Music/ACE-Music-V1-Flash) at a pinned commit
into `engines/acemusic/` with its own uv venv (`uv sync --frozen --extra mlx`), and its weights
into `models/ace-music-v1-flash/mlx/` (`lm/`, `drafter/`, `dit/`, `decoder/`, each file sha256
checked); `STUDIO_ACE_ENGINE_DIR` points it at an existing checkout.

**Linux:** `flutter build linux --release`. Build dependencies (Debian/Ubuntu names):
`clang cmake ninja-build pkg-config libgtk-3-dev libmpv-dev`. At runtime: `git`, `cmake` and a C++
compiler (the setup builds yue2.cpp; CUDA or Vulkan headers are used when present). uv is fetched
into `$XDG_DATA_HOME/localhost-recording-studio/bin` if it is not installed.

**Android:** Android SDK with NDK 28.2.13676358 and CMake 3.22.1, JDK 17 or newer (Android
Studio's JBR works). `flutter build apk --release --target-platform android-arm64`.
The yue2.cpp submodule is patched at build time (`android/patches/yue2-android-hooks.patch`).
ACE Music's programs are built by `android/tools/build-acemusic.sh` (a Gradle task runs it before
every build): the acemusic submodule plus `android/patches/acemusic-android.patch`, llama.cpp at
ACE's pinned revision (downloaded once, sha256 checked), two CPU levels, linked statically.
Release signing reads `~/.apk-signing-keystore/signing.properties` (or
`STUDIO_SIGNING_PROPERTIES`) with `storeFile`, `storePassword`, `keyAlias`, `keyPassword`;
without it the release build is signed with the debug key.

**Sidecar (desktop engine) by hand:**

```sh
cd sidecar
uv sync --frozen --no-dev              # numpy + soundfile, for the yue2.cpp backend
# MLX: run the sidecar with mlx-Yue's own venv instead
STUDIO_MLX_ENGINE_DIR=/path/to/mlx-Yue python tools/e2e.py /path/to/mlx-Yue/.venv/bin/python /tmp/e2e
# ACE Music: with acemusic's venv and its weights folder (generate, stop and resume, refine, redo)
python tools/e2e_ace.py /path/to/acemusic/.venv/bin/python /tmp/e2e-ace /path/to/models/ace-music-v1-flash/mlx
```

## Command line

`sidecar/tools/studio-gen` makes songs with the same engines as the desktop app, without the app. It
needs a checkout of this repository and Python 3, and uses the engines and weights the app's model
setup installed. On a Mac the model loads once per batch.

```sh
sidecar/tools/studio-gen --list                               # the models, and which are installed
sidecar/tools/studio-gen --prompt "doom jazz, female vocal" --lyrics-file moon.txt --out moon.flac
sidecar/tools/studio-gen --model ace --prompt "chiptune exploration theme, bright square leads" --seconds 90 --instrumental --out theme.wav
sidecar/tools/studio-gen --batch tracks.jsonl --out-dir music/   # one JSON per line: prompt, lyrics, seconds, instrumental, seed, out, ...
```

| `--model` | | Steps | Its own options |
|---|---|---|---|
| `ftw` (default) | YuE2-RS-FTW-4.6B v2, up to 8 minutes | 8, 32, 64 | `--guidance`, `--plan full`, `melody` or `off` |
| `yue2` | YuE2-3B, up to 6 minutes, faster | 8, 16, 32 | `--guidance`, `--plan full`, `melody` or `off` |
| `ace` | ACE Music V1 Flash, up to 10 minutes, Apple Silicon only | 8, 15 | `--bpm`, `--key "A minor"`, `--plan score` or `off` |

`--seconds` is the length ACE Music plans for. The YuE2 models end a song themselves, and `--seconds`
only cuts it off there. Output by extension: `.wav` (24-bit), `.flac`, or `.mp3` / `.opus` / `.ogg` /
`.m4a` through ffmpeg. Other options: `--lyrics`, `--seed`, `--steps` (8 is a quick sketch),
`--precision 8bit` or `bf16` on a Mac (ACE Music also `4bit`), `--keep` (the song folder beside the
file), `--engine-dir` and `--models-dir`. Existing outputs are skipped, so a stopped batch can be
started again. `ace-gen`, the older name, is `studio-gen --model ace`.

Every model keeps its own licence (`--list` shows them). Songs made with `ace` are under the ACE Music
v1 Flash Community License Agreement; credit ACE Music (https://acemusic.ai).

## Architecture

```
lib/
  core/        no widgets: model registry, engines, library, job queue, setup, settings
    models/      registry.dart (reads assets/models/registry.json)
    engine/      Engine interface; SidecarEngine (desktop), AndroidNativeEngine (channels);
                 engines.dart picks the engine from Hardware
    library/     song.json format, Library (shared by every platform)
    jobs/        JobQueue (persistent queue = songs with status "queued")
    setup/       ModelSetup: the one first-run flow (licence, sizes, engine, download)
  state/       controllers the screens bind to (forms, navigation, library actions)
  ui/          widgets only: adaptive shell (compact / medium / expanded by window width),
               screens, theme
sidecar/studio_engine/   Python sidecar (JSON lines on stdio); yue2/ holds the YuE2 backends,
                         ace/ the ACE Music backend (acemusic on MLX)
android/app/src/main/
  kotlin/…/    MainActivity (channels), jobs/GenerationService (foreground service, queue,
               resume), models/DownloadService (resumable, SHA-256 checked), yue2/ (JNI adapter),
               ace/ (drives ACE Music's programs)
  cpp/         yue2_jni.cpp, CMakeLists.txt, yue2.cpp and acemusic submodules
```

Every song is a folder with `song.json` (title, parameters, model and licence, status, timings),
the audio, `tokens.csv` (the model's token stream for the whole timeline), `score.abc` and a
`work/` folder with engine checkpoints. Re-render, resume and extend read only this layout, so
they behave the same on every platform.

Below the library, `cache/covers/v1-<sha256>-<mode>.abc` keeps the score heard in a recording.
It is keyed by the recording's bytes, so a later cover of the same file (another take, another
session, a deleted earlier take) skips listening and goes straight to generation.

Self-test (desktop): `STUDIO_SELFTEST=<report dir> STUDIO_SELFTEST_QUIT=1` runs a short
generate at 8 steps and an extend (ACE Music: an extend and a redo) through the real app path and writes
`selftest.json`; `STUDIO_SELFTEST_ALSO=<model id>` then records a song of another model, so the
queue switches engines.

## Credits

- YuE2 model: [M-A-P (Multimodal Art Projection)](https://github.com/multimodal-art-projection/YuE)
- ACE Music V1 Flash model and the acemusic engine: [ACE Music](https://acemusic.ai) (https://acemusic.ai), TimeDomain, Inc.
  ACE Music v1 Flash is licensed under the ACE Music v1 Flash Community License Agreement,
  Copyright © 2026 TimeDomain, Inc. All Rights Reserved.
- [yue2.cpp](https://github.com/ServeurpersoCom/yue2.cpp) and the GGUF conversions: ServeurpersoCom
- [mlx-Yue](https://github.com/vanch007/mlx-Yue) and the MLX conversions: vanch007
- [ggml](https://github.com/ggml-org/ggml), [llama.cpp](https://github.com/ggml-org/llama.cpp), [MLX](https://github.com/ml-explore/mlx),
  [media_kit](https://github.com/media-kit/media-kit), [Flutter](https://flutter.dev)

## Follow on Nostr

Localhost Recording Studio is on Nostr as studio-localhost@cypherpunk.today:

`npub10ykef0updslee7dy0hz9rcy6ly3ptt25hcuhe4cank7lk276k5fsrfqdhf`

[Open in a Nostr app](nostr:npub10ykef0updslee7dy0hz9rcy6ly3ptt25hcuhe4cank7lk276k5fsrfqdhf) · [njump](https://njump.me/npub10ykef0updslee7dy0hz9rcy6ly3ptt25hcuhe4cank7lk276k5fsrfqdhf) · [Primal](https://primal.net/p/npub10ykef0updslee7dy0hz9rcy6ly3ptt25hcuhe4cank7lk276k5fsrfqdhf) · [YakiHonne](https://yakihonne.com/users/npub10ykef0updslee7dy0hz9rcy6ly3ptt25hcuhe4cank7lk276k5fsrfqdhf)
