package me.mudkip.moememos.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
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

    // Snapshot every old state before writing anything: host-remapped ids can overlap (one
    // widget's new id may be another widget's old id), and writing pair by pair would overwrite
    // a state that a later pair still needs to read.
    val snapshots = remap.pairs.mapNotNull { (oldId, newId) ->
        try {
            val oldPrefs = getAppWidgetState(context, definition, AppWidgetId(oldId))
            if (oldPrefs.asMap().isEmpty()) null else newId to oldPrefs
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed to read widget state $oldId for migration to $newId")
            null
        }
    }

    val migrated = mutableListOf<Int>()
    snapshots.forEach { (newId, oldPrefs) ->
        try {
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
            Timber.tag(TAG).e(e, "Failed to migrate widget state to $newId")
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

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            AppWidgetManager.ACTION_APPWIDGET_RESTORED -> {
                val oldIds = intent.getIntArrayExtra(AppWidgetManager.EXTRA_APPWIDGET_OLD_IDS)
                if (oldIds != null && oldIds.isNotEmpty()) {
                    val newIds = intent.getIntArrayExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS)
                    val ackIds = newIds?.toList().orEmpty()
                    // The platform calls onUpdate immediately after onRestored. Holding the
                    // broadcast open until the state has been copied stops that update from
                    // rendering the new ids as unconfigured and keeps the process alive while
                    // DataStore is written.
                    runInBackground(intent) {
                        val remap = WidgetIdRemap.of(oldIds, newIds)
                        if (remap != null) migrate(context, remap)
                        if (ackIds.isNotEmpty()) {
                            markRestoreCompleted(context, ackIds)
                            refresh(context, ackIds)
                        }
                    }
                    return
                }
            }
            AppWidgetManager.ACTION_APPWIDGET_OPTIONS_CHANGED -> {
                val options = intent.getBundleExtra(AppWidgetManager.EXTRA_APPWIDGET_OPTIONS)
                if (options != null && WidgetIdRemap.hasPendingMiuiRemap(options)) {
                    val appWidgetId = intent.getIntExtra(
                        AppWidgetManager.EXTRA_APPWIDGET_ID,
                        AppWidgetManager.INVALID_APPWIDGET_ID
                    )
                    // MIUI keeps redelivering the same mapping until the provider acknowledges
                    // it. The acknowledgement therefore does not depend on the migration being
                    // parseable or needed.
                    val ackIds = WidgetIdRemap.miuiAckIds(options, appWidgetId)
                    val remap = WidgetIdRemap.fromMiuiOptions(options)
                    runInBackground(intent) {
                        if (remap != null) migrate(context, remap)
                        // MIUI also expects the acknowledgement before the widget is updated again.
                        markMiuiRemapComplete(context, ackIds, options)
                        refresh(context, ackIds)
                    }
                    return
                }
            }
        }
        super.onReceive(context, intent)
    }

    /**
     * Runs [block] protected by the broadcast's [goAsync] pending result. The state copy has to
     * finish before the broadcast completes: at boot the process has no other component keeping
     * it alive, and losing it halfway through leaves the new widget ids without state.
     */
    private fun runInBackground(intent: Intent, block: suspend () -> Unit) {
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                block()
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed to handle ${intent.action}")
            } finally {
                pendingResult?.finish()
            }
        }
    }

    /** Hook for widgets that keep their own id in the state, such as the single memo widget. */
    protected open fun onStateMigrated(prefs: MutablePreferences, newAppWidgetId: Int) {}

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
