package me.mudkip.moememos.widget

import android.content.Context
import androidx.glance.appwidget.GlanceAppWidget

class MemoryGlanceWidgetReceiver : WidgetStatePreservingReceiver() {
    override val glanceAppWidget: GlanceAppWidget = MemoryGlanceWidget()

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        WidgetUpdateScheduler.scheduleWidgetUpdates(context)
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        WidgetUpdateScheduler.cancelWidgetUpdatesIfNoWidgets(context)
    }
}
