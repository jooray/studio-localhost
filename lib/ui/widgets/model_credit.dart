import 'package:flutter/material.dart';
import 'package:url_launcher/url_launcher.dart';

import '../../core/models/registry.dart';
import '../theme.dart';

/// The credit a model's licence asks for (ACE Music: the words "ACE Music" linked to acemusic.ai
/// wherever music is made or played, and on About). Exactly the given text, never upper-cased,
/// at secondary-text size and contrast, opening the link in the system browser.
class ModelCredit extends StatelessWidget {
  const ModelCredit(this.model, {super.key, this.size = 12, this.prefix});

  final ModelSpec? model;
  final double size;

  /// Quiet words before the link ("Music by").
  final String? prefix;

  @override
  Widget build(BuildContext context) {
    final a = model?.attribution;
    if (a == null) return const SizedBox.shrink();
    final u = SleeveScale.of(context);
    final style = SleeveType.value(u, size: size, color: Sleeve.inkSoft);
    return Semantics(
      link: true,
      label: '${a.text}, opens ${a.url}',
      excludeSemantics: true,
      child: Tooltip(
        message: a.url,
        child: InkWell(
          onTap: () => launchUrl(Uri.parse(a.url), mode: LaunchMode.externalApplication),
          child: ConstrainedBox(
            // A touch target, while the words stay small.
            constraints: const BoxConstraints(minHeight: 32),
            child: Align(
              widthFactor: 1,
              child: Text.rich(
                TextSpan(children: [
                  if (prefix != null) TextSpan(text: '$prefix ', style: style.copyWith(color: Sleeve.inkMute)),
                  TextSpan(
                    text: a.text,
                    style: style.copyWith(decoration: TextDecoration.underline, decorationColor: Sleeve.inkMute),
                  ),
                ]),
                maxLines: 1,
                softWrap: false,
              ),
            ),
          ),
        ),
      ),
    );
  }
}
