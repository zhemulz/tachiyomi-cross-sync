package eu.kanade.tachiyomi.data.sync

import eu.kanade.tachiyomi.extension.model.InstallStep
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SyncedExtensionInstallerTest {
    @Test
    fun `cancellation and failure both advance to later plugins`() = runTest {
        val attempted = mutableListOf<String>()
        val result = installSyncedExtensionBatch(
            names = listOf("cancelled", "damaged", "valid"),
            onProgress = { _, _, name -> attempted += name },
            install = { name ->
                flowOf(
                    InstallStep.Installing,
                    when (name) {
                        "cancelled" -> InstallStep.Idle
                        "damaged" -> InstallStep.Error
                        else -> InstallStep.Installed
                    },
                )
            },
            isInstalled = { false },
            cancel = { error("Terminal results must not be cancelled") },
        )
        assertEquals(listOf("cancelled", "damaged", "valid"), attempted)
        assertEquals(SyncedExtensionInstallResult(installed = 1, skipped = 1, failed = 1, unfinished = 0), result)
    }

    @Test
    fun `missing system result stops after a bounded wait`() = runTest {
        val cancelled = mutableListOf<String>()
        val result = installSyncedExtensionBatch(
            names = listOf("stuck", "next"),
            onProgress = { _, _, _ -> },
            install = { name ->
                check(name == "stuck")
                flow {
                    emit(InstallStep.Installing)
                    awaitCancellation()
                }
            },
            isInstalled = { false },
            cancel = { cancelled += it },
            timeoutMillis = 100,
        )
        assertEquals(listOf("stuck"), cancelled)
        assertEquals(SyncedExtensionInstallResult(installed = 0, skipped = 0, failed = 0, unfinished = 2), result)
    }

    @Test
    fun `package presence handles a misleading Android cancellation result`() = runTest {
        var installed = false
        val result = installSyncedExtensionBatch(
            names = listOf("confirmed"),
            onProgress = { _, _, _ -> },
            install = { flow { installed = true; emit(InstallStep.Idle) } },
            isInstalled = { installed },
            cancel = { error("Installed packages must not be cancelled") },
        )
        assertEquals(SyncedExtensionInstallResult(installed = 1, skipped = 0, failed = 0, unfinished = 0), result)
    }

    @Test
    fun `installed package advances the batch even without a system callback`() = runTest {
        var installed = false
        val result = installSyncedExtensionBatch(
            names = listOf("confirmed"),
            onProgress = { _, _, _ -> },
            install = {
                flow {
                    emit(InstallStep.Installing)
                    installed = true
                    awaitCancellation()
                }
            },
            isInstalled = { installed },
            cancel = { error("Installed packages must not be cancelled") },
        )
        assertEquals(SyncedExtensionInstallResult(installed = 1, skipped = 0, failed = 0, unfinished = 0), result)
    }
}
