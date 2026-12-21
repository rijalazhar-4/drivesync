package dev.drivesync.app.clipboard

import android.os.Build
import android.service.quicksettings.TileService

class ClipboardTile : TileService() {
    @Suppress("DEPRECATION")
    override fun onClick() {
        super.onClick()
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(ClipboardActivity.pending(this, ClipboardActivity.SEND))
        } else {
            startActivityAndCollapse(ClipboardActivity.intent(this, ClipboardActivity.SEND))
        }
    }
}
