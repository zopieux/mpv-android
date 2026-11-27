package `is`.xyz.mpv.browser.model

data class FolderCount(
    val fileCount: Int,
    val folderCount: Int,
    val truncated: Boolean,
) {
    val isUseless: Boolean
        get() = !truncated && fileCount == 0
}

object FolderCountFormatter {
    fun format(count: FolderCount): String {
        if (!count.truncated && count.fileCount == 0 && count.folderCount == 0) {
            return "Empty"
        }
        val fileWord = if (count.fileCount == 1) "file" else "files"
        val folderWord = if (count.folderCount == 1) "folder" else "folders"
        val prefix = if (count.truncated) "> " else ""
        return when {
            count.truncated && count.folderCount > 0 ->
                "$prefix${count.fileCount} $fileWord, ${count.folderCount} $folderWord"
            count.fileCount > 0 && count.folderCount > 0 ->
                "$prefix${count.fileCount} $fileWord, ${count.folderCount} $folderWord"
            count.fileCount > 0 ->
                "$prefix${count.fileCount} $fileWord"
            else ->
                "$prefix${count.folderCount} $folderWord"
        }
    }
}
