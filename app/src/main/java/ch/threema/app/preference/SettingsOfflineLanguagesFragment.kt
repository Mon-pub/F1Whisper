package ch.threema.app.preference

import android.os.Bundle
import android.text.format.Formatter
import android.view.View
import androidx.lifecycle.lifecycleScope
import androidx.preference.CheckBoxPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.work.WorkInfo
import androidx.work.WorkManager
import ch.threema.app.R
import ch.threema.app.offline.LanguagePack
import ch.threema.app.offline.OfflinePacks
import ch.threema.app.offline.PackDownloadWorker
import ch.threema.app.offline.PackInstaller
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsOfflineLanguagesFragment : ThreemaPreferenceFragment() {
    private val rows = mutableMapOf<LanguagePack, Preference>()
    private var jobs = emptyList<WorkInfo>()

    override fun getPreferenceTitleResource() = R.string.offline_languages

    override fun getPreferenceResource() = R.xml.preference_offline_languages

    override fun initializePreferences() {
        rows.clear()
        val context = requireContext()
        val locale = resources.configuration.locales[0]
        val packs = OfflinePacks.all(context).filter { it.languages.isNotEmpty() }
        fun label(pack: LanguagePack) = pack.languages.joinToString(", ") {
            Locale.forLanguageTag(it).getDisplayName(locale)
        }
        val category = getPref<PreferenceCategory>("offline_speech")
        for (pack in packs.sortedBy { label(it) }) {
            val preference = Preference(context).apply {
                key = pack.id
                title = label(pack)
                isSingleLineTitle = false
                setOnPreferenceClickListener {
                    handleClick(pack)
                    true
                }
            }
            category.addPreference(preference)
            rows[pack] = preference
        }
        getPref<CheckBoxPreference>("offline_unmetered_only").setOnPreferenceChangeListener { _, newValue ->
            rows.keys.filter { activeJob(it) != null }.forEach {
                PackDownloadWorker.enqueue(context, it, newValue as Boolean, replace = true)
            }
            true
        }
        refresh()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        WorkManager.getInstance(requireContext()).getWorkInfosByTagLiveData(PackDownloadWorker.TAG)
            .observe(viewLifecycleOwner) {
                jobs = it
                refresh()
            }
    }

    private fun activeJob(pack: LanguagePack) = jobs.firstOrNull { pack.id in it.tags && !it.state.isFinished }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun handleClick(pack: LanguagePack) {
        val context = requireContext()
        val row = rows.getValue(pack)
        val job = activeJob(pack)
        fun download() = PackDownloadWorker.enqueue(context, pack, getPref<CheckBoxPreference>("offline_unmetered_only").isChecked)
        when {
            job != null -> WorkManager.getInstance(context).cancelWorkById(job.id)
            pack.installed(context) -> MaterialAlertDialogBuilder(context)
                .setMessage(getString(R.string.offline_remove, row.title))
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.remove) { _, _ ->
                    viewLifecycleOwner.lifecycleScope.launch {
                        row.isEnabled = false
                        withContext(Dispatchers.IO) { PackInstaller.remove(context, pack) }
                        row.isEnabled = true
                        refresh()
                    }
                }.show()
            else -> download()
        }
    }

    private fun refresh() {
        val context = requireContext()
        fun size(bytes: Long) = Formatter.formatShortFileSize(context, bytes)
        var stored = 0L
        var pending = 0L
        for ((pack, row) in rows) {
            val job = activeJob(pack)
            if (pack.installed(context)) {
                val installed = pack.folder(context).listFiles()?.sumOf { it.length() } ?: 0L
                stored += installed
                row.summary = getString(R.string.offline_installed, size(installed))
                continue
            }
            val bytes = pack.downloadBytes
            if (job != null) pending += bytes
            row.summary = when {
                job?.state == WorkInfo.State.RUNNING ->
                    getString(R.string.offline_downloading, job.progress.getInt(PackDownloadWorker.PROGRESS, 0))
                job != null -> getString(R.string.offline_pending, size(bytes))
                else -> when (jobs.firstOrNull { pack.id in it.tags }?.state) {
                    WorkInfo.State.CANCELLED -> getString(R.string.offline_paused)
                    WorkInfo.State.FAILED -> getString(R.string.offline_failed)
                    else -> getString(R.string.offline_available, size(bytes))
                }
            }
        }
        getPref<Preference>("offline_storage").summary = getString(R.string.offline_storage, size(stored), size(pending))
    }
}
