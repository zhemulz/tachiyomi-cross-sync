// Copyright (c) 2026 Contributors to the Suwayomi project
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at http://mozilla.org/MPL/2.0/.

import 'package:flutter/gestures.dart';
import 'package:flutter/services.dart';
import 'package:flutter_hooks/flutter_hooks.dart';
import 'package:shared_preferences/shared_preferences.dart';
import 'package:tsumiru/src/features/manga_book/presentation/reader/widgets/reader_padding_wheel.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:tsumiru/src/features/manga_book/presentation/reader/utils/wheel_scroll.dart';
import 'package:tsumiru/src/features/manga_book/presentation/reader/widgets/mouse_wheel_speed.dart';

double? _target({
  double pixels = 500,
  double rawDelta = 53,
  bool reverse = false,
  double speed = 1.7,
  double minExtent = 0,
  double maxExtent = 10000,
  double? pendingTarget,
}) =>
    wheelScrollTarget(
      pixels: pixels,
      rawDelta: rawDelta,
      reverse: reverse,
      speed: speed,
      minExtent: minExtent,
      maxExtent: maxExtent,
      pendingTarget: pendingTarget,
    );

/// Drives a real Scrollable so the platform's own wheel handling and ours are
/// both in play — the composition is the thing that can break, not the maths.
Future<ScrollController> _pump(
  WidgetTester tester, {
  required double speed,
  bool reverse = false,
  Axis axis = Axis.vertical,
}) async {
  final controller = ScrollController();
  addTearDown(controller.dispose);
  // Tests pump two trees in a row; without clearing, the second inherits the
  // first one's scroll offset because the subtree shape is unchanged.
  await tester.pumpWidget(const SizedBox.shrink());
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: SizedBox(
          width: 400,
          height: 600,
          child: MouseWheelSpeed(
            speed: speed,
            axis: axis,
            reverse: reverse,
            positionOf: () =>
                controller.hasClients ? controller.position : null,
            child: ListView.builder(
              controller: controller,
              scrollDirection: axis,
              reverse: reverse,
              itemCount: 200,
              itemBuilder: (_, i) =>
                  SizedBox(width: 400, height: 200, child: Text('$i')),
            ),
          ),
        ),
      ),
    ),
  );
  return controller;
}

Future<void> _wheel(
  WidgetTester tester,
  Offset delta, {
  bool shift = false,
}) async {
  if (shift) await tester.sendKeyDownEvent(LogicalKeyboardKey.shiftLeft);
  final center = tester.getCenter(find.byType(ListView));
  final pointer = TestPointer(1, PointerDeviceKind.mouse);
  pointer.hover(center);
  await tester.sendEventToBinding(pointer.scroll(delta));
  await tester.pumpAndSettle();
  if (shift) await tester.sendKeyUpEvent(LogicalKeyboardKey.shiftLeft);
}

void main() {
  testWidgets('Alt wheel adjusts only padding and survives reopening', (tester) async {
    SharedPreferences.setMockInitialValues({});
    final prefs = await SharedPreferences.getInstance();
    late ValueNotifier<double> value;
    final controller = ScrollController();
    addTearDown(controller.dispose);
    Future<void> open(int id) => tester.pumpWidget(MaterialApp(
      home: HookBuilder(builder: (context) {
        value = useReaderPadding(prefs, 'source', id, 0.1);
        return Stack(children: [
          MouseWheelSpeed(speed: 1, axis: Axis.vertical, reverse: false,
            positionOf: () => controller.position,
            child: ListView(controller: controller, children: const [SizedBox(height: 3000)])),
          Positioned.fill(child: ReaderPaddingWheel(padding: value)),
        ]);
      }),
    ));
    await open(1);
    value.value = 0.2;
    await tester.sendKeyDownEvent(LogicalKeyboardKey.altLeft);
    await _wheel(tester, const Offset(0, 53));
    expect(value.value, 0.21);
    expect(controller.offset, 0);
    await _wheel(tester, const Offset(0, -53));
    expect(value.value, 0.2);
    await tester.sendKeyUpEvent(LogicalKeyboardKey.altLeft);
    await tester.pumpWidget(const SizedBox.shrink());
    await prefs.reload();
    await open(1);
    expect(value.value, 0.2);
    await open(2);
    expect(value.value, 0.1);
  });

  testWidgets('reversing cancels remaining forward travel', (tester) async {
    final controller = await _pump(tester, speed: 1);
    controller.jumpTo(500);
    final pointer = TestPointer(1, PointerDeviceKind.mouse)
      ..hover(tester.getCenter(find.byType(ListView)));
    await tester.sendEventToBinding(pointer.scroll(const Offset(0, 150)));
    await tester.pump(const Duration(milliseconds: 16));
    final before = controller.offset;
    await tester.sendEventToBinding(pointer.scroll(const Offset(0, -53)));
    await tester.pump(const Duration(milliseconds: 16));
    expect(controller.offset, lessThan(before));
    await tester.pumpAndSettle();
    expect(controller.offset, closeTo(before - 53, 0.01));
  });

  test('notches during a glide stack onto the pending target', () {
    final first = _target(pixels: 500, speed: 1.7);
    final second = _target(pixels: 520, pendingTarget: first, speed: 1.7);
    expect(second, closeTo(500 + 53 * 1.7 * 2, 0.001));
    expect(
      _target(pixels: 9000, pendingTarget: 9950, speed: 4, maxExtent: 10000),
      10000,
    );
  });

  testWidgets('a burst of small wheel events moves smoothly, without jumps', (
    tester,
  ) async {
    final controller = await _pump(tester, speed: 1.7);
    final position = controller.position;
    final center = tester.getCenter(find.byType(ListView));
    final pointer = TestPointer(1, PointerDeviceKind.mouse);
    pointer.hover(center);

    final samples = <double>[position.pixels];
    for (var i = 0; i < 10; i++) {
      await tester.sendEventToBinding(pointer.scroll(const Offset(0, 8)));
      await tester.pump(const Duration(milliseconds: 16));
      samples.add(position.pixels);
    }
    final atRelease = samples.last;
    // Ten 16 ms inputs should leave about half the travel for the glide.
    expect(atRelease / 136, inInclusiveRange(0.46, 0.54));
    for (var i = 0; i < 40 && (position.pixels - 136).abs() > 0.0001; i++) {
      await tester.pump(const Duration(milliseconds: 16));
      samples.add(position.pixels);
    }
    expect(samples.last, greaterThan(atRelease));

    for (var i = 1; i < samples.length; i++) {
      expect(
        samples[i],
        greaterThan(samples[i - 1]),
        reason: 'frame $i stalled or went backwards: $samples',
      );
    }
    final total = samples.last - samples.first;
    expect(total, closeTo(10 * 8 * 1.7, 0.5));
    final largestStep = [
      for (var i = 1; i < samples.length; i++) samples[i] - samples[i - 1],
    ].reduce((a, b) => a > b ? a : b);
    expect(
      largestStep,
      lessThan(total * 0.4),
      reason: 'one frame covered too much of the move: $samples',
    );
  });

  testWidgets('Shift plus vertical wheel scrolls a horizontal strip', (
    tester,
  ) async {
    final plain = await _pump(tester, speed: 1, axis: Axis.horizontal);
    await _wheel(tester, const Offset(0, 53), shift: true);
    final base = plain.position.pixels;
    expect(base, greaterThan(0), reason: 'the platform did not scroll at all');

    final scaled = await _pump(tester, speed: 1.7, axis: Axis.horizontal);
    await _wheel(tester, const Offset(0, 53), shift: true);
    expect(scaled.position.pixels, closeTo(base * 1.7, 0.5));
  });

  testWidgets('plain vertical wheel scrolls horizontal LTR and RTL strips', (
    tester,
  ) async {
    for (final reverse in [false, true]) {
      final controller = await _pump(
        tester,
        speed: 1.7,
        axis: Axis.horizontal,
        reverse: reverse,
      );
      await _wheel(tester, const Offset(0, 53));
      expect(controller.position.pixels, closeTo(53 * 1.7, 0.5));
      await _wheel(tester, const Offset(0, -53));
      expect(controller.position.pixels, closeTo(0, 0.5));
    }

    final rtl = await _pump(
      tester,
      speed: 1.7,
      axis: Axis.horizontal,
      reverse: true,
    );
    await _wheel(tester, const Offset(-53, 0));
    expect(rtl.position.pixels, closeTo(53 * 1.7, 0.5));
    await _wheel(tester, const Offset(2, 53));
    expect(rtl.position.pixels, closeTo(53 * 1.7 * 2, 0.5));
  });
}
