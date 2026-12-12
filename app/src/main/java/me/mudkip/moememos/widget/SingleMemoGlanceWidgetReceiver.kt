package me.mudkip.moememos.widget

import android.content.Context
import androidx.datastore.preferences.core.MutablePreferences
import androidx.glance.appwidget.GlanceAppWidget

class SingleMemoGlanceWidgetReceiver : WidgetStatePreservingReceiver() {
    override val glanceAppWidget: GlanceAppWidget = SingleMemoGlanceWidget()

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        WidgetUpdateScheduler.scheduleWidgetUpdates(context)
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        WidgetUpdateScheduler.cancelWidgetUpdatesIfNoWidgets(context)
    }

    override fun onStateMigrated(prefs: MutablePreferences, newAppWidgetId: Int) {
        // The stored id feeds the configure intent behind the "memo deleted" message, so it has
        // to point at the widget instance that exists after the host remapped the ids.
        prefs[SingleMemoWidgetKeys.appWidgetId] = newAppWidgetId
    }
}
