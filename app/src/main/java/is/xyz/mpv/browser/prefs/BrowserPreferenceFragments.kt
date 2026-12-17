package `is`.xyz.mpv.browser.prefs

import android.os.Bundle
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import `is`.xyz.mpv.R
import `is`.xyz.mpv.VideoRotation
import `is`.xyz.mpv.VideoViewportScale
import `is`.xyz.mpv.browser.BrowserServices
import `is`.xyz.mpv.browser.model.BrowseLocation
import `is`.xyz.mpv.browser.ui.labelRes
import `is`.xyz.mpv.sync.SyncDeviceIdentity

class BrowserPreference : PreferenceFragmentCompat() {
    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.pref_browser, rootKey)
        findPreference<EditTextPreference>(SyncDeviceIdentity.PREF_DEVICE_NAME)?.apply {
            val defaultName = SyncDeviceIdentity.defaultDeviceName(requireContext())
            summaryProvider = Preference.SummaryProvider<EditTextPreference> { pref ->
                val custom = pref.text?.trim()
                if (custom.isNullOrEmpty()) getString(R.string.pref_sync_device_name_default, defaultName) else custom
            }
            setOnBindEditTextListener { editText ->
                editText.hint = defaultName
                editText.setSingleLine()
            }
        }
    }
}

abstract class ForgettableEntriesPreference : PreferenceFragmentCompat() {
    protected data class EntryRow(
        val key: String,
        val title: String,
        val summary: String,
    )

    @get:StringRes
    protected abstract val emptyTitleRes: Int

    protected abstract fun loadRows(): List<EntryRow>
    protected abstract fun onForgetOne(key: String)
    protected abstract fun onForgetAll()

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        BrowserServices.init(requireContext())
        preferenceScreen = preferenceManager.createPreferenceScreen(requireContext())
    }

    override fun onResume() {
        super.onResume()
        rebuildList()
    }

    protected fun rebuildList() {
        val ctx = requireContext()
        val screen = preferenceScreen
        screen.removeAll()
        val rows = loadRows()
        if (rows.isEmpty()) {
            screen.addPreference(
                Preference(ctx).apply {
                    isIconSpaceReserved = false
                    isSelectable = false
                    setTitle(emptyTitleRes)
                },
            )
            return
        }

        screen.addPreference(
            Preference(ctx).apply {
                isIconSpaceReserved = false
                setTitle(R.string.pref_browser_forget_all)
                setOnPreferenceClickListener {
                    confirmAction(R.string.pref_browser_forget_all, getString(R.string.pref_browser_forget_all_confirm_msg)) {
                        onForgetAll()
                        rebuildList()
                    }
                    true
                }
            },
        )

        for (row in rows) {
            screen.addPreference(
                Preference(ctx).apply {
                    isIconSpaceReserved = false
                    title = row.title
                    summary = row.summary
                    setOnPreferenceClickListener {
                        confirmAction(
                            R.string.pref_browser_forget_confirm_title,
                            getString(R.string.pref_browser_forget_confirm_msg, row.title),
                        ) {
                            onForgetOne(row.key)
                            rebuildList()
                        }
                        true
                    }
                },
            )
        }
    }
}

class SavedSortPreference : ForgettableEntriesPreference() {
    override val emptyTitleRes: Int get() = R.string.pref_browser_empty_sorts

    override fun loadRows(): List<EntryRow> =
        BrowserServices.folderSortStore.listEntries().map { entry ->
            EntryRow(entry.pathKey, entry.displayPath, getString(entry.spec.labelRes))
        }

    override fun onForgetOne(key: String) {
        BrowserServices.folderSortStore.forget(key)
    }

    override fun onForgetAll() {
        BrowserServices.folderSortStore.forgetAll()
    }
}

class SavedVideoModesPreference : ForgettableEntriesPreference() {
    override val emptyTitleRes: Int get() = R.string.pref_browser_empty_video_modes

    override fun loadRows(): List<EntryRow> =
        BrowserServices.videoDisplayStore.listEntries().map { entry ->
            val parts = buildList {
                if (entry.mode.rotation != VideoRotation.NORMAL) add(getString(entry.mode.rotation.labelRes))
                if (entry.mode.scale != VideoViewportScale.Normal) add(getString(entry.mode.scale.labelRes))
            }
            EntryRow(entry.pathKey, entry.displayPath, parts.joinToString(" · "))
        }

    override fun onForgetOne(key: String) {
        BrowserServices.videoDisplayStore.forget(key)
    }

    override fun onForgetAll() {
        BrowserServices.videoDisplayStore.forgetAll()
    }
}

private fun PreferenceFragmentCompat.confirmAction(
    @StringRes titleRes: Int,
    message: String,
    onConfirm: () -> Unit,
) {
    AlertDialog.Builder(requireContext())
        .setTitle(titleRes)
        .setMessage(message)
        .setPositiveButton(R.string.dialog_yes) { _, _ -> onConfirm() }
        .setNegativeButton(R.string.dialog_no, null)
        .show()
}

class SavedSmbCredentialsPreference : ForgettableEntriesPreference() {
    override val emptyTitleRes: Int get() = R.string.pref_browser_empty_creds

    private fun invalidateSmb() {
        BrowserServices.smbClient.invalidateAllSessions()
        BrowserServices.directoryCache.clearAll()
        BrowserServices.folderCountLoader.invalidateRelated(BrowseLocation.Root.pathKey)
    }

    override fun loadRows(): List<EntryRow> =
        BrowserServices.smbCredentialStore.listEntries().map { entry ->
            val userSummary = if (entry.isGuest) {
                getString(R.string.smb_auth_guest)
            } else if (entry.domain.isNotEmpty()) {
                "${entry.domain}\\${entry.username}"
            } else {
                entry.username
            }
            EntryRow(entry.serverKey, entry.displayName, userSummary)
        }

    override fun onForgetOne(key: String) {
        BrowserServices.smbCredentialStore.forget(key)
        invalidateSmb()
    }

    override fun onForgetAll() {
        BrowserServices.smbCredentialStore.forgetAll()
        invalidateSmb()
    }
}
