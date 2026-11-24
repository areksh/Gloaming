package sh.arek.gloaming.notify

import android.app.Notification
import android.content.Context
import androidx.core.app.NotificationManagerCompat

/**
 * Posts [notification], or does nothing where it may not be posted.
 *
 * From Android 13 a notification needs a permission the user may have
 * declined, which is their right and not an error; and a wake that has done
 * all its work must not be brought down by the last line of it. So a refusal
 * is swallowed here, by name, where lint can see it handled - `runCatching`
 * did the same and hid it from the one check that knows which calls need a
 * permission.
 */
internal fun postIfAllowed(context: Context, id: Int, notification: Notification) {
    try {
        NotificationManagerCompat.from(context).notify(id, notification)
    } catch (_: SecurityException) {
        // Not allowed to post. Nothing to do about it from a background wake.
    } catch (_: RuntimeException) {
        // A system service that is going away, or a notification it refuses.
    }
}
