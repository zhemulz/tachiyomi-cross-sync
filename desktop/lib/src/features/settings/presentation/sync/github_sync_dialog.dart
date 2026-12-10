import 'dart:async';

import 'package:hooks_riverpod/hooks_riverpod.dart';
import 'package:material_ui/material_ui.dart';
import 'package:url_launcher/url_launcher.dart';

import '../../../browse_center/data/extension_store_repository/extension_store_repository.dart';
import '../../../browse_center/presentation/extension/controller/extension_controller.dart';
import '../../../../utils/desktop/managed_suwayomi.dart';
import '../server/widget/client/server_port_tile/server_port_tile.dart';
import '../server/widget/client/server_url_tile/server_url_tile.dart';

class GitHubSyncDialog extends ConsumerStatefulWidget {
  const GitHubSyncDialog({super.key});

  @override
  ConsumerState<GitHubSyncDialog> createState() => _GitHubSyncDialogState();
}

class _GitHubSyncDialogState extends ConsumerState<GitHubSyncDialog> {
  final _repository = TextEditingController();
  final _token = TextEditingController();
  var _busy = false;
  var _periodic = false;

  Future<void> _changeFrequency(bool enabled) async {
    try {
      await setManagedSyncFrequency(enabled);
      if (mounted) setState(() => _periodic = enabled);
    } catch (_) {
      if (mounted) setState(() => _status = '无法保存同步频率');
    }
  }

  Future<void> _confirmSyncAction({required bool reset}) async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (dialogContext) => AlertDialog(
        title: Text(reset ? '清除本机同步缓存？' : '安装同步来的插件？'),
        content: Text(
          reset
              ? '仅重置此设备的合并记录和插件清单缓存。书架、进度、下载和 GitHub 数据保留。'
              : '将尝试添加同步来的仓库，并安装其中可用的插件。请先确认来源可信。',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(dialogContext).pop(false),
            child: const Text('取消'),
          ),
          TextButton(
            onPressed: () => Navigator.of(dialogContext).pop(true),
            child: const Text('确认'),
          ),
        ],
      ),
    );
    if (confirmed != true || !mounted) return;
    setState(() => _busy = true);
    try {
      final ok = reset
          ? await clearManagedGitHubSyncCache()
          : await installManagedGitHubExtensions();
      if (!mounted) return;
      if (!reset) {
        ref.invalidate(extensionProvider);
        ref.invalidate(extensionStoreListProvider);
      }
      await _loadInventory();
      if (mounted) {
        setState(
          () => _status = ok
              ? (reset ? '本机同步缓存已清除' : '已安装可用插件')
              : '操作未全部完成，请检查同步状态与插件来源',
        );
      }
    } catch (_) {
      if (mounted) setState(() => _status = '操作失败，请稍后重试');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  var _configured = false;
  var _replacingToken = false;
  String? _savedRepository;
  var _readingSyncStatus = false;
  var _statusUnavailable = false;
  Timer? _syncStatusTimer;
  ManagedSyncStatus? _syncStatus;
  String? _status;
  List<String> _pendingRepositories = [];
  List<String> _pendingPackages = [];
  List<String> _excludedPackages = [];

  Future<void> _changeExtensionExclusions(
    List<String> names,
    bool excluded,
  ) async {
    setState(() => _busy = true);
    try {
      final saved = await setManagedGitHubExtensionExclusions(
        names,
        excluded: excluded,
      );
      if (!saved) throw StateError('同步进行中');
      await _loadInventory();
      if (mounted) setState(() => _status = excluded ? '已移出同步清单' : '已恢复到同步清单');
    } catch (_) {
      if (mounted) setState(() => _status = '无法更改清单，请稍后重试');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  void initState() {
    super.initState();
    unawaited(_load());
    _syncStatusTimer = Timer.periodic(
      const Duration(seconds: 1),
      (_) => unawaited(_refreshSyncStatus()),
    );
  }

  Future<void> _load() async {
    try {
      final periodic = await readManagedSyncFrequency();
      if (mounted) setState(() => _periodic = periodic);
      final stored = await readManagedGitHubRepository();
      if (mounted && stored != null) {
        setState(() {
          _configured = true;
          _savedRepository = stored;
          if (_repository.text.isEmpty) _repository.text = stored;
        });
        if (managedSuwayomiRunning) {
          await _refreshSyncStatus();
          await _loadInventory();
        }
      }
    } catch (_) {
      if (mounted) setState(() => _status = '无法读取 Windows 凭据');
    }
  }

  Future<void> _refreshSyncStatus() async {
    if (!_configured || _busy || _readingSyncStatus) return;
    if (!managedSuwayomiRunning) {
      if (!_statusUnavailable) setState(() => _statusUnavailable = true);
      return;
    }
    _readingSyncStatus = true;
    try {
      final next = await readManagedGitHubSyncStatus();
      if (!mounted || _busy) return;
      final previous = _syncStatus;
      if (_statusUnavailable ||
          previous?.state != next?.state ||
          previous?.startedAt != next?.startedAt ||
          previous?.error != next?.error) {
        setState(() {
          _syncStatus = next;
          _statusUnavailable = false;
        });
      }
      if (next?.state == 'SUCCESS' &&
          previous != null &&
          (previous.running || previous.startedAt != next?.startedAt)) {
        ref.invalidate(extensionProvider);
        ref.invalidate(extensionStoreListProvider);
        await _loadInventory();
      }
    } catch (_) {
      if (mounted && !_busy && !_statusUnavailable) {
        setState(() => _statusUnavailable = true);
      }
    } finally {
      _readingSyncStatus = false;
    }
  }

  bool get _syncing => !_statusUnavailable && _syncStatus?.running == true;

  String? get _syncMessage {
    if (_statusUnavailable) return '暂时无法读取同步状态';
    return switch (_syncStatus?.state) {
      null => null,
      'STARTED' || 'CREATING_BACKUP' => '正在整理本机书架…',
      'DOWNLOADING' => '正在读取 GitHub 书架…',
      'MERGING' => '正在合并两端数据…',
      'UPLOADING' => '正在将变更上传到 GitHub…',
      'RESTORING' => '正在更新本机书架…',
      'SYNCING_EXTENSIONS' => '正在同步插件和仓库清单…',
      'SUCCESS' => _syncStatus?.error == null ? '上次同步成功' : '书架已同步，插件清单将在下次同步重试',
      'ERROR' => _syncErrorMessage(_syncStatus?.error ?? ''),
      _ => '正在同步…',
    };
  }

  String _syncErrorMessage(String error) => switch (error) {
    _ when error.contains('HTTP 401') => '同步失败，GitHub 未接受令牌',
    _ when error.contains('HTTP 403') => '同步失败，请检查仓库令牌权限',
    _ when error.contains('HTTP 404') => '同步失败，请检查仓库、分支和授权',
    _ when error.contains('conflicted on three writes') => '同步遇到并发修改，请稍后重试',
    _ when error.contains('Cannot apply GitHub sync snapshot') =>
      '同步失败，无法更新本机书架',
    _
        when error.contains('TimeoutException') ||
            error.contains('UnknownHostException') =>
      '同步失败，请检查 GitHub 网络连接',
    _ => '同步失败，请稍后重试',
  };

  Future<void> _loadInventory() async {
    try {
      final pending = await readManagedMissingExtensions();
      if (!mounted) return;
      setState(() {
        _pendingRepositories = pending['repositories'] ?? [];
        _pendingPackages = pending['packages'] ?? [];
        _excludedPackages = pending['excludedPackages'] ?? [];
      });
    } catch (_) {
      if (mounted) setState(() => _status = '暂时无法读取插件清单');
    }
  }

  Future<void> _addRepository(String url) async {
    setState(() => _busy = true);
    try {
      await addManagedSyncedRepository(url);
      await _loadInventory();
    } catch (_) {
      if (mounted) setState(() => _status = '添加插件仓库失败');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  void dispose() {
    _syncStatusTimer?.cancel();
    _repository.dispose();
    _token.dispose();
    super.dispose();
  }

  Future<void> _openGitHub(String path) async {
    try {
      if (await launchUrl(
        Uri.https('github.com', path),
        mode: LaunchMode.externalApplication,
      ))
        return;
    } catch (_) {}
    if (mounted) setState(() => _status = '无法打开 GitHub');
  }

  String get _repositoryName {
    final input = _repository.text.trim();
    final url = Uri.tryParse(input);
    return url?.host == 'github.com' && url?.scheme == 'https'
        ? url!.pathSegments.where((part) => part.isNotEmpty).join('/')
        : input;
  }

  bool get _usesSavedRepository =>
      _savedRepository?.toLowerCase() == _repositoryName.toLowerCase();

  Future<void> _run({required bool save}) async {
    final repository = _repositoryName;
    final token = _token.text.trim();
    final validRepository = RegExp(r'^[\w.-]+/[\w.-]+$').hasMatch(repository);
    if (save && (!validRepository || token.isEmpty)) {
      setState(() => _status = '请填写用户名/仓库名和访问令牌');
      return;
    }
    final external = ref.read(serverExternalUrlProvider.notifier);
    final lan = ref.read(serverLanUrlProvider.notifier);
    setState(() {
      _busy = true;
      _status = save ? '正在保存同步设置…' : '正在启动同步…';
    });
    try {
      if (save) {
        await saveManagedGitHub(repository, token);
        if (!mounted) return;
        setState(() {
          _configured = true;
          _savedRepository = repository;
          _replacingToken = false;
          _token.clear();
          _syncStatus = null;
        });
        ref
            .read(serverPortToggleProvider.notifier)
            .updateWithPreviousState((_) => false);
        lan.update(null);
        await external.update(managedSuwayomiAddress);
      } else {
        await ensureManagedSuwayomiStarted();
      }
      await syncManagedGitHub();
      if (!mounted) return;
      setState(() {
        _configured = true;
        _token.clear();
        _status = null;
      });
    } catch (_) {
      if (mounted) {
        setState(() {
          _status = save ? '连接失败，请检查私有仓库和令牌' : '未能启动同步，请稍后重试';
        });
      }
    } finally {
      if (mounted) {
        setState(() => _busy = false);
        await _refreshSyncStatus();
      }
    }
  }

  @override
  Widget build(BuildContext context) => PopScope(
    canPop: !_busy,
    child: AlertDialog(
      title: const Text('GitHub 同步'),
      content: SingleChildScrollView(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            const Text('选择私有仓库，并给令牌分配该仓库的 Contents 读写权限。'),
            if ((_busy ? _status ?? _syncMessage : _syncMessage)
                case final message?)
              Semantics(liveRegion: true, child: Text(message)),
            if (_busy || _syncing)
              const Padding(
                padding: EdgeInsets.only(top: 8),
                child: LinearProgressIndicator(),
              ),
            Wrap(
              children: [
                TextButton(
                  onPressed: _busy ? null : () => _openGitHub('/new'),
                  child: const Text('新建仓库'),
                ),
                TextButton(
                  onPressed: _busy
                      ? null
                      : () =>
                            _openGitHub('/settings/personal-access-tokens/new'),
                  child: const Text('创建令牌'),
                ),
              ],
            ),
            TextField(
              controller: _repository,
              enabled: !_busy,
              onChanged: (_) => setState(() {}),
              decoration: const InputDecoration(labelText: '仓库链接或用户名/仓库名'),
            ),
            if (_usesSavedRepository && !_replacingToken)
              Row(
                children: [
                  const Expanded(child: Text('GitHub 令牌已保存')),
                  TextButton(
                    onPressed: _busy
                        ? null
                        : () => setState(() => _replacingToken = true),
                    child: const Text('更换令牌'),
                  ),
                ],
              )
            else
              TextField(
                controller: _token,
                enabled: !_busy,
                obscureText: true,
                decoration: const InputDecoration(labelText: '访问令牌'),
              ),
            if (_configured && managedSuwayomiRunning)
              TextButton(
                onPressed: _busy ? null : _loadInventory,
                child: const Text('刷新插件清单'),
              ),
            for (final url in _pendingRepositories) ...[
              Text(url),
              TextButton(
                onPressed: _busy ? null : () => _addRepository(url),
                child: const Text('添加同步来的仓库'),
              ),
            ],
            if (_configured)
              Wrap(
                children: [
                  TextButton(
                    onPressed: _busy
                        ? null
                        : () => _changeFrequency(!_periodic),
                    child: Text(_periodic ? '同步频率：启动时及每 12 小时' : '同步频率：仅启动时'),
                  ),
                  TextButton(
                    onPressed: _busy || _syncing || !managedSuwayomiRunning
                        ? null
                        : () => _confirmSyncAction(reset: true),
                    child: const Text('清除本机同步缓存'),
                  ),
                ],
              ),
            if (_pendingPackages.isNotEmpty || _pendingRepositories.isNotEmpty)
              TextButton(
                onPressed: _busy || _syncing
                    ? null
                    : () => _confirmSyncAction(reset: false),
                child: const Text('一键安装同步插件'),
              ),
            if (_pendingPackages.isNotEmpty) const Text('同步来的未安装插件：'),
            if (_pendingPackages.isNotEmpty)
              TextButton(
                onPressed: _busy || _syncing
                    ? null
                    : () => _changeExtensionExclusions(_pendingPackages, true),
                child: const Text('全部移出同步清单'),
              ),
            for (final name in _pendingPackages)
              ListTile(
                title: Text(name),
                trailing: TextButton(
                  onPressed: _busy || _syncing
                      ? null
                      : () => _changeExtensionExclusions([name], true),
                  child: const Text('移除'),
                ),
              ),
            if (_excludedPackages.isNotEmpty)
              TextButton(
                onPressed: _busy || _syncing
                    ? null
                    : () =>
                          _changeExtensionExclusions(_excludedPackages, false),
                child: Text('恢复已移除的插件（${_excludedPackages.length}）'),
              ),
            if ((!_busy ? _status : null) case final message?)
              Semantics(liveRegion: true, child: Text(message)),
          ],
        ),
      ),
      actions: [
        TextButton(
          onPressed: !_configured || !_usesSavedRepository || _busy || _syncing
              ? null
              : () => _run(save: false),
          child: const Text('立即同步'),
        ),
        TextButton(
          onPressed: _busy ? null : () => Navigator.of(context).pop(),
          child: const Text('关闭'),
        ),
        if (!_usesSavedRepository || _replacingToken)
          FilledButton(
            onPressed: _busy || _syncing ? null : () => _run(save: true),
            child: const Text('保存并同步'),
          ),
      ],
    ),
  );
}
