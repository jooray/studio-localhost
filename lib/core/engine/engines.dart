import '../models/registry.dart';
import 'engine.dart';
import 'hardware.dart';

/// Every engine adapter the app ships. The YuE2 family runs on mlx-Yue (MLX) and yue2.cpp (ggml);
/// ACE Music on acemusic (MLX) and, on phones, on its ggml programs.
const engineCatalog = <EngineDescriptor>[
  EngineDescriptor(
    id: 'sidecar-ace-mlx',
    label: 'acemusic on MLX (Apple Silicon)',
    runtime: 'acemlx',
    families: ['ace'],
    hosts: ['macos-arm64'],
    precisions: ['4bit', '8bit', 'bf16'],
    speedHint: 'Measured on an M2 Max: a 40 s song in about 30 s (4-bit), the first one after start about 10 s more.',
    background: 'Runs in a local Python process (uv venv). Keep the app open while it works.',
  ),
  EngineDescriptor(
    id: 'sidecar-mlx',
    label: 'MLX (Apple Silicon)',
    runtime: 'mlx',
    families: ['yue2'],
    hosts: ['macos-arm64'],
    precisions: ['8bit', 'bf16'],
    speedHint: 'Measured on an M2 Max: a 25 s song in about 23 s at 8 steps (8-bit), extend +15 s in about 14 s.',
    background: 'Runs in a local Python process (uv venv). Keep the app open while it works.',
  ),
  EngineDescriptor(
    id: 'sidecar-yue2cpp',
    label: 'yue2.cpp (ggml: CUDA, Vulkan, Metal or CPU)',
    runtime: 'yue2cpp',
    families: ['yue2'],
    hosts: ['linux', 'macos'],
    speedHint: 'Fast with a CUDA or Vulkan GPU; CPU only takes many minutes per song.',
    background: 'Builds yue2.cpp locally; keep the app open while it works.',
  ),
  EngineDescriptor(
    id: 'android-native',
    label: 'On this device (CPU)',
    runtime: 'android',
    families: ['yue2', 'ace'],
    hosts: ['android'],
    speedHint: 'Phone CPU. YuE2: several minutes per 10 s of audio at 8 steps. ACE Music: much slower, about 45 minutes for a 20 s song at 8 steps (Pixel 10 Pro Fold), most of it planning and decoding.',
    background: 'Runs in the background with a notification and resumes after interruptions.',
  ),
];

EngineDescriptor? engineById(String? id) {
  for (final e in engineCatalog) {
    if (e.id == id) return e;
  }
  return null;
}

/// Engines that run on this hardware, best first.
List<EngineDescriptor> enginesFor(Hardware hw) {
  final keys = hw.hostKeys;
  return engineCatalog.where((e) => e.hosts.any(keys.contains)).toList();
}

/// The model of a user who never picked one: the one they already set up (an app update does not
/// move them to another), else the one the registry recommends for this hardware's engine, else
/// the first that runs.
ModelSpec? defaultModel(ModelRegistry registry, Hardware hw, {required bool Function(ModelSpec m) accepted}) {
  final runnable = [for (final m in registry.models) if (selectEngine(hw, model: m) != null) m];
  for (final m in runnable) {
    if (accepted(m)) return m;
  }
  for (final m in runnable) {
    // Only on the engine this hardware prefers: a Mac short of memory for the MLX model could
    // still run it on yue2.cpp, which is a choice, not a start.
    final e = selectEngine(hw, model: m)!.id;
    if (e == enginesFor(hw).firstWhere((x) => x.runs(m)).id && m.defaultFor.contains(e)) return m;
  }
  if (runnable.isNotEmpty) return runnable.first;
  // No model fits the memory: name the first its engines could run, for the setup's message.
  final engines = enginesFor(hw);
  for (final m in registry.models) {
    if (engines.any((e) => e.runs(m))) return m;
  }
  return null;
}

/// Hardware decides: Apple Silicon -> MLX, other desktops -> yue2.cpp, Android -> on-device
/// yue2.cpp. A valid override from settings wins. With a model, only engines that can run it count.
EngineDescriptor? selectEngine(Hardware hw, {String override = '', ModelSpec? model}) {
  final candidates = enginesFor(hw)
      .where((e) => model == null ||
          (e.runs(model) && model.formatFor(e.id)!.fits(memoryBytes: hw.memoryBytes, cpuFeatures: hw.cpuFeatures)))
      .toList();
  if (candidates.isEmpty) return null;
  for (final e in candidates) {
    if (e.id == override) return e;
  }
  return candidates.first;
}
