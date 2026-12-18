package io.github.yusukeiwaki.rakuminimimamori

import android.app.ActivityManager
import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui.button
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui.centeredLabel
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui.spacer
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui.title
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * メンテナンス中の案内。「見守りに戻る」方向の操作は端末上にあってよい。
 * 入るのは保護者アプリからの署名付き要求だけ (設計書 8章)。
 */
class MaintenanceActivity : AppCompatActivity() {
    private lateinit var remainingLabel: TextView
    private var countdown: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
            remainingLabel = centeredLabel("", 18f)
            spacer(12)
            button("見守りに戻る") {
                PolicyManager.enterKiosk(this@MaintenanceActivity)
                finish()
            }
        })
    }

    override fun onStart() {
        super.onStart()
        val session = MimamoriApp.sessionOf(this)
        countdown = lifecycleScope.launch {
            // singleTask の画面が再利用されても、最新の再ロック予定を表示する。
            var displayedMinutes: Long? = null
            while (session.mode() == Mode.MAINTENANCE) {
                val minutes = session.maintenanceRemainingMinutes()
                if (minutes != displayedMinutes) {
                    remainingLabel.text = "残り約${minutes}分で見守りに戻ります"
                    remainingLabel.contentDescription = "メンテナンス中 残り約${minutes}分"
                    displayedMinutes = minutes
                }
                delay(1_000)
            }
            finish()
        }
    }

    override fun onStop() {
        countdown?.cancel()
        super.onStop()
    }
}
