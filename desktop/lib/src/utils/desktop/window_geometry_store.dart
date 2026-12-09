// Copyright (c) 2026 Contributors to the Suwayomi project
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at http://mozilla.org/MPL/2.0/.

import 'dart:convert';
import 'dart:ui';

import 'package:shared_preferences/shared_preferences.dart';

import 'window_geometry.dart';

const _kWidth = 'window.width';
const _kHeight = 'window.height';
const _kMaximized = 'window.maximized';
const _kGeometry = 'window.geometry';

WindowGeometry loadWindowGeometry(SharedPreferences prefs) {
  final geometry = prefs.get(_kGeometry);
  if (geometry is String) {
    try {
      final decoded = jsonDecode(geometry);
      if (decoded case [final width, final height, final bool maximized]) {
        return WindowGeometry(
          size: _readSize(width, height),
          maximized: maximized,
        );
      }
    } on FormatException {
      // Fall back to the individual keys written by previous releases.
    }
  }
  return WindowGeometry(
    size: _readSize(prefs.get(_kWidth), prefs.get(_kHeight)),
    maximized: prefs.get(_kMaximized) == true,
  );
}

Size? _readSize(Object? width, Object? height) {
  if (width is! num || height is! num) return null;
  return Size(width.toDouble(), height.toDouble());
}

Future<void> saveWindowGeometry(
  SharedPreferences prefs,
  WindowGeometry g,
) async {
  await prefs.setString(
    _kGeometry,
    jsonEncode([g.size?.width, g.size?.height, g.maximized]),
  );
}
