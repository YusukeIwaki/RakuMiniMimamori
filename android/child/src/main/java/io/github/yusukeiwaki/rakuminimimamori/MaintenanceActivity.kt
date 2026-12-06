package io.github.yusukeiwaki.rakuminimimamori

import android.app.ActivityManager
import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui.button
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui.centeredLabel
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui.spacer
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui.title

/**
 * メンテナンス中の案内。「見守りに戻る」方向の操作は端末上にあってよい。
 * 入るのは保護者アプリからの署名付き要求だけ (設計書 8章)。
 */
class MaintenanceActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val session = MimamoriApp.sessionOf(this)
        // メンテナンス中はロックタスクを外す
        val am = getSystemService(ActivityManager::class.java)
        android.util.Log.i("MimamoriPolicy", "maintenance onCreate lockState=${am.lockTaskModeState}")
        if (am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE) {
            runCatching { stopLockTask() }
                .onFailure { android.util.Log.w("MimamoriPolicy", "maintenance stopLockTask failed: ${it.message}") }
            android.util.Log.i("MimamoriPolicy", "maintenance after stop lockState=${am.lockTaskModeState}")
        }
        setContentView(Ui.scrollRoot(this) {
            title("メンテナンス中")
            val remain: TextView = centeredLabel("残り約${session.maintenanceRemainingMinutes()}分で見守りに戻ります", 18f)
            remain.contentDescription = "メンテナンス中 残り約${session.maintenanceRemainingMinutes()}分"
            spacer(12)
            button("見守りに戻る") {
                PolicyManager.enterKiosk(this@MaintenanceActivity)
                finish()
            }
        })
    }
}
