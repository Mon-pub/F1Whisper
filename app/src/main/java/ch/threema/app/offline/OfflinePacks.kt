package ch.threema.app.offline

import android.content.Context
import android.net.ConnectivityManager
import androidx.preference.PreferenceManager
import ch.threema.app.R
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class OfflineLanguageException(message: String) : Exception(message)

internal data class ModelAsset(
    val name: String,
    val downloadBytes: Long,
    val size: Long,
    val sha256: String,
    val url: String,
)

internal data class LanguagePack(
    val id: String,
    val languages: List<String>,
    val assets: List<ModelAsset>,
) {
    val downloadBytes = assets.sumOf { it.downloadBytes }
    val directory = "$id-${assets.joinToString("") { it.sha256.take(8) }}"

    fun folder(context: Context) = File(context.noBackupFilesDir, "languages/$directory")

    fun installed(context: Context) = folder(context).isDirectory
}

object OfflinePacks {
    private const val SPEECH_URL =
        "https://raw.githubusercontent.com/dkaraush/tinyasr/70ba462fabf7683f1da0252f8223a94396aca4f6/models/"
    private var catalogue: List<LanguagePack>? = null

    fun liveEnabled(context: Context): Boolean =
        PreferenceManager.getDefaultSharedPreferences(context).getBoolean("offline_live_enabled", true)

    internal fun initializeInstalledPacks(context: Context) {
        if (File(context.noBackupFilesDir, "languages").isDirectory) all(context)
    }

    // Startup, Settings, first use and persisted download jobs must all see the same
    // version. Finish the migration before exposing any pack to readers or installers.
    @Synchronized
    internal fun all(context: Context): List<LanguagePack> = catalogue ?: readCatalogue(context).also {
        discardObsolete(context, it)
        catalogue = it
    }

    internal fun discardObsolete(context: Context, packs: List<LanguagePack>) {
        val roots = File(context.noBackupFilesDir, "languages").listFiles() ?: return
        val current = packs.mapTo(mutableSetOf()) { it.directory }
        // Include retired translation packs and interrupted downloads from earlier builds.
        val packName = Regex("(?:shared|speech-.+|translation-.+)-(?:[0-9a-f]{8})+")
        for (root in roots) {
            val name = root.name.removeSuffix(".partial")
            if (name !in current && packName.matches(name) && root.isDirectory) {
                root.deleteRecursively()
            }
        }
    }

    private fun readCatalogue(context: Context): List<LanguagePack> {
        val speech = context.assets.open("offline/speech.tsv").bufferedReader().useLines { lines ->
            lines.filterNot { it.isBlank() || it.startsWith("#") }.map {
                val (name, compressed, size, hash) = it.split('\t')
                ModelAsset(name, compressed.toLong(), size.toLong(), hash, "$SPEECH_URL$name.gz")
            }.toList()
        }
        val shared = LanguagePack("shared", emptyList(), speech.filterNot { it.name.endsWith(".tzf") })
        val packs = speech.filter { it.name.endsWith(".tzf") }.map {
            val id = it.name.removeSuffix(".tzf")
            // The other multilingual packs remain current for their own languages.
            // Neither Settings nor the recognizer should offer them for English.
            val languages = id.split('-').filter { code -> code != "en" || id == "en-ru-uk" }
            LanguagePack("speech-$id", languages, listOf(it))
        }
        return listOf(shared) + packs
    }

    internal fun shared(context: Context) = all(context).first()

    internal fun speechPack(context: Context, language: String) =
        all(context).firstOrNull { language in it.languages }

    fun supportedSpeechLanguages(context: Context): List<String> =
        all(context).flatMap { it.languages }.distinct()

    // Interactive requests wait for the same verified installer as Settings, but never
    // queue behind background scheduling constraints or require a second tap.
    internal suspend fun requirePack(
        context: Context,
        pack: LanguagePack,
        label: String,
        onStatus: (String) -> Unit,
    ) = withContext(Dispatchers.IO) {
        if (pack.installed(context)) return@withContext
        val network = context.getSystemService(ConnectivityManager::class.java)
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        if (prefs.getBoolean("offline_unmetered_only", false) && network?.isActiveNetworkMetered == true) {
            throw OfflineLanguageException(context.getString(R.string.offline_need_wifi))
        }
        suspend fun progress(percent: Int) = withContext(Dispatchers.Main) {
            onStatus(context.getString(R.string.offline_fetching, label, percent))
        }
        progress(0)
        try {
            PackInstaller.install(context, pack, ::progress)
        } catch (_: IOException) {
            throw OfflineLanguageException(context.getString(R.string.offline_pack_failed, label))
        }
    }
}
