package suwayomi.tachidesk.graphql.queries

import suwayomi.tachidesk.global.impl.sync.GitHubSyncService
import suwayomi.tachidesk.global.impl.sync.SyncManager
import suwayomi.tachidesk.graphql.directives.RequireAuth
import suwayomi.tachidesk.graphql.types.SyncStatus
import suwayomi.tachidesk.graphql.types.toStatus

class SyncQuery {
    data class PendingGitHubExtensions(
        val repositories: List<String>,
        val packages: List<String>,
        val excludedPackages: List<String>,
    )

    @RequireAuth
    fun lastSyncStatus(): SyncStatus? = SyncManager.lastSyncState.value?.toStatus()

    @RequireAuth
    fun pendingGitHubExtensions(): PendingGitHubExtensions? =
        GitHubSyncService.pendingExtensions()?.let { PendingGitHubExtensions(it.repositories(), it.packages(), it.excludedPackages()) }
}
