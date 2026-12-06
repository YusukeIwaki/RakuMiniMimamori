package io.github.yusukeiwaki.rakuminimimamori.parent

import android.content.DialogInterface
import android.view.WindowManager
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputLayout
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentUi.input
import io.github.yusukeiwaki.rakuminimimamori.shared.ApiException
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal fun AppCompatActivity.editDisplayName(
    title: String,
    current: String,
    save: suspend (String) -> Unit,
) {
    val content = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val padding = dp(context, 24)
        setPadding(padding, 0, padding, 0)
    }
    val field = content.input("表示名").apply {
        setText(current)
        selectAll()
    }
    val inputLayout = content.getChildAt(0) as TextInputLayout
    val dialog = MaterialAlertDialogBuilder(this)
        .setTitle(title)
        .setView(content)
        .setNegativeButton("キャンセル", null)
        .setPositiveButton("保存", null)
        .create()
    dialog.setOnShowListener {
        val positive = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
        val negative = dialog.getButton(DialogInterface.BUTTON_NEGATIVE)
        positive.setOnClickListener {
            val name = field.text.toString().trim()
            if (name.isBlank() || name.codePointCount(0, name.length) > 40) {
                inputLayout.error = "表示名を1〜40文字で入力してください"
                return@setOnClickListener
            }
            inputLayout.error = null
            field.isEnabled = false
            positive.isEnabled = false
            negative.isEnabled = false
            dialog.setCancelable(false)
            lifecycleScope.launch {
                try {
                    save(name)
                    dialog.dismiss()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    inputLayout.error = if (error is ApiException && error.status == 400) {
                        "表示名に使えない文字が含まれています"
                    } else {
                        "表示名を保存できませんでした"
                    }
                    field.isEnabled = true
                    positive.isEnabled = true
                    negative.isEnabled = true
                    dialog.setCancelable(true)
                }
            }
        }
        field.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    }
    dialog.show()
}
