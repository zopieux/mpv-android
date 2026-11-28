package `is`.xyz.mpv.browser.prefs

import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import `is`.xyz.mpv.R
import `is`.xyz.mpv.browser.BrowserServices
import `is`.xyz.mpv.browser.model.BrowseLocation
import `is`.xyz.mpv.browser.model.SortField
import `is`.xyz.mpv.browser.model.SortOrder
import `is`.xyz.mpv.browser.model.SortSpec

class BrowserPreference : PreferenceFragmentCompat() {
    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.pref_browser, rootKey)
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
                    confirmAction(getString(R.string.pref_browser_forget_all), getString(R.string.pref_browser_forget_all_confirm_msg)) {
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
                    summary = formatSortSpec(entry.spec)
                    setOnPreferenceClickListener {
                        confirmAction(
                            getString(R.string.pref_browser_forget_confirm_title),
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

    private fun formatSortSpec(spec: SortSpec): String = when (spec) {
        SortSpec(SortField.NAME, SortOrder.ASC) -> getString(R.string.browser_sort_name_asc)
        SortSpec(SortField.NAME, SortOrder.DESC) -> getString(R.string.browser_sort_name_desc)
        SortSpec(SortField.DATE_MODIFIED, SortOrder.ASC) -> getString(R.string.browser_sort_date_asc)
        SortSpec(SortField.DATE_MODIFIED, SortOrder.DESC) -> getString(R.string.browser_sort_date_desc)
        SortSpec(SortField.SIZE, SortOrder.ASC) -> getString(R.string.browser_sort_size_asc)
        SortSpec(SortField.SIZE, SortOrder.DESC) -> getString(R.string.browser_sort_size_desc)
        else -> getString(R.string.browser_sort_date_desc)
    }

    private fun confirmAction(title: String, message: String, onConfirm: () -> Unit) {
        AlertDialog.Builder(requireContext())
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(R.string.dialog_yes) { _, _ -> onConfirm() }
            .setNegativeButton(R.string.dialog_no, null)
            .show()
    }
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
                    AlertDialog.Builder(ctx)
                        .setTitle(R.string.pref_browser_forget_all)
                        .setMessage(R.string.pref_browser_forget_all_confirm_msg)
                        .setPositiveButton(R.string.dialog_yes) { _, _ ->
                            BrowserServices.smbCredentialStore.forgetAll()
                            BrowserServices.smbClient.invalidateAllSessions()
                            BrowserServices.directoryCache.clearAll()
                            BrowserServices.folderCountLoader.invalidateRelated(BrowseLocation.Root.pathKey)
                            rebuildList()
                        }
                        .setNegativeButton(R.string.dialog_no, null)
                        .show()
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
                        AlertDialog.Builder(ctx)
                            .setTitle(R.string.pref_browser_forget_confirm_title)
                            .setMessage(getString(R.string.pref_browser_forget_confirm_msg, entry.displayName))
                            .setPositiveButton(R.string.dialog_yes) { _, _ ->
                                BrowserServices.smbCredentialStore.forget(entry.serverKey)
                                BrowserServices.smbClient.invalidateAllSessions()
                                BrowserServices.directoryCache.clearAll()
                                BrowserServices.folderCountLoader.invalidateRelated(BrowseLocation.Root.pathKey)
                                rebuildList()
                            }
                            .setNegativeButton(R.string.dialog_no, null)
                            .show()
                        true
                    }
                },
            )
        }
    }
}
