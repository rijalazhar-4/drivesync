package dev.drivesync.app.clipboard

import android.app.AlertDialog
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import dev.drivesync.app.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ClipboardActivity : AppCompatActivity() {
    private var handled = false

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        handled = true
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    when (intent.action) {
                        COPY -> ClipboardBridge.copyPending(this@ClipboardActivity)
                        SEND -> ClipboardBridge.read(this@ClipboardActivity)?.let {
                            ClipboardBridge.send(this@ClipboardActivity, it, explicit = true)
                        } ?: false
                        else -> false
                    }
                }.getOrDefault(false)
            }
            complete(result)
        }
    }

    private fun complete(success: Boolean) {
        val message = if (!success) R.string.clipboard_unavailable
        else if (intent.action == COPY) R.string.clipboard_copied else R.string.clipboard_sent
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        finish()
    }

    companion object {
        const val SEND = "dev.drivesync.app.clipboard.SEND"
        const val COPY = "dev.drivesync.app.clipboard.COPY"

        fun intent(context: Context, action: String) =
            Intent(context, ClipboardActivity::class.java).setAction(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        fun pending(context: Context, action: String): PendingIntent =
            PendingIntent.getActivity(context, 0, intent(context, action), PendingIntent.FLAG_IMMUTABLE)
    }
}

class ShareClipboardActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val item = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.let(ClipboardBridge::text)
        if (intent.action != Intent.ACTION_SEND || intent.type != "text/plain" || item == null ||
            intent.getBooleanExtra("android.content.extra.IS_SENSITIVE", false) ||
            intent.clipData?.description?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true
        ) {
            finish()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.clipboard_send)
            .setMessage(R.string.clipboard_share_confirm)
            .setPositiveButton(R.string.clipboard_send) { _, _ ->
                val sent = ClipboardBridge.send(this, item, explicit = true)
                Toast.makeText(this, if (sent) R.string.clipboard_sent else R.string.clipboard_unavailable, Toast.LENGTH_SHORT).show()
                finish()
            }
            .setNegativeButton(R.string.btn_cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }
}
