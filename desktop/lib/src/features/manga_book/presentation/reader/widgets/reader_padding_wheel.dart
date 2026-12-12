import 'dart:async';

import 'package:flutter/gestures.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_hooks/flutter_hooks.dart';
import 'package:shared_preferences/shared_preferences.dart';

ValueNotifier<double> useReaderPadding(
  SharedPreferences preferences, String source, int id, double fallback,
) {
  final key = 'reader.padding.$source.$id';
  final value = useMemoized(
    () => ValueNotifier((preferences.getDouble(key) ?? fallback).clamp(0.0, 0.4).toDouble()),
    [preferences, key],
  );
  useEffect(() {
    void save() => unawaited(preferences.setDouble(key, value.value));
    value.addListener(save);
    return () {
      value.removeListener(save);
      value.dispose();
    };
  }, [value]);
  useListenable(value);
  return value;
}

// Hit-test before the reader's Scrollable, but below its controls.
class ReaderPaddingWheel extends StatelessWidget {
  const ReaderPaddingWheel({super.key, required this.padding});
  final ValueNotifier<double> padding;

  @override
  Widget build(BuildContext context) => Listener(
    behavior: HitTestBehavior.translucent,
    onPointerSignal: (event) {
      if (event is! PointerScrollEvent ||
          event.kind != PointerDeviceKind.mouse ||
          !HardwareKeyboard.instance.isAltPressed ||
          event.scrollDelta.dy == 0) return;
      GestureBinding.instance.pointerSignalResolver.register(event, (_) {
        final next = padding.value + event.scrollDelta.dy.sign * 0.01;
        padding.value = (next.clamp(0.0, 0.4) * 10000).round() / 10000;
        event.respond(allowPlatformDefault: false);
      });
    },
  );
}
