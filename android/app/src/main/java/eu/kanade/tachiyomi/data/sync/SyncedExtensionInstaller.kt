package eu.kanade.tachiyomi.data.sync

import eu.kanade.tachiyomi.extension.model.InstallStep
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

internal data class SyncedExtensionInstallResult(
    val installed: Int,
    val skipped: Int,
    val failed: Int,
    val unfinished: Int,
)

internal suspend fun installSyncedExtensionBatch(
    names: List<String>,
    onProgress: (Int, Int, String) -> Unit,
    install: (String) -> Flow<InstallStep>,
    isInstalled: suspend (String) -> Boolean,
    cancel: (String) -> Unit,
    timeoutMillis: Long = 120_000,
): SyncedExtensionInstallResult {
    var installed = 0
    var skipped = 0
    var failed = 0
    for ((index, name) in names.withIndex()) {
        onProgress(index + 1, names.size, name)
        if (isInstalled(name)) {
            installed++
            continue
        }
        val step = withTimeoutOrNull(timeoutMillis) {
            coroutineScope {
                val installerResult = async { install(name).firstOrNull(InstallStep::isCompleted) }
                val packageAppeared = async {
                    while (!isInstalled(name)) delay(700)
                    InstallStep.Installed
                }
                try {
                    select {
                        installerResult.onAwait { it }
                        packageAppeared.onAwait { it }
                    }
                } finally {
                    installerResult.cancel()
                    packageAppeared.cancel()
                }
            }
        }
        val appeared = isInstalled(name)
        when {
            step == InstallStep.Installed || appeared -> installed++
            step == InstallStep.Idle -> skipped++
            step == InstallStep.Error -> failed++
            else -> {
                cancel(name)
                return SyncedExtensionInstallResult(installed, skipped, failed, names.size - index)
            }
        }
    }
    return SyncedExtensionInstallResult(installed, skipped, failed, 0)
}
