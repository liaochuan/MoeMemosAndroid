package me.mudkip.moememos.widget

import android.os.Bundle

/**
 * Old-to-new app widget id mapping used when the host recreates widget instances.
 *
 * Glance keeps per-widget state under the app widget id, so an id change without migrating
 * that state makes the new instance look unconfigured. MIUI remaps ids after a reboot and
 * hands the mapping over in [onAppWidgetOptionsChanged]; the framework does the same for
 * backup restores through [android.appwidget.AppWidgetProvider.onRestored].
 */
class WidgetIdRemap(val oldIds: IntArray, val newIds: IntArray) {
    val pairs: List<Pair<Int, Int>> =
        oldIds.zip(newIds).filter { (oldId, newId) -> oldId != newId }

    companion object {
        const val MIUI_ID_CHANGED = "miuiIdChanged"
        const val MIUI_ID_CHANGED_COMPLETE = "miuiIdChangedComplete"
        const val MIUI_OLD_IDS = "miuiOldIds"
        const val MIUI_NEW_IDS = "miuiNewIds"

        fun of(oldIds: IntArray?, newIds: IntArray?): WidgetIdRemap? {
            if (oldIds == null || oldIds.isEmpty() || newIds == null || newIds.size != oldIds.size) {
                return null
            }
            return WidgetIdRemap(oldIds, newIds)
        }

        /**
         * MIUI repeats the same batch until the provider writes [MIUI_ID_CHANGED_COMPLETE] back,
         * so the complete flag has to be checked before migrating again.
         */
        fun hasPendingMiuiRemap(options: Bundle): Boolean =
            options.getBoolean(MIUI_ID_CHANGED, false) &&
                !options.getBoolean(MIUI_ID_CHANGED_COMPLETE, false)

        fun fromMiuiOptions(options: Bundle): WidgetIdRemap? {
            if (!hasPendingMiuiRemap(options)) return null
            return of(options.getIntArray(MIUI_OLD_IDS), options.getIntArray(MIUI_NEW_IDS))
        }

        /**
         * Ids that have to be acknowledged, whether or not they need a state copy. Unchanged ids
         * and batches whose arrays cannot be parsed still have to be acknowledged, otherwise MIUI
         * keeps redelivering the same mapping. Falling back to the id named by the broadcast is
         * the only acknowledgement possible when the host omitted the array.
         */
        fun miuiAckIds(options: Bundle, currentAppWidgetId: Int): List<Int> {
            val newIds = options.getIntArray(MIUI_NEW_IDS)?.filter { it > 0 }.orEmpty()
            return if (newIds.isEmpty()) listOf(currentAppWidgetId) else newIds
        }
    }
}
