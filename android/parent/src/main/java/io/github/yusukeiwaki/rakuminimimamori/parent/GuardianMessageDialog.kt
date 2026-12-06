package io.github.yusukeiwaki.rakuminimimamori.parent

import android.content.DialogInterface
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputLayout
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentUi.input
import io.github.yusukeiwaki.rakuminimimamori.shared.GuardianMessage
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal fun AppCompatActivity.showGuardianMessageDialog(childName: String, send: suspend (String) -> Unit) {
    val content = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val inset = dp(context, 24)
        setPadding(inset, 0, inset, 0)
    }
    val input = content.input("メッセージ")
    val field = content.getChildAt(0) as TextInputLayout
    field.helperText = "子ども端末のメッセージ画面に表示されます。120文字まで入力できます。"
    val dialog = MaterialAlertDialogBuilder(this)
        .setTitle("$childName にメッセージを残す")
        .setView(content)
        .setNegativeButton("キャンセル", null)
        .setPositiveButton("送信", null)
        .create()
    dialog.setOnShowListener {
        val positive = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
        val negative = dialog.getButton(DialogInterface.BUTTON_NEGATIVE)
        positive.setOnClickListener {
            val text = GuardianMessage.normalize(input.text.toString())
            if (text == null) {
                field.error = "メッセージを1〜120文字で入力してください"
                return@setOnClickListener
            }
            field.error = null
            input.isEnabled = false
            positive.isEnabled = false
            negative.isEnabled = false
            dialog.setCancelable(false)
            lifecycleScope.launch {
                try {
                    send(text)
                    dialog.dismiss()
                    Toast.makeText(this@showGuardianMessageDialog, "メッセージを残しました", Toast.LENGTH_SHORT).show()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    field.error = "メッセージを送信できませんでした"
                    input.isEnabled = true
                    positive.isEnabled = true
                    negative.isEnabled = true
                    dialog.setCancelable(true)
                }
            }
        }
        input.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    }
    dialog.show()
}
