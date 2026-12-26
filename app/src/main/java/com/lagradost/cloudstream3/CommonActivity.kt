package com.lagradost.cloudstream3

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import java.lang.ref.WeakReference

/** Current-activity ABI used by extensions that need a UI-bound Android context. */
object CommonActivity {
    private var activityReference: WeakReference<Activity>? = null

    var activity: Activity?
        get() = activityReference?.get()
        private set(value) {
            activityReference = value?.let(::WeakReference)
        }

    fun setActivityInstance(newActivity: Activity?) {
        activity = newActivity
    }

    fun showToast(message: String) {
        showToast(message, Toast.LENGTH_SHORT)
    }

    fun showToast(message: String?, duration: Int? = Toast.LENGTH_SHORT) {
        val text = message?.takeIf { it.isNotBlank() } ?: return
        val currentContext = activity ?: CloudStreamApp.context ?: return
        val toastDuration = if (duration == Toast.LENGTH_LONG) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
        Handler(Looper.getMainLooper()).post {
            runCatching {
                Toast.makeText(currentContext, text, toastDuration).show()
            }
        }
    }
}
