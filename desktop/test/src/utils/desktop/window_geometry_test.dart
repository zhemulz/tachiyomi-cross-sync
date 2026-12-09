import 'dart:ui';

import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';
import 'package:tsumiru/src/utils/desktop/window_geometry.dart';
import 'package:tsumiru/src/utils/desktop/window_geometry_store.dart';

void main() {
  const fallback = Size(1280, 720);
  const min = Size(800, 600);

  test('restores legacy numeric bounds and a newly saved geometry', () async {
    SharedPreferences.setMockInitialValues({
      'window.width': 1104,
      'window.height': 785.5,
      'window.maximized': true,
    });
    final prefs = await SharedPreferences.getInstance();
    expect(loadWindowGeometry(prefs).size, const Size(1104, 785.5));
    expect(loadWindowGeometry(prefs).maximized, isTrue);
    const dragged = Size(1324, 876);
    await saveWindowGeometry(prefs, const WindowGeometry(size: dragged));
    expect(loadWindowGeometry(prefs).size, dragged);
    expect(loadWindowGeometry(prefs).maximized, isFalse);
  });

  test(
    'corrupt saved sizes fall back instead of reaching the window layer',
    () {
      for (final bad in [
        const Size(double.nan, 700),
        const Size(1000, double.infinity),
        const Size(-100, 700),
        const Size(0, 0),
        const Size(100000, 700),
      ]) {
        expect(
          resolveRestoreSize(
            WindowGeometry(size: bad),
            fallback: fallback,
            min: min,
          ),
          fallback,
          reason: 'expected fallback for $bad',
        );
      }
    },
  );
}
