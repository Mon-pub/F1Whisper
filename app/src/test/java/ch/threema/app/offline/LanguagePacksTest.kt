package ch.threema.app.offline

import android.content.Context
import android.content.SharedPreferences
import android.content.res.AssetManager
import android.net.ConnectivityManager
import ch.threema.app.R
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.io.IOException
import java.util.zip.GZIPOutputStream
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class LanguagePacksTest {
    @Test
    fun `English requires its own current pack even when a download is blocked`() = runTest {
        val directory = createTempDirectory().toFile()
        try {
            val assets = mockk<AssetManager>()
            every { assets.open(any<String>()) } answers { File("assets", firstArg<String>()).inputStream() }
            val context = mockk<Context>()
            every { context.assets } returns assets
            every { context.noBackupFilesDir } returns directory
            val network = mockk<ConnectivityManager>()
            every { network.isActiveNetworkMetered } returns true
            every { context.getSystemService(ConnectivityManager::class.java) } returns network
            val prefs = mockk<SharedPreferences>()
            every { context.packageName } returns "app"
            every { context.getSharedPreferences(any(), any()) } returns prefs
            every { prefs.getBoolean("offline_unmetered_only", false) } returns true
            every { context.getString(R.string.offline_need_wifi) } returns "unmetered"

            for (code in listOf("es", "fa", "km")) {
                val pack = assertNotNull(OfflinePacks.speechPack(context, code))
                pack.folder(context).mkdirs()
                assertFalse("en" in pack.languages)
            }
            val english = assertNotNull(OfflinePacks.speechPack(context, "en"))
            assertEquals("speech-en-ru-uk", english.id)
            assertFalse(english.installed(context))
            val failure = assertFailsWith<OfflineLanguageException> {
                OfflinePacks.requirePack(context, english, "English") { error("Metered download") }
            }
            assertEquals("unmetered", failure.message)
            english.folder(context).mkdirs()
            OfflinePacks.requirePack(context, english, "English") { error("Unnecessary update") }
            assertTrue(assertNotNull(OfflinePacks.speechPack(context, "es")).installed(context))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `upgrade removes installed and partial translation files without losing speech models`() {
        val directory = createTempDirectory().toFile()
        try {
            val assets = mockk<AssetManager>()
            every { assets.open(any<String>()) } answers { File("assets", firstArg<String>()).inputStream() }
            val context = mockk<Context>()
            every { context.assets } returns assets
            every { context.noBackupFilesDir } returns directory
            val root = directory.resolve("languages")
            val retired = root.resolve("translation-ar-4b45f14d7b7af02851b4ee3f2b719481ae659d708d93c54a")
            val partial = root.resolve("${retired.name}.partial")
            retired.resolve("ar-en").mkdirs()
            retired.resolve("ar-en/model.aren.intgemm.alphas.bin").writeText("old")
            partial.resolve("en-ar").mkdirs()
            partial.resolve("en-ar/vocab.enar.spm.download").writeText("unfinished")
            val speech = root.resolve("speech-ar-9d710427").apply { mkdirs() }
            speech.resolve("ar.tzf").writeText("installed")

            val packs = OfflinePacks.all(context)
            OfflinePacks.discardObsolete(context, packs)
            assertFalse(retired.exists())
            assertFalse(partial.exists())
            assertTrue(packs.none { it.id.startsWith("translation-") })
            assertEquals(65, OfflinePacks.supportedSpeechLanguages(context).size)
            val arabic = assertNotNull(OfflinePacks.speechPack(context, "ar"))
            assertEquals("installed", arabic.folder(context).resolve("ar.tzf").readText())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `obsolete speech and shared packs are discarded while current partial downloads can resume`() {
        val directory = createTempDirectory().toFile()
        try {
            val assets = mockk<AssetManager>()
            every { assets.open(any<String>()) } answers { File("assets", firstArg<String>()).inputStream() }
            val context = mockk<Context>()
            every { context.assets } returns assets
            every { context.noBackupFilesDir } returns directory
            val packs = OfflinePacks.all(context)
            val arabic = assertNotNull(OfflinePacks.speechPack(context, "ar"))
            val english = assertNotNull(OfflinePacks.speechPack(context, "en"))
            val root = directory.resolve("languages")
            val obsolete = listOf("shared-f6f4407b866dcbc2", "speech-ar-00000000", "speech-en-ru-uk-00000000.partial")
            for (name in obsolete) root.resolve(name).mkdirs()
            arabic.folder(context).mkdirs()
            val partial = root.resolve("${english.directory}.partial").apply { mkdirs() }
            partial.resolve("en-ru-uk.tzf.download").writeText("first bytes")
            repeat(2) { OfflinePacks.discardObsolete(context, packs) }
            assertTrue(obsolete.none { root.resolve(it).exists() })
            assertTrue(arabic.installed(context))
            assertFalse(english.installed(context))
            assertEquals("first bytes", partial.resolve("en-ru-uk.tzf.download").readText())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `staged speech download is verified and installed offline only when its checksum matches`() = runTest {
        val directory = createTempDirectory().toFile()
        try {
            val context = mockk<Context>()
            every { context.noBackupFilesDir } returns directory
            val sha256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
            val staging = directory.resolve("languages/speech-ar-ba7816bf.partial").apply { mkdirs() }
            val download = staging.resolve("ar.tzf.download")
            fun stage(text: String) {
                GZIPOutputStream(download.outputStream()).use { it.write(text.toByteArray()) }
            }
            stage("bad")
            val asset = ModelAsset("ar.tzf", download.length(), 3, sha256, "https://example.invalid/ar.tzf.gz")
            val pack = LanguagePack("speech-ar", listOf("ar"), listOf(asset))
            assertFailsWith<IOException> { PackInstaller.install(context, pack) }
            assertFalse(pack.installed(context))
            assertFalse(download.exists())

            stage("abc")
            PackInstaller.install(context, pack)
            assertEquals("abc", pack.folder(context).resolve("ar.tzf").readText())
            assertFalse(staging.exists())
            PackInstaller.remove(context, pack)
            assertFalse(pack.installed(context))
        } finally {
            directory.deleteRecursively()
        }
    }
}
