package ch.threema.app.offline

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

class PackDownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val pack = OfflinePacks.all(applicationContext).firstOrNull { it.id == inputData.getString(TAG) }
            ?: return@withContext Result.failure()
        try {
            PackInstaller.install(applicationContext, pack) { percent ->
                setProgress(workDataOf(PROGRESS to percent))
            }
            Result.success()
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            if (runAttemptCount < 2) Result.retry() else Result.failure()
        }
    }

    companion object {
        internal const val TAG = "offline-language"
        internal const val PROGRESS = "percent"

        internal fun enqueue(context: Context, pack: LanguagePack, unmeteredOnly: Boolean, replace: Boolean = false) {
            val network = if (unmeteredOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
            val request = OneTimeWorkRequestBuilder<PackDownloadWorker>()
                .setInputData(workDataOf(TAG to pack.id))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
                .addTag(TAG)
                .addTag(pack.id)
                .build()
            val policy = if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
            WorkManager.getInstance(context).enqueueUniqueWork(pack.id, policy, request)
        }
    }
}

internal object PackInstaller {
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val client by lazy { OkHttpClient.Builder().readTimeout(45, TimeUnit.SECONDS).build() }

    suspend fun install(
        context: Context,
        pack: LanguagePack,
        report: suspend (Int) -> Unit = {},
    ) = locks.getOrPut(pack.id) { Mutex() }.withLock {
        val target = pack.folder(context)
        if (target.isDirectory) return@withLock
        val staging = File(target.parentFile, "${target.name}.partial")
        staging.mkdirs()
        var done = 0L
        for (asset in pack.assets) {
            currentCoroutineContext().ensureActive()
            val file = File(staging, asset.name)
            if (pack.id == "shared") {
                // The build verifies the bundled speech assets against speech.tsv.
                context.assets.open("offline/${asset.name}").use { input ->
                    file.outputStream().use { output -> input.copyTo(output) }
                }
                if (file.length() != asset.size) throw IOException("Incomplete speech asset")
                continue
            }
            if (!file.isFile) {
                val part = File(staging, "${asset.name}.download")
                if (part.length() != asset.downloadBytes) {
                    download(asset, part) { bytes ->
                        report(((done + bytes) * 100 / pack.downloadBytes).toInt())
                    }
                }
                verify(asset, part, file)
            }
            done += asset.downloadBytes
        }
        currentCoroutineContext().ensureActive()
        if (!staging.renameTo(target)) throw IOException("Could not install language pack")
    }

    suspend fun remove(context: Context, pack: LanguagePack) {
        locks.getOrPut(pack.id) { Mutex() }.withLock {
            val root = pack.folder(context)
            root.deleteRecursively()
            File(root.parentFile, "${root.name}.partial").deleteRecursively()
        }
    }

    private suspend fun download(asset: ModelAsset, part: File, report: suspend (Long) -> Unit) {
        val offset = part.length()
        val request = Request.Builder().url(asset.url).header("Accept-Encoding", "identity")
        if (offset > 0) request.header("Range", "bytes=$offset-")
        client.newCall(request.build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Download failed: ${response.code}")
            val append = response.code == 206
            var received = if (append) offset else 0L
            var reported = received
            val input = response.body.byteStream()
            FileOutputStream(part, append).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    received += count
                    if (received > asset.downloadBytes) {
                        part.delete()
                        throw IOException("Unexpected model download size")
                    }
                    output.write(buffer, 0, count)
                    if (received - reported >= 1024 * 1024) {
                        report(received)
                        reported = received
                    }
                }
            }
            if (received != asset.downloadBytes) throw IOException("Incomplete model download")
        }
    }

    private suspend fun verify(asset: ModelAsset, part: File, file: File) {
        val raw = File(file.parentFile, "${file.name}.unpacked")
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            part.inputStream().buffered().use { stream ->
                GZIPInputStream(stream).use { input ->
                    raw.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var size = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            size += count
                            if (size > asset.size) throw IOException("Unexpected model size")
                            digest.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                        }
                    }
                }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            if (hash != asset.sha256 || raw.length() != asset.size) throw IOException("Model verification failed")
            if (!raw.renameTo(file)) throw IOException("Cannot store model")
            part.delete()
        } catch (e: IOException) {
            raw.delete()
            part.delete()
            throw e
        }
    }
}
