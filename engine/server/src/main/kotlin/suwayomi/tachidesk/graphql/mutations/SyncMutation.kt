package suwayomi.tachidesk.graphql.mutations

import suwayomi.tachidesk.global.impl.sync.SyncManager
import suwayomi.tachidesk.graphql.directives.RequireAuth
import suwayomi.tachidesk.graphql.types.StartSyncResult

class SyncMutation {
    @RequireAuth
    fun clearGitHubSyncCache(): Boolean = SyncManager.clearGitHubSyncCache()

    @RequireAuth
    suspend fun installPendingGitHubExtensions(): Boolean = SyncManager.installPendingGitHubExtensions()

    data class ExtensionExclusionsInput(val names: List<String>, val excluded: Boolean)

    @RequireAuth
    suspend fun setGitHubExtensionExclusions(input: ExtensionExclusionsInput): Boolean =
        SyncManager.setGitHubExtensionExclusions(input.names, input.excluded)

    data class StartSyncInput(
        val clientMutationId: String? = null,
    )

    data class StartSyncPayload(
        val clientMutationId: String? = null,
        val result: StartSyncResult,
    )

    @RequireAuth
    fun startSync(input: StartSyncInput): StartSyncPayload {
        val (clientMutationId) = input

        val result = SyncManager.startSync()

        return StartSyncPayload(
            clientMutationId = clientMutationId,
            result = result,
        )
    }
}
