package `is`.xyz.mpv.browser.prefs

import android.os.Bundle
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import `is`.xyz.mpv.R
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

class SavedSortPreference : PreferenceFragmentCompat() {
    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        BrowserServices.init(requireContext())
        preferenceScreen = preferenceManager.createPreferenceScreen(requireContext())
    }

    override fun onResume() {
        super.onResume()
        rebuildList()
    }

    private fun rebuildList() {
        val ctx = requireContext()
        val screen = preferenceScreen
        screen.removeAll()
        val entries = BrowserServices.folderSortStore.listEntries()
        if (entries.isEmpty()) {
            screen.addPreference(
                Preference(ctx).apply {
                    isIconSpaceReserved = false
                    isSelectable = false
                    setTitle(R.string.pref_browser_empty_sorts)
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
                        BrowserServices.folderSortStore.forgetAll()
                        rebuildList()
                    }
                    true
                }
            },
        )

        for (entry in entries) {
            screen.addPreference(
                Preference(ctx).apply {
                    isIconSpaceReserved = false
                    title = entry.displayPath
                    summary = getString(entry.spec.labelRes)
                    setOnPreferenceClickListener {
                        confirmAction(
                            R.string.pref_browser_forget_confirm_title,
                            getString(R.string.pref_browser_forget_confirm_msg, entry.displayPath),
                        ) {
                            BrowserServices.folderSortStore.forget(entry.pathKey)
                            rebuildList()
                        }
                        true
                    }
                },
            )
        }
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

class SavedSmbCredentialsPreference : PreferenceFragmentCompat() {
    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        BrowserServices.init(requireContext())
        preferenceScreen = preferenceManager.createPreferenceScreen(requireContext())
    }

    override fun onResume() {
        super.onResume()
        rebuildList()
    }

    private fun invalidateSmbAndRebuild() {
        BrowserServices.smbClient.invalidateAllSessions()
        BrowserServices.directoryCache.clearAll()
        BrowserServices.folderCountLoader.invalidateRelated(BrowseLocation.Root.pathKey)
        rebuildList()
    }

    private fun rebuildList() {
        val ctx = requireContext()
        val screen = preferenceScreen
        screen.removeAll()
        val entries = BrowserServices.smbCredentialStore.listEntries()
        if (entries.isEmpty()) {
            screen.addPreference(
                Preference(ctx).apply {
                    isIconSpaceReserved = false
                    isSelectable = false
                    setTitle(R.string.pref_browser_empty_creds)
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
                        BrowserServices.smbCredentialStore.forgetAll()
                        invalidateSmbAndRebuild()
                    }
                    true
                }
            },
        )

        for (entry in entries) {
            val userSummary = if (entry.isGuest) {
                getString(R.string.smb_auth_guest)
            } else if (entry.domain.isNotEmpty()) {
                "${entry.domain}\\${entry.username}"
            } else {
                entry.username
            }
            screen.addPreference(
                Preference(ctx).apply {
                    isIconSpaceReserved = false
                    title = entry.displayName
                    summary = userSummary
                    setOnPreferenceClickListener {
                        confirmAction(
                            R.string.pref_browser_forget_confirm_title,
                            getString(R.string.pref_browser_forget_confirm_msg, entry.displayName),
                        ) {
                            BrowserServices.smbCredentialStore.forget(entry.serverKey)
                            invalidateSmbAndRebuild()
                        }
                        true
                    }
                },
            )
        }
    }
}
