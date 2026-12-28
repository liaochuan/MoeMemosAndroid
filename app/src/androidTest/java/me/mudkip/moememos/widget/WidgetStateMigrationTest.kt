package me.mudkip.moememos.widget

import android.content.Context
import android.os.Bundle
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.glance.GlanceId
import androidx.glance.appwidget.AppWidgetId
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.state.getAppWidgetState
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.glance.state.PreferencesGlanceStateDefinition
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.random.Random

@RunWith(AndroidJUnit4::class)
class WidgetStateMigrationTest {
    private class TestWidget : GlanceAppWidget() {
        override val stateDefinition = PreferencesGlanceStateDefinition
        override suspend fun provideGlance(context: Context, id: GlanceId) = provideContent { }
    }

    private val key = stringPreferencesKey("test_memo_id")

    // Tests share the app's widget state namespace, so avoid the ids a real widget may use.
    private fun randomWidgetIds(): Pair<Int, Int> =
        Random.nextInt(100_000, 900_000) to Random.nextInt(100_000, 900_000)

    @Test
    fun pendingMiuiRemapRequiresFlagAndUncompletedAck() {
        assertFalse(WidgetIdRemap.hasPendingMiuiRemap(Bundle()))
        assertTrue(
            WidgetIdRemap.hasPendingMiuiRemap(
                Bundle().apply { putBoolean(WidgetIdRemap.MIUI_ID_CHANGED, true) }
            )
        )
        assertFalse(
            WidgetIdRemap.hasPendingMiuiRemap(
                Bundle().apply {
                    putBoolean(WidgetIdRemap.MIUI_ID_CHANGED, true)
                    putBoolean(WidgetIdRemap.MIUI_ID_CHANGED_COMPLETE, true)
                }
            )
        )
    }

    @Test
    fun miuiOptionsYieldRemapOnlyBeforeCompletion() {
        val options = Bundle().apply {
            putBoolean(WidgetIdRemap.MIUI_ID_CHANGED, true)
            putIntArray(WidgetIdRemap.MIUI_OLD_IDS, intArrayOf(1))
            putIntArray(WidgetIdRemap.MIUI_NEW_IDS, intArrayOf(2))
        }
        assertEquals(listOf(1 to 2), WidgetIdRemap.fromMiuiOptions(options)?.pairs)

        options.putBoolean(WidgetIdRemap.MIUI_ID_CHANGED_COMPLETE, true)
        assertNull(WidgetIdRemap.fromMiuiOptions(options))
    }

    @Test
    fun miuiAckIdsKeepUnchangedIdsAndFallBackToTheCurrentWidget() {
        val options = Bundle().apply {
            putIntArray(WidgetIdRemap.MIUI_OLD_IDS, intArrayOf(1, 2))
            putIntArray(WidgetIdRemap.MIUI_NEW_IDS, intArrayOf(1, 3))
        }
        assertEquals(listOf(1, 3), WidgetIdRemap.miuiAckIds(options, currentAppWidgetId = 7))
        assertEquals(listOf(7), WidgetIdRemap.miuiAckIds(Bundle(), currentAppWidgetId = 7))
    }

    @Test
    fun copiesPreferencesToNewWidgetId() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val widget = TestWidget()
        val (oldId, newId) = randomWidgetIds()
        updateAppWidgetState(context, AppWidgetId(oldId)) { it[key] = "memo-1" }

        val migrated = migrateWidgetState(
            context,
            widget,
            WidgetIdRemap.of(intArrayOf(oldId), intArrayOf(newId))!!
        )

        assertEquals(listOf(newId), migrated)
        val prefs = widget.getAppWidgetState<Preferences>(context, AppWidgetId(newId))
        assertEquals("memo-1", prefs[key])
    }

    @Test
    fun copiesOverlappingIdsWithoutOverwritingUnreadSource() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val widget = TestWidget()
        val (firstId, secondId) = randomWidgetIds()
        updateAppWidgetState(context, AppWidgetId(firstId)) { it[key] = "first" }
        updateAppWidgetState(context, AppWidgetId(secondId)) { it[key] = "second" }

        val migrated = migrateWidgetState(
            context,
            widget,
            WidgetIdRemap.of(intArrayOf(firstId, secondId), intArrayOf(secondId, firstId))!!
        )

        assertEquals(listOf(secondId, firstId), migrated)
        val firstPrefs = widget.getAppWidgetState<Preferences>(context, AppWidgetId(firstId))
        val secondPrefs = widget.getAppWidgetState<Preferences>(context, AppWidgetId(secondId))
        assertEquals("second", firstPrefs[key])
        assertEquals("first", secondPrefs[key])
    }

    @Test
    fun skipsWidgetWithoutState() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val (oldId, newId) = randomWidgetIds()
        val migrated = migrateWidgetState(
            context,
            TestWidget(),
            WidgetIdRemap.of(intArrayOf(oldId), intArrayOf(newId))!!
        )
        assertEquals(emptyList<Int>(), migrated)
    }

    @Test
    fun doesNotOverwriteExistingStateWhenOldStateIsEmpty() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val widget = TestWidget()
        val (oldId, newId) = randomWidgetIds()
        updateAppWidgetState(context, AppWidgetId(newId)) { it[key] = "keep" }

        val migrated = migrateWidgetState(
            context,
            widget,
            WidgetIdRemap.of(intArrayOf(oldId), intArrayOf(newId))!!
        )

        assertEquals(emptyList<Int>(), migrated)
        val prefs = widget.getAppWidgetState<Preferences>(context, AppWidgetId(newId))
        assertEquals("keep", prefs[key])
    }
}
