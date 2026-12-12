# 小部件重启后状态迁移 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 手机重启（MIUI 重新分配小部件 id）后，单条 memo 小部件保留已绑定的 memo，不再退回「选择一条 memo」。

**Architecture:** Glance 的每实例状态以 `appWidgetId` 为键存在 `PreferencesGlanceStateDefinition` 里。MIUI 在重启后会按官方协议通过 `onAppWidgetOptionsChanged` 的 `miuiIdChanged` / `miuiOldIds` / `miuiNewIds` 交付 id 迁移；标准备份恢复则走 `onRestored`。新增一个 receiver 基类，在这两个时机把旧 id 的 Preferences 整体复制到新 id，再按协议回写 `miuiIdChangedComplete` / `OPTION_APPWIDGET_RESTORE_COMPLETED` 并刷新小部件。

**Tech Stack:** Kotlin、Jetpack Glance 1.2.0、androidx.datastore preferences、WorkManager（不动）。

**Spec:** 无独立 spec；根因依据为 MIUI 官方《MIUI Widget 数据恢复适配》（`miuiIdChanged` 协议）与 Glance 状态实现（`createUniqueRemoteUiName(appWidgetId)` 作为文件键）。

## Global Constraints

- 不改 Kotlin 包名 / `namespace` / `applicationId`。
- 用户可见文案无新增；若新增必须同时补 `values`、`values-zh-rCN`、`values-zh-rTW`。
- Room schema 不动。
- 本机 Gradle 命令必须显式带 JDK 与 `-PpreferSettingsRepos`：
  `$env:JAVA_HOME="E:\Code\SDK\jdk\corretto-17.0.17"; .\gradlew.bat <task> "-Dorg.gradle.java.home=E:\Code\SDK\jdk\corretto-17.0.17" "-Dorg.gradle.java.installations.auto-download=false" -PpreferSettingsRepos`
- 不 commit / push；只在 worktree 内改文件。
- 单元测试不碰 Android API（无 Robolectric）；`Bundle`、DataStore 相关放 `androidTest`。

## Review Focus

- MIUI 迁移后未写 `miuiIdChangedComplete`：MIUI 会反复投递同一批 id，状态被反复复制或界面反复刷新。
- `miuiOldIds` / `miuiNewIds` 缺失或长度不一致：必须跳过，不能越界。
- 新旧 id 相同：不能复制覆盖自己，也不能误报迁移成功。
- 新 id 无旧状态（用户新加的小部件）：必须跳过，不能用空状态覆盖已有状态。
- 单条 memo 小部件状态里的 `appWidgetId` 仍是旧值：点「memo 已删除，点此重选」会打开失效 id 的配置页。
- 列表小部件的 `filterTag` / `pinnedOnly` / `maxItems` 同样要迁移，否则重启后筛选条件被重置。

---

### Task 1: `WidgetIdRemap` 纯逻辑与单元测试

**Files:**
- Create: `app/src/main/java/me/mudkip/moememos/widget/WidgetIdRemap.kt`
- Test: `app/src/test/java/me/mudkip/moememos/widget/WidgetIdRemapTest.kt`

**Interfaces:**
- Produces:
  - `data class WidgetIdRemap(val oldIds: IntArray, val newIds: IntArray)`
  - `val WidgetIdRemap.pairs: List<Pair<Int, Int>>`（按数组顺序配对，跳过 `old == new`）
  - `WidgetIdRemap.Companion.of(oldIds: IntArray?, newIds: IntArray?): WidgetIdRemap?`
  - `WidgetIdRemap.Companion.fromMiuiOptions(options: Bundle): WidgetIdRemap?`
  - 公开常量：`MIUI_ID_CHANGED`、`MIUI_ID_CHANGED_COMPLETE`、`MIUI_OLD_IDS`、`MIUI_NEW_IDS`（值分别为 `miuiIdChanged`、`miuiIdChangedComplete`、`miuiOldIds`、`miuiNewIds`）

- [ ] **Step 1: 写失败测试**

`WidgetIdRemapTest.kt`：

```kotlin
package me.mudkip.moememos.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WidgetIdRemapTest {
    @Test
    fun pairsSkipsUnchangedIdsAndKeepsOrder() {
        val remap = WidgetIdRemap.of(intArrayOf(11, 12, 13), intArrayOf(21, 12, 23))!!
        assertEquals(listOf(11 to 21, 13 to 23), remap.pairs)
    }

    @Test
    fun ofRejectsEmptyOrMismatchedArrays() {
        assertNull(WidgetIdRemap.of(null, intArrayOf(1)))
        assertNull(WidgetIdRemap.of(intArrayOf(), intArrayOf()))
        assertNull(WidgetIdRemap.of(intArrayOf(1, 2), intArrayOf(3)))
        assertNull(WidgetIdRemap.of(intArrayOf(1), null))
    }

    @Test
    fun ofAcceptsEqualLengthArrays() {
        val remap = WidgetIdRemap.of(intArrayOf(1), intArrayOf(2))!!
        assertEquals(listOf(1 to 2), remap.pairs)
    }
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "me.mudkip.moememos.widget.WidgetIdRemapTest"`（带 Global Constraints 里的参数）
Expected: 编译失败，`Unresolved reference: WidgetIdRemap`。

- [ ] **Step 3: 实现 `WidgetIdRemap`**

```kotlin
package me.mudkip.moememos.widget

import android.os.Bundle

data class WidgetIdRemap(val oldIds: IntArray, val newIds: IntArray) {
    val pairs: List<Pair<Int, Int>>
        get() = oldIds.zip(newIds).filter { (oldId, newId) -> oldId != newId }

    companion object {
        const val MIUI_ID_CHANGED = "miuiIdChanged"
        const val MIUI_ID_CHANGED_COMPLETE = "miuiIdChangedComplete"
        const val MIUI_OLD_IDS = "miuiOldIds"
        const val MIUI_NEW_IDS = "miuiNewIds"

        fun of(oldIds: IntArray?, newIds: IntArray?): WidgetIdRemap? {
            if (oldIds.isNullOrEmpty() || newIds == null || newIds.size != oldIds.size) return null
            return WidgetIdRemap(oldIds, newIds)
        }

        /**
         * MIUI 在重启后会重新分配小部件 id，并把新旧 id 放进 options 交给 provider。
         * 同一批 id 会重复投递，直到 provider 回写 complete 标记为止。
         */
        fun fromMiuiOptions(options: Bundle): WidgetIdRemap? {
            if (!options.getBoolean(MIUI_ID_CHANGED, false)) return null
            if (options.getBoolean(MIUI_ID_CHANGED_COMPLETE, false)) return null
            return of(options.getIntArray(MIUI_OLD_IDS), options.getIntArray(MIUI_NEW_IDS))
        }
    }
}
```

- [ ] **Step 4: 运行测试确认通过**

Run: 同 Step 2
Expected: `BUILD SUCCESSFUL`，`tests=3 failures=0`（见 `app/build/test-results/testDebugUnitTest/*.xml`）。

- [ ] **Step 5: 记录进度（ledger）**

在 `.superpowers/ledger/widget-id-remap.md`（worktree 内，已 gitignore）追加 Task 1 完成与命令输出摘要。

---

### Task 2: 状态复制函数与 receiver 基类

**Files:**
- Create: `app/src/main/java/me/mudkip/moememos/widget/WidgetStatePreservingReceiver.kt`

**Interfaces:**
- Consumes: Task 1 的 `WidgetIdRemap`、`WidgetIdRemap.pairs`、`WidgetIdRemap.fromMiuiOptions`
- Produces:
  - `internal suspend fun migrateWidgetState(context: Context, widget: GlanceAppWidget, remap: WidgetIdRemap, onStateMigrated: (MutablePreferences, Int) -> Unit = { _, _ -> }): List<Int>`
    - 返回真正复制过状态的新 id 列表；无旧状态、异常时跳过并记录 Timber
  - `abstract class WidgetStatePreservingReceiver : GlanceAppWidgetReceiver()`
    - `override fun onRestored(context, oldWidgetIds, newWidgetIds)`
    - `override fun onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)`
    - `protected open fun onStateMigrated(prefs: MutablePreferences, newAppWidgetId: Int)`

- [ ] **Step 1: 实现 `migrateWidgetState`**

放到 `WidgetStatePreservingReceiver.kt`。复制整份 Preferences（星投影 key 需要 unchecked cast），复制完成后调用 `onStateMigrated`，最后只对成功复制的新 id 调 `widget.update` 由基类负责（此函数本身不刷新 UI）：

```kotlin
internal suspend fun migrateWidgetState(
    context: Context,
    widget: GlanceAppWidget,
    remap: WidgetIdRemap,
    onStateMigrated: (MutablePreferences, Int) -> Unit = { _, _ -> }
): List<Int> {
    val migrated = mutableListOf<Int>()
    remap.pairs.forEach { (oldId, newId) ->
        try {
            val oldPrefs = widget.getAppWidgetState<Preferences>(context, AppWidgetId(oldId))
            if (oldPrefs.asMap().isEmpty()) return@forEach
            updateAppWidgetState(context, AppWidgetId(newId)) { prefs ->
                oldPrefs.asMap().forEach { (key, value) ->
                    @Suppress("UNCHECKED_CAST")
                    prefs[key as Preferences.Key<Any>] = value
                }
                onStateMigrated(prefs, newId)
            }
            migrated += newId
        } catch (e: Exception) {
            Timber.tag("WidgetStateMigration").e(e, "Failed to migrate widget state $oldId -> $newId")
        }
    }
    return migrated
}
```

- [ ] **Step 2: 实现基类**

```kotlin
abstract class WidgetStatePreservingReceiver : GlanceAppWidgetReceiver() {
    override fun onRestored(context: Context, oldWidgetIds: IntArray, newWidgetIds: IntArray) {
        super.onRestored(context, oldWidgetIds, newWidgetIds)
        val remap = WidgetIdRemap.of(oldWidgetIds, newWidgetIds) ?: return
        CoroutineScope(Dispatchers.IO).launch {
            val migrated = migrateWidgetState(context, glanceAppWidget, remap) { prefs, id ->
                onStateMigrated(prefs, id)
            }
            markRestoreCompleted(context, migrated)
            migrated.forEach { glanceAppWidget.update(context, AppWidgetId(it)) }
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        val remap = WidgetIdRemap.fromMiuiOptions(newOptions)
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)
        if (remap == null) return
        CoroutineScope(Dispatchers.IO).launch {
            val migrated = migrateWidgetState(context, glanceAppWidget, remap) { prefs, id ->
                onStateMigrated(prefs, id)
            }
            markMiuiRemapComplete(context, migrated, newOptions)
            migrated.forEach { glanceAppWidget.update(context, AppWidgetId(it)) }
        }
    }

    protected open fun onStateMigrated(prefs: MutablePreferences, newAppWidgetId: Int) {}
}
```

同一文件内两个私有辅助函数：

```kotlin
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
            Timber.tag("WidgetStateMigration").e(e, "Failed to mark widget $id restored")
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
            Timber.tag("WidgetStateMigration").e(e, "Failed to mark MIUI widget $id remapped")
        }
    }
}
```

顺序要求：先复制状态 → 再写 complete 标记 → 最后 `update`。MIUI 的文档要求回写 `updateAppWidgetOptions` 后才能 `updateAppWidget`。

- [ ] **Step 3: 编译**

Run: `.\gradlew.bat :app:compileDebugKotlin`（带 Global Constraints 参数）
Expected: `BUILD SUCCESSFUL`。

---

### Task 3: 三个 receiver 接入基类

**Files:**
- Modify: `app/src/main/java/me/mudkip/moememos/widget/SingleMemoGlanceWidgetReceiver.kt`
- Modify: `app/src/main/java/me/mudkip/moememos/widget/MoeMemosGlanceWidgetReceiver.kt`
- Modify: `app/src/main/java/me/mudkip/moememos/widget/MemoryGlanceWidgetReceiver.kt`

**Interfaces:**
- Consumes: Task 2 的 `WidgetStatePreservingReceiver.onStateMigrated(prefs, newAppWidgetId)`
- Produces: 三个 receiver 都继承 `WidgetStatePreservingReceiver`

- [ ] **Step 1: 单条 memo receiver**

`class SingleMemoGlanceWidgetReceiver : WidgetStatePreservingReceiver()`，保留 `onEnabled` / `onDisabled`，新增：

```kotlin
override fun onStateMigrated(prefs: MutablePreferences, newAppWidgetId: Int) {
    // 状态里的 appWidgetId 用于「memo 已删除」提示点击后打开配置页，迁移后必须指向新 id。
    prefs[SingleMemoWidgetKeys.appWidgetId] = newAppWidgetId
}
```

- [ ] **Step 2: 列表与「回忆」receiver**

两个都改为继承 `WidgetStatePreservingReceiver`，其余不变。`MemoryGlanceWidgetReceiver` 无自定义状态，不需要覆盖 `onStateMigrated`。

- [ ] **Step 3: 编译**

Run: `.\gradlew.bat :app:compileDebugKotlin`
Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 4: 快速验证列表小部件筛选状态复制路径**

阅读 `migrateWidgetState` 与 `MoeMemosWidgetKeys`，确认 `filterTag` / `pinnedOnly` / `maxItems` 都在整份 Preferences 复制范围内（它们就是同文件的 key），无需额外代码。

---

### Task 4: `androidTest` 覆盖 Bundle 解析与状态复制

**Files:**
- Create: `app/src/androidTest/java/me/mudkip/moememos/widget/WidgetStateMigrationTest.kt`

**Interfaces:**
- Consumes: `WidgetIdRemap.fromMiuiOptions`、`migrateWidgetState`、`MoeMemosWidgetKeys`
- Produces: 可重复运行的仪器测试类 `WidgetStateMigrationTest`

- [ ] **Step 1: 写测试**

```kotlin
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
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WidgetStateMigrationTest {
    private class TestWidget : GlanceAppWidget() {
        override val stateDefinition = PreferencesGlanceStateDefinition
        override suspend fun provideGlance(context: Context, id: GlanceId) = provideContent { }
    }

    private val key = stringPreferencesKey("test_memo_id")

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
    fun copiesPreferencesToNewWidgetId() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val widget = TestWidget()
        updateAppWidgetState(context, AppWidgetId(9101)) { it[key] = "memo-1" }

        val migrated = migrateWidgetState(
            context,
            widget,
            WidgetIdRemap.of(intArrayOf(9101), intArrayOf(9102))!!
        )

        assertEquals(listOf(9102), migrated)
        val prefs = widget.getAppWidgetState<Preferences>(context, AppWidgetId(9102))
        assertEquals("memo-1", prefs[key])
    }

    @Test
    fun skipsWidgetWithoutState() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val migrated = migrateWidgetState(
            context,
            TestWidget(),
            WidgetIdRemap.of(intArrayOf(9201), intArrayOf(9202))!!
        )
        assertEquals(emptyList<Int>(), migrated)
    }
}
```

- [ ] **Step 2: 确认测试首次失败或直接通过**

Run（先启动模拟器，见 Step 3）：`.\gradlew.bat :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=me.mudkip.moememos.widget.WidgetStateMigrationTest`
Expected: 编译失败（类未实现）或测试通过；失败信息必须指向缺失实现，而不是测试本身写法问题。

- [ ] **Step 3: 在模拟器上运行**

`emulator -list-avds` 已有 `Medium_Phone`。以后台方式启动：

```powershell
& "E:\Code\SDK\android\emulator\emulator.exe" -avd Medium_Phone -no-snapshot-load
```

等 `adb wait-for-device` + `adb shell getprop sys.boot_completed` 为 `1` 后运行 Step 2 的命令。
Expected: `BUILD SUCCESSFUL`，三个用例全部通过。

---

### Task 5: README、整体验证与自审

**Files:**
- Modify: `README.md`（「相对上游的修改点」里的单条 memo 小部件条目）

- [ ] **Step 1: 更新 README**

在该条目末尾补一句用户可感知的结果，例如：
`重启手机后（MIUI 会重新分配小部件 ID）自动保留已绑定的 memo 与列表小部件的筛选条件，不再退回「选择一条 memo」。`

- [ ] **Step 2: 全量单元测试**

Run: `.\gradlew.bat :app:testDebugUnitTest`
Expected: `BUILD SUCCESSFUL`，无新增失败。

- [ ] **Step 3: 构建 Debug APK**

Run: `.\gradlew.bat :app:assembleDebug`
Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 4: 自审**

逐块读 `git diff`，按 dev-rules 规则七检查：需求覆盖、空/异常路径（空数组、长度不一致、同 id、无旧状态）、状态文件读写失败、`onRestored` 与 MIUI 路径重复触发、README 文案、无调试痕迹。

- [ ] **Step 5: 导出 patch**

```powershell
$repo = "E:\Code\android\MoeMemosAndroid"
$worktree = "$repo\.worktree\widget-id-remap"
git -C $worktree add -N .
git -C $worktree diff --binary HEAD "--output=$repo\.git\agent-patches\widget-id-remap.patch"
```

报告 patch 路径、测试命令输出摘要、未验证项（真机 MIUI 重启未复现，需用户实测）。

---

## 已知限制

- 真机 MIUI 的 id 迁移广播无法在本地构造；`onAppWidgetOptionsChanged` 的 MIUI 分支只能靠官方协议与代码审阅保证，最终需用户重启手机验证。
- 模拟器不是 MIUI，`WidgetStateMigrationTest` 只覆盖状态复制与 options 解析，不覆盖 MIUI 投递时序。
