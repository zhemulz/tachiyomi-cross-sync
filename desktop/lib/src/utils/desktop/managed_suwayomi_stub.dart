import 'package:shared_preferences/shared_preferences.dart';

import 'managed_sync_status.dart';

bool get managedSuwayomiSupported => false;
const managedSuwayomiAddress = 'http://127.0.0.1:4568';
bool get managedSuwayomiRunning => false;
Future<void> startManagedSuwayomiIfSelected(SharedPreferences prefs) async {}
Future<void> ensureManagedSuwayomiStarted({bool syncOnStartup = false}) async {}
Future<void> stopManagedSuwayomi() async {}
Future<String?> readManagedGitHubRepository() async => null;
Future<void> saveManagedGitHub(String repository, String token) async {}
Future<void> syncManagedGitHub() async {}
Future<ManagedSyncStatus?> readManagedGitHubSyncStatus() async => null;
Future<Map<String, List<String>>> readManagedMissingExtensions() async => {};
Future<void> addManagedSyncedRepository(String url) async {}
Future<bool> readManagedSyncFrequency() async => false;
Future<void> setManagedSyncFrequency(bool enabled) async {}
Future<bool> clearManagedGitHubSyncCache() async => false;
Future<bool> installManagedGitHubExtensions() async => false;

Future<bool> setManagedGitHubExtensionExclusions(
  List<String> names, {
  required bool excluded,
}) async => false;
