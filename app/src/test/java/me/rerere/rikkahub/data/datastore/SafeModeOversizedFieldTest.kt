package me.rerere.rikkahub.data.datastore

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.model.Lorebook
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SafeModeOversizedFieldTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private suspend fun withStore(file: File, block: suspend (SettingsStore) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val dataStore = PreferenceDataStoreFactory.create(scope = scope) { file }
            block(SettingsStore(dataStore, scope))
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun `resetting an oversized stored field shrinks it on disk and keeps the rest`() = runBlocking {
        val file = tempFolder.root.resolve("settings.preferences_pb")
        withStore(file) { store ->
            val big = Lorebook(name = "big", description = "x".repeat(200_000))
            store.update { it.copy(lorebooks = listOf(big), titlePrompt = "kept") }

            val (key, chars) = store.largeStoredFieldsFlow(minChars = 100_000).first().single()
            assertEquals(SettingsStore.LOREBOOKS.name, key)
            assertTrue(chars >= 200_000)
        }

        // 和安全模式一样：重启后的第一次写入就是清理
        withStore(file) { restarted ->
            restarted.resetStoredField(SettingsStore.LOREBOOKS.name)
            assertEquals(emptyList<Lorebook>(), restarted.settingsFlow.value.lorebooks)
            assertEquals(emptyList<Pair<String, Int>>(), restarted.largeStoredFieldsFlow(minChars = 100_000).first())
        }

        withStore(file) { reloadedStore ->
            val reloaded = reloadedStore.awaitLoaded()
            assertEquals(emptyList<Lorebook>(), reloaded.lorebooks)
            assertEquals("kept", reloaded.titlePrompt)
        }
    }
}
