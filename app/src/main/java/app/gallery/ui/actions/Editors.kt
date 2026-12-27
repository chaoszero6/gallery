package app.gallery.ui.actions

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process

/** Opens a photo or video in an editor app: Samsung's own first, otherwise the phone's list of editors. */
object Editors {
    private val SAMSUNG_PHOTO = listOf("com.sec.android.mimage.photoretouching")
    private val SAMSUNG_VIDEO = listOf("com.sec.android.app.vepreload", "com.samsung.app.newtrim")

    /** The Samsung editors among [packages], best first. */
    fun samsungFirst(packages: List<String>, isVideo: Boolean): List<String> {
        val known = if (isVideo) SAMSUNG_VIDEO else SAMSUNG_PHOTO
        return packages.distinct().filter { it in known || it.startsWith("com.sec.") || it.startsWith("com.samsung.") }
            .sortedBy { p -> known.indexOf(p).let { if (it < 0) known.size else it } }
    }

    /** Returns null when an editor opened, otherwise why not. */
    fun open(context: Context, uri: Uri, mime: String, isVideo: Boolean): String? {
        // Android refuses the whole launch if the app hands on a right it does not hold itself, and the app
        // may only write to photos it created. That refusal is what used to show as "No editor app found".
        val canWrite = context.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_WRITE_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED
        val intent = Intent(Intent.ACTION_EDIT).setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or if (canWrite) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
        val found = context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY).map { it.activityInfo }
            .filter { it.exported && it.packageName != context.packageName }
        for (pkg in samsungFirst(found.map { it.packageName }, isVideo)) {
            val a = found.first { it.packageName == pkg }
            if (runCatching { context.startActivity(Intent(intent).setComponent(ComponentName(a.packageName, a.name))) }.isSuccess) return null
        }
        if (found.isEmpty()) return if (isVideo) "No video editor on this phone" else "No photo editor on this phone"
        return try {
            context.startActivity(Intent.createChooser(intent, null))
            null
        } catch (_: ActivityNotFoundException) {
            "No editor app found"
        } catch (e: Exception) {
            "Could not open the editor: ${e.message}"
        }
    }
}
