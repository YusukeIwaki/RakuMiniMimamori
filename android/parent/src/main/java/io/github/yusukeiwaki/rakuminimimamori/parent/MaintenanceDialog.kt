package io.github.yusukeiwaki.rakuminimimamori.parent

import android.content.Context
import android.content.DialogInterface
import android.text.InputType
import android.view.WindowManager
import android.widget.LinearLayout
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputLayout
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentUi.input
import io.github.yusukeiwaki.rakuminimimamori.shared.MaintenanceDuration
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui.dp

internal fun showMaintenanceDialog(context: Context, onStart: (Int) -> Unit) {
    val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        val inset = dp(context, 24)
        setPadding(inset, 0, inset, 0)
    }
    val duration = content.input("メンテナンス時間（分）").apply {
        inputType = InputType.TYPE_CLASS_NUMBER
        setText(MaintenanceDuration.DEFAULT_MINUTES.toString())
        selectAll()
    }
    val field = content.getChildAt(0) as TextInputLayout
    val dialog = MaterialAlertDialogBuilder(context)
        .setTitle("メンテナンスモード")
        .setView(content)
        .setPositiveButton("開始", null)
        .setNegativeButton("キャンセル", null)
        .create()
    dialog.setOnShowListener {
        duration.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val minutes = MaintenanceDuration.parse(duration.text.toString())
            if (minutes == null) {
                val range = MaintenanceDuration.allowedMinutes
                field.error = "${range.first}〜${range.last}分で入力してください"
            } else {
                dialog.dismiss()
                onStart(minutes)
            }
        }
    }
    dialog.show()
}
