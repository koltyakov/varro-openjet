package varro.host

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import varro.server.OpenCodeServer
import varro.server.OutdatedServiceMonitor
import varro.server.ServerOwnership
import varro.server.ServerStatus
import varro.settings.VarroSettings
import java.nio.file.Files
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Background diagnostics never gate startup or stop a service automatically. */
internal class OutdatedServices(
    private val project: Project,
    private val server: OpenCodeServer,
    private val settings: VarroSettings,
    private val executor: ScheduledExecutorService,
    private val details: () -> Unit,
) : AutoCloseable {
    private val monitor = OutdatedServiceMonitor(System.getenv(), { server.cli.readInstalledVersion() },
        { server.url() to server.readVersionInfo()?.processId }, server::isAttachOnly,
        disposed = { closed || project.isDisposed })
    private val notices = ServerOwnership.sharedDirectory().resolve("outdated-service-notices")
    @Volatile private var closed = false
    @Volatile private var dueAt = Long.MAX_VALUE
    private var lastCheck = 0L
    private var stamp: Any? = null
    private val timer = executor.scheduleWithFixedDelay({
        if (!closed && server.currentStatus() is ServerStatus.Running) runCatching {
            val current = runCatching { Files.readAttributes(monitor.file, "basic:size,lastModifiedTime,fileKey") }.getOrNull()
            val now = System.currentTimeMillis()
            if (current != stamp) {
                stamp = current
                if (lastCheck != 0L) dueAt = minOf(dueAt, now + 2_000)
            }
            if (now >= dueAt && now - lastCheck >= 5_000) {
                lastCheck = now
                dueAt = now + TimeUnit.MINUTES.toMillis(30)
                val observation = monitor.refresh()
                if (!closed && settings.serverWarnAboutOutdatedServices && observation.state == "outdated" &&
                    monitor.claimNotice(observation, notices)) announce(observation)
            }
        }.onFailure { com.intellij.openapi.diagnostic.logger<OutdatedServices>().warn("Could not inspect shared OpenCode service", it) }
    }, 2, 2, TimeUnit.SECONDS)

    fun running() { dueAt = System.currentTimeMillis() + 10_000 }
    fun describe(): String = runCatching { monitor.refresh().describe() }.getOrElse { "Not checked: service inspection failed" }

    private fun announce(observation: OutdatedServiceMonitor.Observation) {
        val notification = NotificationGroupManager.getInstance().getNotificationGroup(VarroProjectService.NOTIFICATION_GROUP)
            .createNotification("Outdated OpenCode server", observation.describe(), NotificationType.WARNING)
        notification.addAction(NotificationAction.createSimple("Stop server") { notification.expire(); stop(observation) })
        notification.addAction(NotificationAction.createSimple("Show details") { details() })
        notification.addAction(NotificationAction.createSimple("Don't show again") {
            settings.serverWarnAboutOutdatedServices = false
            ApplicationManager.getApplication().messageBus.syncPublisher(VarroSettings.TOPIC).settingsChanged()
            notification.expire()
        })
        notification.notify(project)
    }

    fun stopFromUser() {
        // The Tools action has no embedded service key. Show the exact target before stopping it.
        executor.execute {
            if (closed) return@execute
            val observation = monitor.refresh()
            if (closed) return@execute
            if (observation.state == "outdated") announce(observation)
            else stopNow(observation)
        }
    }
    private fun stop(observation: OutdatedServiceMonitor.Observation) = executor.execute { stopNow(observation) }
    private fun stopNow(observation: OutdatedServiceMonitor.Observation) {
        val message = runCatching {
            when (monitor.stop(observation)) {
                "stopped" -> "Stopped outdated OpenCode server ${observation.pid}. The next OpenCode launch starts the installed version."
                "busy" -> "The outdated server still has active sessions. Let that work finish, then use Stop Outdated OpenCode Service."
                else -> "The outdated OpenCode service is no longer running or has changed. Nothing was stopped."
            }
        }.getOrElse { it.message ?: "Could not stop the outdated OpenCode service." }
        if (!closed && !project.isDisposed) NotificationGroupManager.getInstance().getNotificationGroup(VarroProjectService.NOTIFICATION_GROUP)
            .createNotification("OpenCode shared service", message, NotificationType.INFORMATION).notify(project)
    }
    override fun close() { closed = true; timer.cancel(false) }
}
