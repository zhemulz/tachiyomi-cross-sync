import 'package:file_picker/file_picker.dart';
import 'package:flutter_hooks/flutter_hooks.dart';
import 'package:hooks_riverpod/hooks_riverpod.dart';
import 'package:material_ui/material_ui.dart';

import '../../../../constants/app_constants.dart';
import '../../../../graphql/__generated__/schema.graphql.dart';
import '../../../../utils/extensions/custom_extensions.dart';
import '../../../../utils/misc/app_utils.dart';
import '../../../../utils/misc/toast/toast.dart';
import '../../../../utils/motion/reduce_motion.dart';
import '../../../../utils/webui_meta/webui_meta_codec.dart';
import '../../../../utils/webui_meta/webui_settings.dart';
import '../../../../widgets/desktop/desktop_top_bar.dart';
import '../../../../widgets/emoticons.dart';
import '../../../../widgets/input_popup/domain/settings_prop_type.dart';
import '../../../../widgets/input_popup/settings_prop_tile.dart';
import '../../../../widgets/shell/detail_navigation_shell_screen.dart';
import '../../../../widgets/touch_tab_pager.dart';
import '../../../account/data/account_providers.dart';
import '../../../library/domain/category/category_model.dart';
import '../../../library/presentation/category/controller/edit_category_controller.dart';
import '../../../offline/presentation/offline_settings_screen.dart';
import '../../controller/server_controller.dart';
import '../../data/user_settings.dart';
import '../../domain/settings/settings.dart';
import '../../search/settings_search_registry.dart';
import '../../widgets/settings_group_card/settings_group_card.dart';
import 'data/delete_chapters_settings_repository.dart';
import 'data/downloads_settings_repository.dart';
import 'widgets/auto_download_categories_dialog.dart';

/// [initialTab]: 0 for Server, 1 for On device; out-of-range values select Server.
class DownloadsSettingsScreen extends StatelessWidget {
  const DownloadsSettingsScreen({super.key, this.initialTab = 0});

  final int initialTab;

  @override
  Widget build(BuildContext context) {
    final topBar = showsMergedTopBar(context);
    final title = Text(context.l10n.downloads);
    final tabBar = TabBar(
      tabs: [
        Tab(text: context.l10n.downloadsServerTab),
        Tab(text: context.l10n.downloadsOnDeviceTab),
      ],
    );
    final content = usesTachiyomiBrand
        ? Scaffold(
            appBar: topBar
                ? null
                : AppBar(
                    leading: detailNavigationBackButton(context),
                    title: title,
                  ),
            body: const _ChapterDownloadSettings(includeOffline: true),
          )
        : DefaultTabController(
            length: 2,
            initialIndex: initialTab.clamp(0, 1),
            animationDuration: context.reduceMotion
                ? Duration.zero
                : kTabScrollDuration,
            child: ListTileTheme(
              data: ListTileThemeData(
                subtitleTextStyle: TextStyle(
                  color: context.theme.colorScheme.onSurfaceVariant,
                ),
              ),
              child: Scaffold(
                appBar: topBar
                    ? null
                    : AppBar(
                        leading: detailNavigationBackButton(context),
                        title: title,
                        bottom: tabBar,
                      ),
                body: topBar
                    ? Column(
                        children: [
                          tabBar,
                          const Expanded(
                            child: TouchTabPager(
                              children: [
                                _ChapterDownloadSettings(),
                                _OnDeviceDownloadsTab(),
                              ],
                            ),
                          ),
                        ],
                      )
                    : const TouchTabPager(
                        children: [
                          _ChapterDownloadSettings(),
                          _OnDeviceDownloadsTab(),
                        ],
                      ),
              ),
            ),
          );
    return titleTopBarSlot(
      topBar: topBar,
      leading: detailNavigationBackButton(context),
      title: title,
      child: content,
    );
  }
}

class _ChapterDownloadSettings extends ConsumerWidget {
  const _ChapterDownloadSettings({this.includeOffline = false});

  final bool includeOffline;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final downloadAheadLimit = ref.watch(downloadAheadLimitProvider);
    final canWriteMeta = ref.watch(webUiSettingsProvider).hasValue;
    Future<void> writeAhead(int limit) async {
      await AppUtils.guard(
        () => ref
            .read(webUiSettingsProvider.notifier)
            .write('downloadAheadLimit', encodeWebUiInt(limit)),
        ref.read(toastProvider),
      );
    }

    final repository = ref.watch(downloadsSettingsRepositoryProvider);
    final serverSettings = ref.watch(settingsProvider);
    final personalSettings = ref.watch(personalSettingsProvider);
    final access = ref.watch(settledAccountAccessProvider);
    final canManage = access.allows(Enum$UserPermission.MANAGE_SETTINGS);
    final personalState = ref.watch(personalSettingsStateProvider);
    final canEditPersonal = personalState == PersonalSettingsState.ready;
    final serverDelete =
        ref.watch(deleteChaptersSettingsControllerProvider).value ??
        const DeleteChaptersSettings();
    final serverDeleteController = ref.read(
      deleteChaptersSettingsControllerProvider.notifier,
    );
    final categories =
        ref.watch(categoryControllerProvider).value ?? const <CategoryDto>[];
    return RefreshIndicator(
      onRefresh: () async {
        ref.invalidate(userSettingsProvider);
        ref.invalidate(settingsProvider);
        ref.invalidate(autoDownloadIgnoreReUploadsProvider);
        await ref.read(settingsProvider.future);
      },
      child: serverSettings.showUiWhenData(context, (data) {
        final DownloadsSettingsDto? downloadsSettingsDto = canEditPersonal
            ? personalSettings.value
            : data;
        if (downloadsSettingsDto == null) {
          return Emoticons(
            title: context.l10n.noPropFound(context.l10n.settings),
          );
        }
        // Permission and personal-setting gates disable rows without unmounting them.
        return SettingsHighlightScope(
          child: Center(
            child: ConstrainedBox(
              constraints: settingsPageConstraints(context),
              child: ListView(
                padding: settingsPagePadding(context),
                children: [
                  SettingsGroupHeading(
                    label: context.l10n.general,
                    first: true,
                  ),
                  SettingsGroupCard(
                    children: [
                      SettingsHighlightTarget(
                        id: 'downloadLocation',
                        child: includeOffline
                            ? _DownloadFolderTile(
                                path: downloadsSettingsDto.downloadsPath,
                                canManage: canManage,
                              )
                            : SettingsPropTile(
                                title: context.l10n.downloadLocation,
                                description: context.l10n.downloadLocationHint,
                                type: SettingsPropType.textField(
                                  hintText: context.l10n.enterProp(
                                    context.l10n.downloadLocation,
                                  ),
                                  value: downloadsSettingsDto.downloadsPath,
                                  onChanged: canManage
                                      ? repository.updateDownloadsLocation
                                      : null,
                                ),
                                subtitle: !canManage
                                    ? context
                                          .l10n
                                          .manageSettingsPermissionRequired
                                    : downloadsSettingsDto
                                          .downloadsPath
                                          .isNotBlank
                                    ? downloadsSettingsDto.downloadsPath
                                    : context.l10n.defaultFolderPath,
                              ),
                      ),
                      SettingsHighlightTarget(
                        id: 'saveAsCbz',
                        child: SettingsPropTile(
                          title: context.l10n.saveAsCBZArchive,
                          subtitle: canManage
                              ? null
                              : context.l10n.manageSettingsPermissionRequired,
                          type: SettingsPropType.switchTile(
                            value: downloadsSettingsDto.downloadAsCbz,
                            onChanged: canManage
                                ? repository.updateDownloadAsCbz
                                : null,
                          ),
                        ),
                      ),
                    ],
                  ),
                  ...deleteChaptersSection(
                    context,
                    title: includeOffline
                        ? context.l10n.deleteChapterDownloads
                        : context.l10n.deleteServerDownloads,
                    description: includeOffline
                        ? context.l10n.deleteChapterDownloadsDescription
                        : context.l10n.deleteServerDownloadsDescription,
                    settings: serverDelete,
                    onManual:
                        serverDeleteController.setDeleteManuallyMarkedRead,
                    onWhileReading: (value) => AppUtils.guard(
                      () => serverDeleteController.setDeleteWhileReading(value),
                      ref.read(toastProvider),
                    ),
                    onBookmark: serverDeleteController.setDeleteWithBookmark,
                    targetIdPrefix: 'server',
                  ),
                  SettingsGroupHeading(label: context.l10n.autoDownload),
                  if (personalState == PersonalSettingsState.unavailable)
                    ListTile(
                      title: Text(context.l10n.accountSettingsUnavailable),
                    ),
                  SettingsGroupCard(
                    children: [
                      SettingsHighlightTarget(
                        id: 'autoDownloadNewChapters',
                        child: SettingsPropTile(
                          title: context.l10n.autoDownloadNewChapters,
                          type: SettingsPropType.switchTile(
                            value: downloadsSettingsDto.autoDownloadNewChapters,
                            onChanged: canEditPersonal
                                ? repository.toggleAutoDownloadNewChapters
                                : null,
                          ),
                        ),
                      ),
                      SettingsHighlightTarget(
                        id: 'excludeEntryWithUnreadChapters',
                        child: SettingsPropTile(
                          title: context.l10n.excludeEntryWithUnreadChapters,
                          type: SettingsPropType.switchTile(
                            value: downloadsSettingsDto
                                .excludeEntryWithUnreadChapters,
                            onChanged: canEditPersonal
                                ? repository
                                      .toggleExcludeEntryWithUnreadChapters
                                : null,
                          ),
                        ),
                      ),
                      SettingsHighlightTarget(
                        id: 'autoDownloadCategories',
                        child: ListTile(
                          enabled: downloadsSettingsDto.autoDownloadNewChapters,
                          title: Text(context.l10n.autoDownloadCategories),
                          subtitle: Text(
                            autoDownloadCategoriesSummary(context, categories),
                          ),
                          onTap: () => showDialog<void>(
                            context: context,
                            builder: (_) =>
                                const AutoDownloadCategoriesDialog(),
                            animationStyle: context.motionStyle,
                          ),
                        ),
                      ),
                      SettingsHighlightTarget(
                        id: 'chapterDownloadLimit',
                        child: SettingsPropTile(
                          title: context.l10n.chapterDownloadLimit,
                          description: context.l10n.chapterDownloadLimitDesc,
                          type: SettingsPropType.numberSlider(
                            value: downloadsSettingsDto
                                .autoDownloadNewChaptersLimit,
                            min: 0,
                            max: 20,
                            onChanged: canEditPersonal
                                ? repository.updateAutoDownloadNewChaptersLimit
                                : null,
                          ),
                          subtitle: context.l10n.nChapters(
                            downloadsSettingsDto.autoDownloadNewChaptersLimit,
                          ),
                        ),
                      ),
                      if (ref
                              .watch(autoDownloadIgnoreReUploadsProvider)
                              .value !=
                          null)
                        SettingsHighlightTarget(
                          id: 'ignoreReuploadedChapters',
                          child: SettingsPropTile(
                            title: context.l10n.ignoreReuploadedChapters,
                            type: SettingsPropType.switchTile(
                              value:
                                  ref
                                      .watch(
                                        autoDownloadIgnoreReUploadsProvider,
                                      )
                                      .value ??
                                  false,
                              onChanged:
                                  canEditPersonal &&
                                      downloadsSettingsDto
                                          .autoDownloadNewChapters
                                  ? (value) async {
                                      final result = await AppUtils.guard(
                                        () => repository
                                            .toggleAutoDownloadIgnoreReUploads(
                                              value,
                                            ),
                                        ref.read(toastProvider),
                                      );
                                      if (result != null && context.mounted) {
                                        ref.invalidate(
                                          autoDownloadIgnoreReUploadsProvider,
                                        );
                                      }
                                    }
                                  : null,
                            ),
                          ),
                        ),
                    ],
                  ),
                  if (includeOffline)
                    ...buildOnDeviceStorageTiles(context, ref, unified: true),
                  SettingsGroupHeading(label: context.l10n.downloadAhead),
                  SettingsGroupCard(
                    children: [
                      SettingsHighlightTarget(
                        id: 'autoDownloadWhileReading',
                        child: SettingsPropTile(
                          title: context.l10n.autoDownloadWhileReading,
                          type: SettingsPropType.switchTile(
                            value: downloadAheadLimit != 0,
                            onChanged: canWriteMeta
                                ? (value) => writeAhead(value ? 2 : 0)
                                : null,
                          ),
                        ),
                      ),
                      SettingsHighlightTarget(
                        id: 'downloadAheadLimit',
                        child: SettingsPropTile(
                          title: context.l10n.downloadAheadLimit,
                          subtitle:
                              '${downloadAheadLimit == 0 ? 2 : downloadAheadLimit}',
                          type: SettingsPropType.numberPicker(
                            min: 2,
                            max: 10,
                            value: downloadAheadLimit == 0
                                ? 2
                                : downloadAheadLimit,
                            onChanged: canWriteMeta && downloadAheadLimit != 0
                                ? writeAhead
                                : null,
                          ),
                        ),
                      ),
                    ],
                  ),
                ],
              ),
            ),
          ),
        );
      }),
    );
  }
}

class _DownloadFolderTile extends HookConsumerWidget {
  const _DownloadFolderTile({required this.path, required this.canManage});

  final String? path;
  final bool canManage;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final busy = useState(false);
    final canChange = canManage && !busy.value;
    final hasCustomPath = path.isNotBlank;
    final l10n = context.l10n;

    Future<void> changeFolder({bool reset = false}) async {
      if (busy.value) return;
      final repository = ref.read(downloadsSettingsRepositoryProvider);
      final settings = ref.read(settingsProvider.notifier);
      final toast = ref.read(toastProvider);
      busy.value = true;
      try {
        final result = await AppUtils.guard(() async {
          final String? selected;
          if (reset) {
            selected = '';
          } else {
            final folder = await FilePicker.pickDirectory(
              dialogTitle: l10n.chooseDownloadFolder,
              initialDirectory: hasCustomPath ? path : null,
            );
            selected = folder?.toFilePath(windows: true);
          }
          if (selected == null || selected == (path ?? '')) return null;
          return repository.updateDownloadsLocation(selected);
        }, toast);
        if (result != null) settings.updateState(result);
      } finally {
        if (context.mounted) busy.value = false;
      }
    }

    return ListTile(
      title: Text(l10n.downloadLocation),
      subtitle: Text(
        !canManage
            ? l10n.manageSettingsPermissionRequired
            : hasCustomPath
            ? path!
            : l10n.defaultDownloadFolder,
      ),
      onTap: canChange ? changeFolder : null,
      trailing: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          if (hasCustomPath)
            IconButton(
              tooltip: l10n.restoreDefaultDownloadFolder,
              onPressed: canChange ? () => changeFolder(reset: true) : null,
              icon: const Icon(Icons.restore),
            ),
          IconButton(
            tooltip: l10n.chooseDownloadFolder,
            onPressed: canChange ? changeFolder : null,
            icon: const Icon(Icons.folder_open_outlined),
          ),
        ],
      ),
    );
  }
}

class _OnDeviceDownloadsTab extends ConsumerWidget {
  const _OnDeviceDownloadsTab();

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    return SettingsHighlightScope(
      child: Center(
        child: ConstrainedBox(
          constraints: settingsPageConstraints(context),
          child: ListView(
            padding: settingsPagePadding(context),
            children: buildOnDeviceStorageTiles(context, ref),
          ),
        ),
      ),
    );
  }
}
