package io.github.yusukeiwaki.rakuminimimamori.parent

import android.widget.LinearLayout
import androidx.core.view.WindowCompat
import com.journeyapps.barcodescanner.CaptureActivity
import com.journeyapps.barcodescanner.DecoratedBarcodeView

class QrScannerActivity : CaptureActivity() {
    override fun initializeContent(): DecoratedBarcodeView {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val frame = ParentUi.screenWithBack(this, "QR をスキャン") { finish() }
        val scanner = DecoratedBarcodeView(this)
        frame.addView(scanner, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(ParentUi.insetContent(frame))
        return scanner
    }
}
