import 'dart:math' as math;

import 'package:flutter/widgets.dart';
import 'package:path/path.dart' as p;

import '../core/jobs/job_queue.dart';
import '../core/library/library.dart';
import '../core/library/song.dart';
import '../core/models/registry.dart';
import '../core/studio.dart';
import 'lyric_controller.dart';
import 'seeds.dart';

/// Extend screen state: the source song, the section to continue from and the prompt.
class ExtendForm extends ChangeNotifier {
  ExtendForm(this.studio, this.queue, this.library);

  final Studio studio;
  final JobQueue queue;
  final Library library;
  String? sourceId;
  double sectionStart = 0;
  double sectionEnd = 1;
  bool natural = false;
  double add = 30;
  final style = TextEditingController();
  final lyrics = LyricController();
  final seed = TextEditingController(text: '${randomSeed()}');
  String mode = 'off';
  bool reuseScore = true;
  int steps = 32;
  String precision = '8bit';
  double crossfade = 2.0;

  void update(void Function() f) {
    f();
    notifyListeners();
  }

  List<Song> get candidates => library.songs.where((s) => s.status == SongStatus.done && s.hasTokens && s.hasAudio).toList();
  Song? get source => library.byId(sourceId);
  // The source song's model decides the choices (it runs the extension).
  ModelSpec? get model => source == null ? studio.model : studio.modelOf(source!);
  List<String> get modes => model?.features.planningModes ?? const [];
  List<int> get stepChoices => model?.limits.steps ?? const [32];
  List<String> get precisions => (model == null ? null : studio.descriptorFor(model!))?.precisions ?? const [];

  /// ACE Music can also redo a song from a point to its planned end: one cut, no added length,
  /// the song's own words and plan. [redoMode] picks it where the model does both.
  bool redoMode = false;
  bool get canRedo => model?.features.redoFrom ?? false;
  bool get canExtend => model?.features.extend ?? true;
  bool get redo => canRedo && (redoMode || !canExtend);

  /// The model writes the whole song in one timeline (ACE Music): an extension goes on from the
  /// end of the section under the song's own style, with the song's words plus any new verses.
  bool get wholeSong => canRedo;
  double get sectionLength => sectionEnd - sectionStart;
  double get finalLength => source == null ? 0 : sectionStart + sectionLength + (natural ? 0 : add);

  void pick(Song s) {
    final dur = s.seconds;
    sourceId = s.id;
    sectionStart = math.max(0, dur - 30);
    sectionEnd = dur;
    redoMode = false;
    _sectionFor(dur);
    style.text = s.style;
    lyrics.text = s.lyrics;
    mode = modes.contains(s.mode) ? s.mode : (modes.isEmpty ? '' : modes.last);
    reuseScore = s.abc != null;
    steps = stepChoices.contains(s.steps) ? s.steps! : stepChoices.last;
    precision = s.precision ?? precision;
    notifyListeners();
  }

  void _sectionFor(double dur) {
    sectionEnd = dur;
    if (redo) {
      // A redo keeps the start: by default the second half, at most the last 30 s, is new.
      natural = true;
      sectionStart = math.max(0, dur - math.min(30, dur / 2));
    } else {
      sectionStart = math.max(0, dur - 30);
      if (wholeSong) natural = false; // the length to add is always given
    }
  }

  void setRedo(bool v) => update(() {
        redoMode = v;
        _sectionFor(source?.seconds ?? 0);
      });

  /// Pick up a hand-off from the Library, or default to the newest song.
  void ensureSource(String? handoff) {
    if (handoff != null && handoff != sourceId) {
      final s = library.byId(handoff);
      if (s != null) pick(s);
      return;
    }
    if (source == null && candidates.isNotEmpty) pick(candidates.first);
  }

  void setSection(double a, double b) => update(() {
        if (redo) b = source?.seconds ?? b; // a redo always runs to the end
        if (b - a >= 1) {
          sectionStart = a;
          sectionEnd = b;
        }
      });

  void lastSeconds(double s) => update(() {
        final d = source?.seconds ?? 0;
        sectionStart = math.max(0, d - s);
        sectionEnd = d;
      });

  Future<String> submit() async {
    final s = source!;
    final sd = int.tryParse(seed.text) ?? randomSeed();
    final atEnd = redo || (sectionEnd - s.seconds).abs() < 0.05;
    final base = library.titleOf(s).replaceAll(RegExp(r' \((extended|re-render|redone)\)$'), '');
    await queue.submit(redo ? '$base (redone)' : '$base (extended)', {
      'kind': 'extend',
      'title_user': library.hasUserTitle(s),
      'parent': s.id,
      'source_dir': s.dir,
      'params': {
        'style': style.text,
        'lyrics': lyrics.text,
        'mode': mode,
        'reuse_score': reuseScore,
        'seed': sd,
        'steps': steps,
        if (precisions.isNotEmpty) 'precision': precisions.contains(precision) ? precision : precisions.first,
      },
      'extend': {
        'section_start': double.parse(sectionStart.toStringAsFixed(2)),
        'section_end': atEnd ? null : double.parse(sectionEnd.toStringAsFixed(2)),
        'section_seconds': double.parse(sectionLength.toStringAsFixed(2)),
        'add_seconds': redo || (natural && !wholeSong) ? null : add.round(),
        'crossfade': crossfade,
        if (redo) 'redo': true,
      },
    }, model: model);
    update(() => seed.text = '${sd + 1}');
    return redo ? 'Redo queued' : 'Extension queued';
  }

  /// Desktop engines that can tokenize audio: continue an outside recording (its last 30 s).
  Future<String> submitExternal(String path) async {
    final sd = int.tryParse(seed.text) ?? randomSeed();
    await queue.submit('${p.basenameWithoutExtension(path)} (extended)', {
      'kind': 'extend',
      'params': {'style': style.text, 'lyrics': lyrics.text, 'mode': 'off', 'seed': sd, 'steps': steps},
      'extend': {'source_audio': path, 'section_seconds': 30, 'add_seconds': natural ? null : add.round(), 'crossfade': crossfade},
    });
    return 'External extension queued';
  }

  @override
  void dispose() {
    style.dispose();
    lyrics.dispose();
    seed.dispose();
    super.dispose();
  }
}
