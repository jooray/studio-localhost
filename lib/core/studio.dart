import 'dart:io';

import 'package:flutter/foundation.dart';
import 'package:path/path.dart' as p;

import 'engine/android_native_engine.dart';
import 'engine/engine.dart';
import 'engine/engines.dart';
import 'engine/hardware.dart';
import 'engine/sidecar_engine.dart';
import 'engine/sidecar_runtimes.dart';
import 'library/library.dart';
import 'library/song.dart';
import 'models/registry.dart';
import 'paths.dart';
import 'settings.dart';

/// The app's composition root: hardware, the model registry, the selected model + variant and
/// the engine that runs it. Widgets read it; nothing here builds UI.
class Studio extends ChangeNotifier {
  Studio({required this.settings, required this.registry, required this.hardware, required this.library});

  final Settings settings;
  final ModelRegistry registry;
  final Hardware hardware;
  final Library library;

  Engine? engine;

  /// Engines on this hardware that can run the current model.
  List<EngineDescriptor> get availableEngines =>
      [for (final e in enginesFor(hardware)) if (model == null || e.runs(model!)) e];

  /// The engine chosen by hardware (or the settings override).
  EngineDescriptor? get engineDescriptor => selectEngine(hardware, override: settings.engineOverride, model: model);

  /// The automatic choice, ignoring the override.
  EngineDescriptor? get recommendedEngine => selectEngine(hardware, model: model);

  /// The engine that runs [m] on this hardware (the override when it can).
  EngineDescriptor? descriptorFor(ModelSpec m) => selectEngine(hardware, override: settings.engineOverride, model: m);

  /// The model a song was recorded with, when this app still knows it (else the current one).
  ModelSpec? modelOf(Song s) => registry.byId(s.modelId) ?? model;

  /// Is [m] accepted, its engine installed and its weights on disk (a quick look at the files;
  /// the setup flow verifies them)?
  bool isInstalled(ModelSpec m) {
    final e = descriptorFor(m);
    if (e == null || !settings.licenceAccepted(m.id, m.licence.spdx)) return false;
    final f = m.formatFor(e.id)!;
    final v = variantFor(m, f, e);
    if (Platform.isAndroid) {
      return v.files.every((x) => File(p.join(AppPaths.instance.modelDir(m.id, f.id), x.name)).existsSync());
    }
    final rt = SidecarRuntime.of(e.runtime, settings);
    return rt.installed && rt.requiredFiles(m, f, v).values.every((x) => File(x).existsSync());
  }

  /// Models that run on this hardware.
  List<ModelSpec> get runnableModels => [for (final m in registry.models) if (descriptorFor(m) != null) m];

  ModelSpec? get model {
    final m = registry.byId(settings.activeModel);
    if (m != null) return m;
    final engines = enginesFor(hardware);
    for (final mm in registry.models) {
      if (engines.any((e) => e.runs(mm))) return mm;
    }
    return null;
  }

  ModelFormat? get format {
    final e = engineDescriptor;
    return e == null ? null : model?.formatFor(e.id);
  }

  ModelVariant? get variant {
    final m = model, f = format, e = engineDescriptor;
    if (m == null || f == null || e == null) return null;
    return f.variant(settings.variantFor(m.id, f.id)) ?? f.defaultVariant(e.id);
  }

  bool get licenceAccepted {
    final m = model;
    return m != null && settings.licenceAccepted(m.id, m.licence.spdx);
  }

  /// First run (or the model/licence changed): show the setup flow.
  bool get needsSetup => !settings.setupComplete || !licenceAccepted || engine == null;

  /// Where a model file of the current format (or of [ctx]'s model and format) lives on this device.
  String modelFilePath(ModelFile f, [JobContext? ctx]) =>
      p.join(AppPaths.instance.modelDir((ctx?.model ?? model!).id, (ctx?.format ?? format!).id), f.name);

  /// The weights covers need on top of the model, for the current engine's format.
  ModelAddon? get coverAddon => format?.addon('cover');

  /// Covers can be recorded: the engine reports its transcriber (desktop sidecar), or the
  /// add-on's files are downloaded (Android, which runs from the app's own files).
  bool get coverReady {
    final a = coverAddon;
    if (a == null || engine == null) return false;
    if (!Platform.isAndroid) return engine!.canCover;
    return a.files.every((f) => File(modelFilePath(f)).existsSync());
  }

  /// The context for a new song of [m] (default: the current model).
  JobContext context({String? sourceDir, ModelSpec? model}) {
    final m = model ?? this.model!;
    final e = descriptorFor(m)!;
    final f = m.formatFor(e.id)!;
    return JobContext(model: m, format: f, variant: variantFor(m, f, e), sourceDir: sourceDir);
  }

  ModelVariant variantFor(ModelSpec m, ModelFormat f, EngineDescriptor e) =>
      f.variant(settings.variantFor(m.id, f.id)) ?? f.defaultVariant(e.id);

  /// The context for an existing song: its own model and variant when still known.
  JobContext contextFor(Song song) {
    final m = modelOf(song)!;
    final e = descriptorFor(m) ?? engineDescriptor!;
    final f = m.formatFor(e.id) ?? format!;
    final v = f.variant(song.model['variant'] as String?) ?? variantFor(m, f, e);
    final src = song.sourceDir ?? (song.parentId != null ? library.byId(song.parentId)?.dir : null);
    return JobContext(model: m, format: f, variant: v, sourceDir: src);
  }

  /// Make sure the engine runs [m] (a queued song of another model than the current one).
  /// The user's choice of model for new songs stays.
  Future<Engine?> engineFor(ModelSpec m) async {
    final d = descriptorFor(m);
    if (d == null) return null;
    if (engine?.descriptor.id != d.id) await rebuildEngine(descriptor: d);
    return engine;
  }

  /// (Re)create the engine for the current choice (or [descriptor]). Call after engine/model
  /// settings change.
  Future<void> rebuildEngine({EngineDescriptor? descriptor}) async {
    final d = descriptor ?? engineDescriptor;
    final old = engine;
    if (old != null && old.descriptor.id == d?.id) {
      notifyListeners();
      return;
    }
    engine = null;
    if (old != null) {
      await old.shutdown();
      old.dispose();
    }
    if (d != null) {
      final forModel = registry.models.firstWhere(d.runs, orElse: () => model!);
      engine = Platform.isAndroid
          ? AndroidNativeEngine(d)
          : SidecarEngine(d, settings, defaultContext: () => context(model: d.runs(model!) ? model : forModel));
      engine!.addListener(notifyListeners);
    }
    notifyListeners();
  }

  Future<void> selectModel(String id) async {
    settings.activeModel = id;
    await rebuildEngine();
  }

  void selectVariant(String id) {
    final m = model, f = format;
    if (m == null || f == null) return;
    settings.setVariant(m.id, f.id, id);
    notifyListeners();
  }

  Future<void> selectEngineOverride(String id) async {
    settings.engineOverride = id;
    await rebuildEngine();
  }
}
