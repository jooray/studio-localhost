import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:studio_localhost/core/app_info.dart';
import 'package:studio_localhost/core/engine/engines.dart';
import 'package:studio_localhost/core/engine/hardware.dart';
import 'package:studio_localhost/core/library/catalogue.dart';
import 'package:studio_localhost/core/library/song.dart';
import 'package:studio_localhost/core/models/registry.dart';

void main() {
  test('compareVersions', () {
    expect(compareVersions('0.10.0', '0.9.9') > 0, isTrue);
    expect(compareVersions(appVersion, appVersion), 0);
    expect(compareVersions('v0.3.0', '0.3.0'), 0);
    expect(compareVersions('0.2.9', appVersion) < 0, isTrue);
  });

  final registry = ModelRegistry.fromJson(
      jsonDecode(File('assets/models/registry.json').readAsStringSync()) as Map<String, dynamic>);

  test('registry: every model has a licence, limits and a format per engine', () {
    expect(registry.models, isNotEmpty);
    for (final m in registry.models) {
      expect(m.licence.spdx, isNotEmpty);
      expect(m.licence.url, startsWith('https://'));
      expect(m.limits.maxSeconds, greaterThan(0));
      for (final f in m.formats) {
        expect(f.variants, isNotEmpty);
        for (final v in f.variants) {
          expect(v.bytes, greaterThan(0));
          for (final file in v.files) {
            expect(file.sha256.length, 64);
          }
        }
      }
    }
  });

  test('engine selection follows hardware, overridable', () {
    final m = registry.models.first;
    const mac = Hardware(os: 'macos', arch: 'arm64', appleSilicon: true, description: '');
    const intelMac = Hardware(os: 'macos', arch: 'x86_64', description: '');
    const linux = Hardware(os: 'linux', arch: 'x86_64', description: '');
    const android = Hardware(os: 'android', arch: 'arm64-v8a', description: '');
    expect(selectEngine(mac, model: m)!.id, 'sidecar-mlx');
    expect(selectEngine(mac, model: m, override: 'sidecar-yue2cpp')!.id, 'sidecar-yue2cpp');
    expect(selectEngine(intelMac, model: m)!.id, 'sidecar-yue2cpp');
    expect(selectEngine(intelMac, model: m, override: 'sidecar-mlx')!.id, 'sidecar-yue2cpp');
    expect(selectEngine(linux, model: m)!.id, 'sidecar-yue2cpp');
    expect(selectEngine(android, model: m)!.id, 'android-native');
    expect(m.formatFor('android-native')!.defaultVariant('android-native').id, 'Q6_K');
  });

  test('ACE Music: its own engine, credit, extend and redo, files with folders', () {
    final ace = registry.byId('ace-music-v1-flash')!;
    final yue = registry.byId('yue2-3b')!;
    const mac = Hardware(os: 'macos', arch: 'arm64', appleSilicon: true, description: '');
    const linux = Hardware(os: 'linux', arch: 'x86_64', description: '');
    expect(selectEngine(mac, model: ace)!.id, 'sidecar-ace-mlx');
    // A YuE2 override does not take ACE songs away from the engine that runs them.
    expect(selectEngine(mac, model: ace, override: 'sidecar-yue2cpp')!.id, 'sidecar-ace-mlx');
    expect(selectEngine(mac, model: yue)!.id, 'sidecar-mlx');
    expect(selectEngine(linux, model: ace), isNull);
    // Phones: 12 GB and dotprod + fp16, or the model is not offered; YuE2 still is.
    const bigPhone = Hardware(os: 'android', arch: 'arm64-v8a', description: '',
        extra: {'memoryBytes': 11400000000, 'cpuFeatures': ['fp', 'asimd', 'asimdhp', 'asimddp', 'i8mm']});
    const smallPhone = Hardware(os: 'android', arch: 'arm64-v8a', description: '',
        extra: {'memoryBytes': 7600000000, 'cpuFeatures': ['fp', 'asimd', 'asimdhp', 'asimddp']});
    const oldPhone = Hardware(os: 'android', arch: 'arm64-v8a', description: '',
        extra: {'memoryBytes': 11400000000, 'cpuFeatures': ['fp', 'asimd']});
    expect(selectEngine(bigPhone, model: ace)!.id, 'android-native');
    expect(selectEngine(smallPhone, model: ace), isNull);
    expect(selectEngine(oldPhone, model: ace), isNull);
    expect(selectEngine(smallPhone, model: yue)!.id, 'android-native');
    const smallMac = Hardware(os: 'macos', arch: 'arm64', appleSilicon: true, description: '', extra: {'memory_bytes': 8589934592});
    expect(selectEngine(smallMac, model: ace), isNull);
    expect(ace.attribution!.text, 'ACE Music');
    expect(ace.attribution!.url, 'https://acemusic.ai');
    expect(yue.attribution, isNull);
    expect(ace.features.extend, isTrue);
    expect(ace.features.redoFrom, isTrue);
    expect(ace.limits.steps, [8, 15]);
    expect(ace.shortName, 'ACE Flash');
    final files = ace.formatFor('sidecar-ace-mlx')!.variants.single.files;
    for (final f in files) {
      // Pinned to a revision, never main; the license travels with the weights.
      expect(f.url, contains('/resolve/24af681c6be59f85cca8213a898de2e0b854ea04/${f.name}'));
    }
    expect(files.map((f) => f.name), containsAll(['LICENSE', 'lm/model.safetensors', 'dit/weights.safetensors', 'decoder/weights.safetensors']));
  });

  test('FTW 4.6B: a deeper YuE2 on the same engines, converted on a Mac, with its own sampling', () {
    final ftw = registry.byId('yue2-rs-ftw-4.6b-v2')!;
    const mac = Hardware(os: 'macos', arch: 'arm64', appleSilicon: true, description: '');
    const linux = Hardware(os: 'linux', arch: 'x86_64', description: '');
    const bigPhone = Hardware(os: 'android', arch: 'arm64-v8a', description: '', extra: {'memoryBytes': 11400000000});
    const smallPhone = Hardware(os: 'android', arch: 'arm64-v8a', description: '', extra: {'memoryBytes': 7600000000});
    expect(selectEngine(mac, model: ftw)!.id, 'sidecar-mlx');
    expect(selectEngine(linux, model: ftw)!.id, 'sidecar-yue2cpp');
    expect(selectEngine(bigPhone, model: ftw)!.id, 'android-native');
    expect(selectEngine(smallPhone, model: ftw), isNull);
    expect(ftw.formatFor('android-native')!.defaultVariant('android-native').id, 'Q6_K');
    expect(ftw.formatFor('sidecar-yue2cpp')!.defaultVariant('sidecar-yue2cpp').id, 'Q8_0');
    expect(ftw.limits.maxSeconds, 480);
    expect((ftw.sampling!['semantic'] as Map)['max_tokens'], ftw.limits.maxTokens);
    expect(ftw.speed, lessThan(1));
    expect(registry.byId('yue2-3b')!.sampling, isNull);
    expect(registry.byId('yue2-3b')!.speed, 1);

    final phone = ModelRegistry.fromJson(
      jsonDecode(File('assets/models/registry.json').readAsStringSync()) as Map<String, dynamic>, phone: true,
    ).byId(ftw.id)!;
    expect(phone.limits.maxSeconds, 240);
    expect(phone.limits.steps, ftw.limits.steps);
    expect((phone.sampling!['semantic'] as Map)['max_tokens'], phone.limits.maxTokens);
    expect((phone.sampling!['semantic'] as Map)['top_k'], 100);
    expect(phone.sampling!['cfg_scale'], 1.6);

    final mlx = ftw.formatFor('sidecar-mlx')!;
    expect(mlx.convert, 'mlx-yue');
    for (final f in mlx.variants.single.files) {
      expect(f.url, anyOf(contains('/resolve/${mlx.revision}/'), contains('/resolve/bbe142eb29d7de26b1a9a713dfa723822fdfc6c4/')));
    }
    // The sidecar pins the same files: a registry update without it would fail on every Mac.
    final pins = File('sidecar/studio_engine/yue2/checkpoints.py').readAsStringSync();
    expect(pins, contains(mlx.revision));
    for (final f in mlx.variants.single.files) {
      expect(pins, contains(f.sha256), reason: f.name);
    }
  });

  test('the default model: FTW on computers, YuE2-3B on phones, and never a switch by an update', () {
    const mac = Hardware(os: 'macos', arch: 'arm64', appleSilicon: true, description: '', extra: {'memoryBytes': 34000000000});
    const smallMac = Hardware(os: 'macos', arch: 'arm64', appleSilicon: true, description: '', extra: {'memoryBytes': 17179869184});
    const linux = Hardware(os: 'linux', arch: 'x86_64', description: '');
    const phone = Hardware(os: 'android', arch: 'arm64-v8a', description: '', extra: {'memoryBytes': 15500000000});
    String? pick(Hardware hw, [Set<String> accepted = const {}]) =>
        defaultModel(registry, hw, accepted: (m) => accepted.contains(m.id))?.id;
    expect(pick(mac), 'yue2-rs-ftw-4.6b-v2');
    expect(pick(linux), 'yue2-rs-ftw-4.6b-v2');
    expect(pick(const Hardware(os: 'linux', arch: 'x86_64', description: '', extra: {'memory_bytes': 8200000000})), 'yue2-3b');
    expect(pick(smallMac), 'yue2-3b');
    expect(pick(phone), 'yue2-3b');
    expect(pick(mac, {'yue2-3b'}), 'yue2-3b', reason: 'already set up');
    expect(pick(mac, {'yue2-rs-ftw-4.6b-v2'}), 'yue2-rs-ftw-4.6b-v2');
  });

  test('a song is guided by its own style strength or by its model', () {
    final dir = Directory.systemTemp.createTempSync('song-guided');
    bool guided(Map<String, dynamic> params) {
      File('${dir.path}/song.json').writeAsStringSync(jsonEncode({
        'format': Song.format, 'version': Song.formatVersion, 'id': 'g', 'title': 'T',
        'status': 'done', 'kind': 'generate', 'params': params,
      }));
      return Song.load(dir.path)!.guided;
    }

    expect(guided({}), isFalse);
    expect(guided({'sampling': {'cfg_scale': 1.6}}), isTrue);
    expect(guided({'cfg_scale': 1.0, 'sampling': {'cfg_scale': 1.6}}), isFalse, reason: 'a cover sets its own');
    dir.deleteSync(recursive: true);
  });

  test('song.json round trip', () {
    final dir = Directory.systemTemp.createTempSync('song');
    File('${dir.path}/song.json').writeAsStringSync(jsonEncode({
      'format': Song.format,
      'version': Song.formatVersion,
      'id': 'x',
      'title': 'T',
      'status': 'interrupted',
      'kind': 'extend',
      'model': {'id': 'm', 'licence': 'L'},
      'params': {'seed': 3, 'steps': 8, 'max_seconds': 20},
      'truncated': {'semantic': true},
    }));
    final s = Song.load(dir.path)!;
    expect(s.status, SongStatus.interrupted);
    expect(s.resumable, isTrue);
    expect(s.licenceId, 'L');
    expect(s.stoppedAtRequestedLength, isTrue);
    expect(s.truncationWarning, isFalse);
    dir.deleteSync(recursive: true);
  });

  test('a take is new until it is heard or liked; a missing flag means played', () {
    final dir = Directory.systemTemp.createTempSync('song-new');
    Song write(String status, {Object? played, Object? liked}) {
      File('${dir.path}/song.json').writeAsStringSync(jsonEncode({
        'format': Song.format,
        'version': Song.formatVersion,
        'id': 'n',
        'title': 'T',
        'status': status,
        'kind': 'generate',
        'played': ?played,
        'liked': ?liked,
      }));
      return Song.load(dir.path)!;
    }

    expect(write('done').isNew, isFalse); // libraries made before hearts stay calm
    expect(write('done', played: false).isNew, isTrue);
    expect(write('done', played: true).isNew, isFalse);
    expect(write('running', played: false).isNew, isFalse, reason: 'only a finished take is new');
    expect(write('done', played: false, liked: true).isNew, isFalse, reason: 'liking retires NEW');
    expect(write('done', liked: true).liked, isTrue);
    expect(write('done').liked, isFalse);
    dir.deleteSync(recursive: true);
  });

  test('derived titles: first sung line, else style words', () {
    expect(deriveTitle(lyrics: '[Verse]\nNeon fades along the lane\n', style: 'jazz'), 'Neon fades along the lane');
    expect(deriveTitle(lyrics: '[Intro]\n. . .\n', style: 'cinematic dark jazz, trombone'), 'Cinematic dark jazz');
    expect(deriveTitle(lyrics: 'la la la', style: 'ambient drones', instrumental: true), 'Ambient drones');
    expect(deriveTitle(lyrics: '', style: ''), isNull);
    expect(deriveTitle(lyrics: 'A very long first line that keeps going on and on and on', style: '')!.length <= 33, isTrue);
  });
}
