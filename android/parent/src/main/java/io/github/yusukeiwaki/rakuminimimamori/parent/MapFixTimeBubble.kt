package io.github.yusukeiwaki.rakuminimimamori.parent

import android.widget.TextView
import io.github.yusukeiwaki.rakuminimimamori.shared.LocationFix
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.infowindow.InfoWindow
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal class MapFixTimeBubble(map: MapView) : InfoWindow(R.layout.map_fix_time, map) {
    override fun onOpen(item: Any) {
        val fix = item as LocationFix
        getView().findViewById<TextView>(R.id.map_fix_time).text = formatMapFixTime(fix.measuredAt)
    }

    override fun onClose() = Unit
}

internal fun formatMapFixTime(
    measuredAt: Long,
    now: Instant = Instant.now(),
    zone: ZoneId = ZoneId.systemDefault(),
): String {
    val measured = Instant.ofEpochMilli(measuredAt).atZone(zone)
    val sameDay = measured.toLocalDate() == now.atZone(zone).toLocalDate()
    return measured.format(DateTimeFormatter.ofPattern(if (sameDay) "HH:mm" else "M/d HH:mm", Locale.JAPAN))
}
