package io.github.yusukeiwaki.rakuminimimamori.parent

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentUi.button
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentUi.card
import io.github.yusukeiwaki.rakuminimimamori.shared.ApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import com.google.android.material.R as MaterialR
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat

class GuardianProfileActivity : AppCompatActivity() {
    private val session by lazy { ParentApp.sessionOf(this) }
    private var deleting = false
    private val pickAvatar = avatarPicker { photo -> session.myId?.let { session.changeAvatar(it, photo) } }
    private val listener: (String) -> Unit = { event ->
        if (event == "family-synced" || event == "avatars-updated") runOnUiThread {
            if (!isDestroyed) render()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        render()
    }

    override fun onStart() {
        super.onStart()
        session.addUiListener(listener)
        render()
    }

    override fun onStop() {
        session.removeUiListener(listener)
        super.onStop()
    }

    private fun render() {
        val id = session.myId ?: run { finish(); return }
        val name = session.myName()
        val root = ParentUi.screenWithBack(this, "保護者プロフィール編集") { finish() }
        val content = ParentUi.scrollRoot(this) {
            profileCard(name, session.avatarFor(id), "保護者のアイコンを変更",
                onIcon = { pickAvatar.launch(arrayOf("image/*")) },
                onName = { editDisplayName("保護者の名前を変更", name, save = session::renameSelf) },
            )
            if (session.canDeleteAccount()) card("DANGER ZONE") {
                button("アカウントを削除", R.style.ParentTextButton, ::confirmAccountDeletion).apply {
                    setTextColor(MaterialColors.getColor(this, MaterialR.attr.colorError))
                    isEnabled = !deleting
                }
            }
        }
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(ParentUi.insetContent(root))
    }
    private fun confirmAccountDeletion() {
        if (deleting) return
        MaterialAlertDialogBuilder(this)
            .setTitle("アカウントを削除しますか？")
            .setMessage("保護者アカウントとプロフィールを削除します。この操作は取り消せません。")
            .setNegativeButton("キャンセル", null)
            .setPositiveButton("アカウントを削除") { _, _ ->
                deleting = true
                render()
                lifecycleScope.launch {
                    try {
                        session.deleteAccount()
                        startActivity(Intent(this@GuardianProfileActivity, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                        finish()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        deleting = false
                        render()
                        val message = if (error is ApiException && error.status == 409)
                            "管理中の子どもがいるため削除できません" else "アカウントを削除できませんでした"
                        Toast.makeText(this@GuardianProfileActivity, message, Toast.LENGTH_LONG).show()
                    }
                }
            }
            .show()
    }

}
