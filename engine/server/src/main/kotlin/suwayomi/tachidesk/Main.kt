package suwayomi.tachidesk

import suwayomi.tachidesk.graphql.server.GraphQLSchemaProvider
import suwayomi.tachidesk.global.impl.sync.GitHubSyncService
import suwayomi.tachidesk.global.impl.sync.SyncManager
import suwayomi.tachidesk.server.JavalinSetup.javalinSetup
import suwayomi.tachidesk.server.applicationSetup
import suwayomi.tachidesk.server.util.ExitCode
import suwayomi.tachidesk.server.util.shutdownApp
import kotlin.concurrent.thread

fun main() {
    val managed = java.lang.Boolean.getBoolean("tsumiru.managedSuwayomi")
    if (managed) {
        thread(isDaemon = true, name = "tsumiru-lifetime") {
            try {
                System.`in`.read()
            } finally {
                shutdownApp(ExitCode.Success)
            }
        }
    }
    try {
        applicationSetup()
        GraphQLSchemaProvider.init()
        javalinSetup()
        if (managed && java.lang.Boolean.getBoolean("tsumiru.syncOnStartup") && GitHubSyncService.isConfigured()) {
            SyncManager.startSync()
        }
    } catch (error: Throwable) {
        if (!managed) throw error
        val current = Thread.currentThread()
        current.uncaughtExceptionHandler.uncaughtException(current, error)
        kotlin.system.exitProcess(1)
    }
}
