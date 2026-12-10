import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:path/path.dart' as p;
import 'package:path_provider/path_provider.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../../constants/db_keys.dart';
import 'managed_sync_status.dart';

const managedSuwayomiAddress = 'http://127.0.0.1:4568';
const _address = managedSuwayomiAddress;
const _credential = 'managed_suwayomi_github';
const _vault = FlutterSecureStorage();
Process? _server;
Future<void>? _starting;
Timer? _scheduledSync;
const _periodicSetting = 'managed_github_sync_every_12_hours';

Future<bool> readManagedSyncFrequency() async =>
    (await SharedPreferences.getInstance()).getBool(_periodicSetting) ?? false;

Future<void> setManagedSyncFrequency(bool enabled) async {
  final prefs = await SharedPreferences.getInstance();
  if (!await prefs.setBool(_periodicSetting, enabled)) {
    throw StateError('无法保存同步频率');
  }
  _scheduleManagedSync(enabled);
}

void _scheduleManagedSync(bool enabled) {
  _scheduledSync?.cancel();
  _scheduledSync = enabled
      ? Timer.periodic(const Duration(hours: 12), (_) async {
          if (!managedSuwayomiRunning) return;
          try {
            if (await readManagedGitHubRepository() != null) {
              await syncManagedGitHub();
            }
          } catch (_) {
            // Keep the periodic schedule after a temporary local failure.
          }
        })
      : null;
}

Future<bool> clearManagedGitHubSyncCache() async =>
    (await _graphql(
      'mutation { clearGitHubSyncCache }',
    ))['clearGitHubSyncCache'] ==
    true;

Future<bool> installManagedGitHubExtensions() async =>
    (await _graphql(
      'mutation { installPendingGitHubExtensions }',
      null,
      const Duration(minutes: 5),
    ))['installPendingGitHubExtensions'] ==
    true;

String get _bundle =>
    p.join(p.dirname(Platform.resolvedExecutable), 'suwayomi');
String get _jar => p.join(_bundle, 'Suwayomi-Server.jar');
String get _java => p.join(_bundle, 'java21', 'bin', 'javaw.exe');
bool get managedSuwayomiSupported =>
    Platform.isWindows && File(_jar).existsSync() && File(_java).existsSync();
bool get managedSuwayomiRunning => _server != null;

Future<Map<String, String>> _readCredentials() async {
  final stored = await _vault.read(key: _credential);
  return stored == null
      ? <String, String>{}
      : Map<String, String>.from(jsonDecode(stored) as Map);
}

Future<String?> readManagedGitHubRepository() async =>
    (await _readCredentials())['MIHON_GITHUB_REPOSITORY'];

Future<void> startManagedSuwayomiIfSelected(SharedPreferences prefs) async {
  if (!managedSuwayomiSupported) return;
  await prefs.remove(DBKeys.serverLanUrl.name);
  await prefs.setBool(DBKeys.serverPortToggle.name, false);
  await prefs.setInt(DBKeys.serverPort.name, 4568);
  await prefs.setString(DBKeys.serverExternalUrl.name, _address);
  await prefs.setString(DBKeys.serverUrl.name, _address);
  await ensureManagedSuwayomiStarted(syncOnStartup: true);
  _scheduleManagedSync(await readManagedSyncFrequency());
}

Future<void> ensureManagedSuwayomiStarted({bool syncOnStartup = false}) async {
  if (_starting case final pending?) return pending;
  if (_server != null || !managedSuwayomiSupported) return;
  final starting = _readCredentials().then(
    (credentials) => _start(credentials, syncOnStartup: syncOnStartup),
  );
  _starting = starting;
  try {
    await starting;
  } finally {
    if (identical(_starting, starting)) _starting = null;
  }
}

Future<void> _start(
  Map<String, String> credentials, {
  bool syncOnStartup = false,
}) async {
  try {
    final listener = await Socket.connect('127.0.0.1', 4568);
    listener.destroy();
    throw StateError('端口 4568 已被占用');
  } on SocketException {
    // No listener is expected until Suwayomi has started.
  }
  final support = await getApplicationSupportDirectory();
  final data = await Directory(p.join(support.path, 'suwayomi'))
      .create(recursive: true);
  final process = await Process.start(
    _java,
    [
      '-Djava.net.useSystemProxies=true',
      '-Dsuwayomi.tachidesk.config.server.rootDir=${data.path}',
      '-Dsuwayomi.tachidesk.config.server.ip=127.0.0.1',
      '-Dsuwayomi.tachidesk.config.server.port=4568',
      '-Dsuwayomi.tachidesk.config.server.initialOpenInBrowserEnabled=false',
      '-Dsuwayomi.tachidesk.config.server.systemTrayEnabled=false',
      '-Dsuwayomi.tachidesk.config.server.webUIEnabled=false',
      '-Dtsumiru.managedSuwayomi=true',
      '-Dtsumiru.syncOnStartup=$syncOnStartup',
      '-jar',
      _jar,
    ],
    environment: {
      'MIHON_GITHUB_REPOSITORY': '',
      'MIHON_GITHUB_TOKEN': '',
      'MIHON_GITHUB_BRANCH': '',
      ...credentials,
    },
    workingDirectory: _bundle,
  );
  _server = process;
  unawaited(process.stdout.drain<void>());
  unawaited(process.stderr.drain<void>());
  unawaited(
    process.exitCode.then((_) {
      if (identical(_server, process)) _server = null;
    }),
  );
  try {
    final wait = Stopwatch()..start();
    while (identical(_server, process) &&
        wait.elapsed < const Duration(seconds: 60)) {
      try {
        await _graphql('{ __typename }');
        return;
      } on Exception {
        await Future<void>.delayed(const Duration(milliseconds: 350));
      }
    }
    throw StateError('内置服务启动失败');
  } catch (_) {
    await stopManagedSuwayomi();
    rethrow;
  }
}

Future<void> stopManagedSuwayomi() async {
  final process = _server;
  _server = null;
  if (process == null) return;
  try {
    await process.stdin.close().timeout(const Duration(seconds: 2));
    await process.exitCode.timeout(const Duration(seconds: 8));
  } on Exception {
    process.kill();
    await process.exitCode;
  }
}

Future<void> saveManagedGitHub(String repository, String token) async {
  final branch = await _privateRepositoryBranch(repository, token);
  final previous = await _readCredentials();
  final settings = {
    'MIHON_GITHUB_REPOSITORY': repository,
    'MIHON_GITHUB_TOKEN': token,
    'MIHON_GITHUB_BRANCH': branch,
  };
  await stopManagedSuwayomi();
  try {
    await _start(settings);
    await _vault.write(key: _credential, value: jsonEncode(settings));
  } catch (_) {
    await stopManagedSuwayomi();
    await _start(previous);
    rethrow;
  }
}

Future<void> syncManagedGitHub() async {
  final reply = await _graphql('mutation { startSync(input: {}) { result } }');
  final result = (reply['startSync'] as Map?)?['result'];
  if (result != 'SUCCESS' && result != 'SYNC_IN_PROGRESS') {
    throw StateError('同步未启动');
  }
}

Future<ManagedSyncStatus?> readManagedGitHubSyncStatus() async {
  final response = await _graphql(
    '{ lastSyncStatus { state startDate errorMessage } }',
  );
  final status = response['lastSyncStatus'] as Map?;
  if (status == null) return null;
  return ManagedSyncStatus(
    state: status['state'] as String,
    startedAt: status['startDate'] as String,
    error: status['errorMessage'] as String?,
  );
}

Future<Map<String, List<String>>> readManagedMissingExtensions() async {
  final result = await _graphql(
    '{ pendingGitHubExtensions { repositories packages excludedPackages } }',
  );
  final pending = result['pendingGitHubExtensions'] as Map?;
  return {
    'repositories': List<String>.from(pending?['repositories'] as List? ?? []),
    'packages': List<String>.from(pending?['packages'] as List? ?? []),
    'excludedPackages': List<String>.from(
      pending?['excludedPackages'] as List? ?? [],
    ),
  };
}

Future<bool> setManagedGitHubExtensionExclusions(
  List<String> names, {
  required bool excluded,
}) async {
  final result = await _graphql(
    r'mutation($input: ExtensionExclusionsInput!) { setGitHubExtensionExclusions(input: $input) }',
    {
      'input': {'names': names, 'excluded': excluded},
    },
    const Duration(seconds: 90),
  );
  return result['setGitHubExtensionExclusions'] == true;
}

Future<void> addManagedSyncedRepository(String url) async {
  await _graphql(
    r'mutation($url:String!) { addExtensionStore(input:{indexUrl:$url}) { __typename } }',
    {'url': url},
    const Duration(seconds: 30),
  );
}

Future<String> _privateRepositoryBranch(String repository, String token) async {
  final client = HttpClient()..connectionTimeout = const Duration(seconds: 8);
  try {
    final request = await client.getUrl(
      Uri(
        scheme: 'https',
        host: 'api.github.com',
        pathSegments: ['repos', ...repository.split('/')],
      ),
    );
    request.followRedirects = false;
    request.headers.set('Authorization', 'Bearer $token');
    request.headers.set('Accept', 'application/vnd.github+json');
    final response = await request.close().timeout(const Duration(seconds: 12));
    if (response.statusCode != 200) {
      throw const HttpException('请检查仓库名称和令牌权限');
    }
    final body = await utf8.decoder
        .bind(response)
        .join()
        .timeout(const Duration(seconds: 12));
    final repositoryInfo = jsonDecode(body) as Map;
    if (repositoryInfo['private'] != true) {
      throw const HttpException('请选择私有仓库');
    }
    return repositoryInfo['default_branch'] as String;
  } finally {
    client.close(force: true);
  }
}

Future<Map> _graphql(
  String query, [
  Map<String, Object>? variables,
  Duration timeout = const Duration(seconds: 2),
]) async {
  final client = HttpClient()..connectionTimeout = const Duration(seconds: 1);
  try {
    final request = await client.postUrl(Uri.parse('$_address/api/graphql'));
    request.headers.contentType = ContentType.json;
    request.write(
      jsonEncode({
        'query': query,
        if (variables != null) 'variables': variables,
      }),
    );
    final response = await request.close().timeout(timeout);
    final body = await utf8.decoder.bind(response).join().timeout(timeout);
    final decoded = jsonDecode(body) as Map;
    if (response.statusCode != 200 || decoded['errors'] != null) {
      throw const HttpException('内置服务请求失败');
    }
    return decoded['data'] as Map;
  } finally {
    client.close(force: true);
  }
}
