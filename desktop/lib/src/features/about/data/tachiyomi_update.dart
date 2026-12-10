import 'dart:convert';
import 'dart:io';

import 'package:flutter/foundation.dart';
import 'package:http/http.dart' as http;
import 'package:path/path.dart' as p;
import 'package:pub_semver/pub_semver.dart';
import 'package:shared_preferences/shared_preferences.dart';
import 'package:window_manager/window_manager.dart';

import 'app_update.dart';

const _repository = 'zhemulz/tachiyomi-cross-sync';
const _automaticKey = 'tachiyomi_automatic_update';
const _lastCheckKey = 'tachiyomi_automatic_update_last_check';
final _tag = RegExp(r'^v\d{1,5}\.\d{1,5}\.\d{1,5}$');

bool get tachiyomiUpdateSupported =>
    !kIsWeb && kReleaseMode && Platform.isWindows;

bool automaticTachiyomiUpdate(SharedPreferences prefs) =>
    prefs.getBool(_automaticKey) ?? false;

Future<bool> setAutomaticTachiyomiUpdate(
  SharedPreferences prefs,
  bool enabled,
) => prefs.setBool(_automaticKey, enabled);

bool _checking = false;
Directory? _stagedUpdate;
bool _manualRestart = false;

Future<String?> updateTachiyomi(
  SharedPreferences prefs,
  String installedVersion, {
  required bool manual,
}) async {
  if (!tachiyomiUpdateSupported) return null;
  if (_checking) return manual ? '正在检查或下载更新' : null;
  final now = DateTime.now().millisecondsSinceEpoch;
  if (!manual) {
    if (!automaticTachiyomiUpdate(prefs)) return null;
    final elapsed = now - (prefs.getInt(_lastCheckKey) ?? 0);
    if (elapsed >= 0 && elapsed < const Duration(hours: 24).inMilliseconds) {
      return null;
    }
  }

  _checking = true;
  try {
    final release = await http
        .get(
          Uri.https('api.github.com', '/repos/$_repository/releases/latest'),
          headers: {'Accept': 'application/vnd.github+json'},
        )
        .timeout(const Duration(seconds: 30));
    if (release.statusCode != 200) throw const HttpException('无法读取 GitHub 发布');
    final data = jsonDecode(release.body) as Map<String, dynamic>;
    final tag = data['tag_name'];
    if (tag is! String || !_tag.hasMatch(tag)) {
      throw const FormatException('无效的发布版本');
    }
    final version = Version.parse(tag.substring(1));
    if (version <= Version.parse(installedVersion)) {
      if (!manual) await prefs.setInt(_lastCheckKey, now);
      return manual ? '当前已是最新版' : null;
    }
    final assetName = 'Tachiyomi-Sync-$tag-Windows-x64.zip';
    final expected =
        'https://github.com/$_repository/releases/download/$tag/$assetName';
    final assets = (data['assets'] as List).whereType<Map<String, dynamic>>();
    final asset = pickWindowsAsset(
      assets
          .where(
            (entry) =>
                entry['name'] == assetName &&
                entry['state'] == 'uploaded' &&
                entry['browser_download_url'] == expected,
          )
          .toList(),
    );
    if (asset == null) throw const FormatException('Windows 安装包不可用');
    final file = await AppUpdateDownloadTask().download(
      url: Uri.parse(expected),
      version: version.toString(),
      expectedSize: asset.size,
      expectedDigest: asset.digest!,
      dir: await appUpdateDir(),
      onProgress: (_, _) {},
    );
    _stagedUpdate = await stageWindowsUpdate(
      file,
      windowsInstallDir(),
      asset.digest!,
    );
    if (_stagedUpdate == null) throw StateError('安装包暂存失败');
    if (!manual) {
      await prefs.setInt(_lastCheckKey, now);
      return null;
    }
    _manualRestart = true;
    await windowManager.close();
    return '安装将在应用退出后进行';
  } catch (_) {
    return manual ? '更新失败，请检查网络、磁盘空间和安装目录权限' : null;
  } finally {
    _checking = false;
  }
}

Future<void> finishTachiyomiUpdateOnClose(SharedPreferences prefs) async {
  final staged = _stagedUpdate;
  if (staged == null || (!_manualRestart && !automaticTachiyomiUpdate(prefs)))
    return;
  final executable = p.join(staged.path, 'Tachiyomi.exe');
  if (!await File(executable).exists()) return;
  await Process.start(
    executable,
    ['--finish-update', if (!_manualRestart) '--no-restart'],
    mode: ProcessStartMode.detached,
    workingDirectory: staged.path,
  );
}
