package me.mudkip.moememos.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.os.Bundle
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.glance.appwidget.AppWidgetId
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.state.getAppWidgetState
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.glance.state.PreferencesGlanceStateDefinition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import timber.log.Timber

private const val TAG = "WidgetStateMigration"

/**
 * Copies the per-widget Glance state from the old id to the new one.
 *
 * A widget whose old state is empty is skipped: writing an empty state over a live one would
 * erase a configuration that is still valid. The old state file is left behind because Glance
 * has no public API to delete state for an id other than the one it is handling.
 *
 * @return the new ids that actually received state.
 */
internal suspend fun migrateWidgetState(
    context: Context,
    widget: GlanceAppWidget,
    remap: WidgetIdRemap,
    onStateMigrated: (MutablePreferences, Int) -> Unit = { _, _ -> }
): List<Int> {
    val definition = widget.stateDefinition
    if (definition !is PreferencesGlanceStateDefinition) {
        Timber.tag(TAG).w("Widget state is not Preferences, skipping migration")
        return emptyList()
    }

    val migrated = mutableListOf<Int>()
    remap.pairs.forEach { (oldId, newId) ->
        try {
            val oldPrefs = getAppWidgetState(context, definition, AppWidgetId(oldId))
            if (oldPrefs.asMap().isEmpty()) return@forEach
            updateAppWidgetState(context, definition, AppWidgetId(newId)) { prefs ->
                val updated = prefs.toMutablePreferences()
                oldPrefs.asMap().forEach { (key, value) ->
                    @Suppress("UNCHECKED_CAST")
                    updated[key as Preferences.Key<Any>] = value
                }
                onStateMigrated(updated, newId)
                updated
            }
            migrated += newId
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed to migrate widget state $oldId -> $newId")
        }
    }
    return migrated
}

/**
 * A [GlanceAppWidgetReceiver] that survives host-side app widget id changes.
 *
 * Glance stores per-widget state under the app widget id. Both MIUI (after a reboot, delivered
 * through [onAppWidgetOptionsChanged]) and the framework (after a backup restore, delivered
 * through [onRestored]) can recreate widgets under new ids; without copying the state the new
 * instance renders as if it were never configured.
 */
abstract class WidgetStatePreservingReceiver : GlanceAppWidgetReceiver() {

    override fun onRestored(context: Context, oldWidgetIds: IntArray?, newWidgetIds: IntArray?) {
        super.onRestored(context, oldWidgetIds, newWidgetIds)
        // Acknowledge every restored id, including the ones whose id did not change. The
        // platform only looks at old ids before calling back, so new ids can be null.
        val ackIds = newWidgetIds?.toList().orEmpty()
        if (ackIds.isEmpty()) return
        val remap = WidgetIdRemap.of(oldWidgetIds, newWidgetIds)
        CoroutineScope(Dispatchers.IO).launch {
            if (remap != null) migrate(context, remap)
            markRestoreCompleted(context, ackIds)
            refresh(context, ackIds)
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)
        if (!newOptions.getBoolean(WidgetIdRemap.MIUI_ID_CHANGED, false)) return
        if (newOptions.getBoolean(WidgetIdRemap.MIUI_ID_CHANGED_COMPLETE, false)) return
        // MIUI keeps redelivering the same mapping until the provider acknowledges it. The
        // acknowledgement therefore does not depend on the migration being parseable or needed.
        val ackIds = WidgetIdRemap.miuiAckIds(newOptions, appWidgetId)
        val remap = WidgetIdRemap.fromMiuiOptions(newOptions)
        CoroutineScope(Dispatchers.IO).launch {
            if (remap != null) migrate(context, remap)
            // MIUI also expects the acknowledgement before the widget is updated again.
            markMiuiRemapComplete(context, ackIds, newOptions)
            refresh(context, ackIds)
        }
    }

    /** Hook for widgets that keep their own id in the state, such as the single memo widget. */
    protected open fun onStateMigrated(prefs: MutablePreferences, newAppWidgetId: Int) {}

    // The Glance receiver already spends the broadcast's goAsync (its contract forbids calling
    // goAsync from overrides), so these copies run in a plain scope. Losing the process before
    // the acknowledgement leaves the old state intact and the host redelivers; losing it after
    // the acknowledgement leaves only the redraw to the periodic or system widget update.
    private suspend fun migrate(context: Context, remap: WidgetIdRemap) {
        migrateWidgetState(context, glanceAppWidget, remap) { prefs, newId ->
            onStateMigrated(prefs, newId)
        }
    }

    private suspend fun refresh(context: Context, newWidgetIds: List<Int>) {
        newWidgetIds.forEach { newId ->
            try {
                glanceAppWidget.update(context, AppWidgetId(newId))
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed to refresh widget $newId after migration")
            }
        }
    }
}

private fun markRestoreCompleted(context: Context, newWidgetIds: List<Int>) {
    val manager = AppWidgetManager.getInstance(context)
    newWidgetIds.forEach { id ->
        try {
            manager.updateAppWidgetOptions(
                id,
                Bundle(manager.getAppWidgetOptions(id)).apply {
                    putBoolean(AppWidgetManager.OPTION_APPWIDGET_RESTORE_COMPLETED, true)
                }
            )
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed to mark widget $id restored")
        }
    }
}

private fun markMiuiRemapComplete(context: Context, newWidgetIds: List<Int>, options: Bundle) {
    val manager = AppWidgetManager.getInstance(context)
    newWidgetIds.forEach { id ->
        try {
            manager.updateAppWidgetOptions(
                id,
                Bundle(options).apply { putBoolean(WidgetIdRemap.MIUI_ID_CHANGED_COMPLETE, true) }
            )
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed to mark MIUI widget $id remapped")
        }
    }
}
