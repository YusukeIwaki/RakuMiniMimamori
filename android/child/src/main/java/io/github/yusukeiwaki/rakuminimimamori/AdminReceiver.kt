package io.github.yusukeiwaki.rakuminimimamori

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** Device Owner の受け口 (設計書 9章)。 */
class AdminReceiver : DeviceAdminReceiver() {
    override fun onEnabled(context: Context, intent: Intent) {
        Log.i(TAG, "device admin enabled")
    }

    override fun onProfileProvisioningComplete(context: Context, intent: Intent) {
        Log.i(TAG, "provisioning complete")
    }

    private companion object { const val TAG = "MimamoriAdmin" }
}
