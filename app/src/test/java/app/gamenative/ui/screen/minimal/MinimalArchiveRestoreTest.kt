package app.gamenative.ui.screen.minimal

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.gamenative.PluviaApp
import app.gamenative.db.PluviaDatabase
import com.winlator.container.Container
import com.winlator.xenvironment.ImageFs
import dagger.hilt.android.EntryPointAccessors
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = PluviaApp::class)
class MinimalArchiveRestoreTest {
    private val gameId = 123456
    private lateinit var context: Context
    private lateinit var db: PluviaDatabase
    private lateinit var dir: File
    private lateinit var save: File

    @Before fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = EntryPointAccessors.fromApplication(context, MinimalArchive.ArchiveEntryPoint::class.java).database()
        dir = File(ImageFs.find(context).rootDir, "home/${ImageFs.USER}-STEAM_$gameId").apply { mkdirs() }
        Container("STEAM_$gameId").apply {
            setRootDir(dir)
            name = "Test"
            saveData()
        }
        save = File(dir, ".wine/drive_c/users/xuser/save.dat").apply {
            parentFile!!.mkdirs()
            writeText("progress")
        }
        // A sync has downloaded that save.
        runBlocking {
            db.appChangeNumbersDao().insert(gameId, 7L)
            db.appFileChangeListsDao().insert(gameId, emptyList())
        }
    }

    @Test fun leavesAContainerThatIsNotArchivedAlone() = runBlocking {
        assertFalse(MinimalArchive.isArchived(context, gameId))
        assertTrue(MinimalArchive.restore(context, gameId))
        assertEquals("progress", save.readText())
        assertEquals(7L, db.appChangeNumbersDao().getByAppId(gameId)?.changeNumber)
    }

    @Test fun forgetsTheSyncStateWithTheSavesItDeletes() = runBlocking {
        // Archived, but something launched it anyway: a partial prefix with synced saves in it.
        File(dir, ".archived").createNewFile()
        assertTrue(MinimalArchive.isArchived(context, gameId))
        // There's no container pattern to rebuild from in a unit test, only what happens before that counts here.
        runCatching { MinimalArchive.restore(context, gameId) }
        assertFalse(save.exists())
        assertNull(db.appChangeNumbersDao().getByAppId(gameId))
        assertNull(db.appFileChangeListsDao().getByAppId(gameId))
    }
}
