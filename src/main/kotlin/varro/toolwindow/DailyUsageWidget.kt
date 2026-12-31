package varro.toolwindow

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.util.Consumer
import com.intellij.util.concurrency.AppExecutorUtil
import varro.host.DailyUsage
import varro.host.VarroProjectService
import java.awt.event.MouseEvent
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class DailyUsageWidgetFactory : StatusBarWidgetFactory {
    override fun getId() = "VarroDailyUsage"
    override fun getDisplayName() = "Varro tokens used today"
    override fun isAvailable(project: Project) = true
    override fun canBeEnabledOn(statusBar: StatusBar) = true
    override fun createWidget(project: Project): StatusBarWidget = DailyUsageWidget(project)
}

private class DailyUsageWidget(private val project: Project) : StatusBarWidget, StatusBarWidget.TextPresentation {
    private var display = DailyUsage.Display()
    @Volatile private var disposed = false
    private var timer: ScheduledFuture<*>? = null
    override fun ID() = "VarroDailyUsage"
    override fun getPresentation(): StatusBarWidget.WidgetPresentation = this
    override fun getText() = display.text
    override fun getAlignment() = 0f
    override fun getTooltipText() = display.tooltip.takeIf { it.isNotEmpty() }?.let { "<html>${StringUtil.escapeXmlEntities(it).replace("\n", "<br/>")}</html>" }
    override fun getClickConsumer() = Consumer<MouseEvent> {
        if (display.text.isNotEmpty()) VarroProjectService.getInstance(project).generateUsageReport()
    }
    override fun install(statusBar: StatusBar) {
        timer = AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay({
            ApplicationManager.getApplication().invokeLater {
                if (!disposed && !project.isDisposed) {
                    val next = project.getServiceIfCreated(VarroProjectService::class.java)?.dailyUsageDisplay() ?: DailyUsage.Display()
                    if (display != next) { display = next; statusBar.updateWidget(ID()) }
                }
            }
        }, 0, 1, TimeUnit.SECONDS)
    }
    override fun dispose() { disposed = true; timer?.cancel(false) }
}
