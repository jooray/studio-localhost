import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

/// Licences of the native code inside the app packages (the Licences page in About lists the
/// Dart packages on its own): yue2.cpp and its ggml, and ACE Music's programs with llama.cpp.
void registerNativeLicences() {
  const entries = {
    'yue2.cpp': 'yue2.cpp.txt',
    'ggml': 'ggml.txt',
    'acemusic (ACE Music V1 Flash engine)': 'acemusic.txt',
    'acestep.cpp': 'acestep.cpp.txt',
    'llama.cpp': 'llama.cpp.txt',
    'py3langid (language identification model, Android)': 'py3langid.txt',
  };
  LicenseRegistry.addLicense(() async* {
    for (final e in entries.entries) {
      final text = await rootBundle.loadString('assets/licenses/${e.value}');
      yield LicenseEntryWithLineBreaks([e.key], text);
    }
  });
}
