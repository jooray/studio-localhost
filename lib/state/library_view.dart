import 'package:flutter/foundation.dart';

import '../core/export.dart';
import '../core/jobs/job_queue.dart';
import '../core/library/catalogue.dart';
import '../core/library/library.dart';
import '../core/library/song.dart';
import '../core/player.dart';
import '../core/studio.dart';

/// Library screen state and song actions.
class LibraryView extends ChangeNotifier {
  LibraryView(this.studio, this.library, this.queue, this.player, {this.onFirstHeard}) : exporter = Exporter(studio) {
    // The view is the library's face: a change in it (a heart, a rename, a finished take) has
    // to redraw the pages that show it.
    library.addListener(notifyListeners);
  }

  @override
  void dispose() {
    library.removeListener(notifyListeners);
    super.dispose();
  }

  final Studio studio;
  final Library library;
  final JobQueue queue;
  final AudioPlayerModel player;
  final Exporter exporter;
  String filter = '';

  void setFilter(String v) {
    filter = v;
    notifyListeners();
  }

  List<Song> get songs => library.songs
      .where((s) =>
          filter.isEmpty ||
          '${library.titleOf(s)} ${Catalogue.format(library.number(s))} ${library.number(s) ?? ''} ${s.style}'
              .toLowerCase()
              .contains(filter.toLowerCase()))
      .toList();

  // What a song can do follows the model it was recorded with, not the one chosen for new songs.
  bool _runs(Song s) => studio.modelOf(s) != null && studio.descriptorFor(studio.modelOf(s)!) != null;
  bool canExtend(Song s) =>
      _runs(s) && (studio.modelOf(s)!.features.extend || studio.modelOf(s)!.features.redoFrom) &&
      s.status == SongStatus.done && s.hasTokens && s.hasAudio;

  /// The song's model only redoes from a point and cannot extend.
  bool redoes(Song s) {
    final f = studio.modelOf(s)?.features;
    return f != null && f.redoFrom && !f.extend;
  }

  /// The song's model extends and also redoes from a point (ACE Music).
  bool alsoRedoes(Song s) {
    final f = studio.modelOf(s)?.features;
    return f != null && f.redoFrom && f.extend;
  }
  bool canRerender(Song s) => _runs(s) && studio.modelOf(s)!.features.rerender && s.status == SongStatus.done && s.hasTokens;

  /// One quiet line: the model and its licence.
  String modelLine(Song s) {
    final m = studio.registry.byId(s.modelId);
    final name = m?.name ?? s.modelId ?? 'unknown model';
    final lic = (m != null && (s.licenceId == null || s.licenceId == m.licence.spdx)) ? m.licence.label : s.licenceId;
    return lic == null ? name : '$name · $lic';
  }

  /// Refine a finished mix: its saved latents pulled back a quarter of the way to noise, then the
  /// rest of a [steps] schedule (a quarter of the steps). Same seed: the path starts from the
  /// song's own noise.
  Future<void> refine(Song s, {required int steps}) => queue.submit(
        '${library.titleOf(s).replaceAll(RegExp(r' \((extended|re-render|refined)\)$'), '')} (refined)',
        {
          'kind': 'rerender',
          'title_user': library.hasUserTitle(s),
          'parent': s.id,
          'source_dir': s.dir,
          'params': {...s.params, 'steps': steps, 'refine': true, 'refine_t': refineT},
        },
        model: studio.modelOf(s),
      );

  static const refineT = 0.25;

  bool canRefine(Song s) => canRerender(s) && s.hasLatents && (s.steps ?? 32) < (studio.modelOf(s)?.limits.steps.last ?? 32);

  Future<void> rerender(Song s, {required int steps, required int seed}) => queue.submit(
        '${library.titleOf(s).replaceAll(RegExp(r' \((extended|re-render)\)$'), '')} (re-render)',
        {
          'kind': 'rerender',
          'title_user': library.hasUserTitle(s),
          'parent': s.id,
          'source_dir': s.dir,
          'params': {
            ...s.params,
            'seed': seed,
            'steps': steps,
            'refine': false,
          },
        },
        model: studio.modelOf(s),
      );

  Future<void> delete(Song s) async {
    await player.stopIf(s.dir);
    await library.delete(s);
  }

  Future<void> rename(Song s, String title) => library.rename(s, title);
  String titleOf(Song s) => library.titleOf(s);
  Future<void> resume(Song s) => queue.resume(s);
  Future<void> cancel(Song s) => queue.cancel(s);

  /// The heart: flip it. Liking also retires NEW for good, so unliking never brings it back.
  Future<void> like(Song s) async {
    final first = !s.played && s.status == SongStatus.done;
    await library.patch(s, {'liked': !s.liked, if (!s.played) 'played': true});
    if (first) await onFirstHeard?.call(s.id);
  }

  /// A finished take was heard (or liked) for the first time; the support ask counts it.
  final Future<void> Function(String songId)? onFirstHeard;

  void toggle(Song s) {
    final a = s.audioPath;
    if (a != null) player.toggle(a, title: library.fileTitle(s));
  }
}
