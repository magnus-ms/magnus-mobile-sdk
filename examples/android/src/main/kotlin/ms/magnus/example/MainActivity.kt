package ms.magnus.example

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import ms.magnus.sdk.Magnus
import ms.magnus.sdk.MagnusPurchase
import java.util.Locale

/** A plain `Activity` (no AndroidX): buttons for the SDK calls and a text view for what `config` and `ready` gave. */
class MainActivity : Activity() {
    private lateinit var status: TextView
    private var purchaseCount = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        status = TextView(this).apply { text = "Waiting for config and ready..." }

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            fitsSystemWindows = true
            addView(button("track") { Magnus.track("example_tapped", mapOf("count" to 1, "source" to "button")) })
            addView(button("set user property") { Magnus.set("plan", "premium") })
            addView(button("test purchase (fake fields)") { testPurchase() })
            addView(button("flush") { Magnus.flush() })
            addView(status)
        }
        setContentView(ScrollView(this).apply { addView(column) })

        // Both callbacks arrive on the main thread, once each.
        Magnus.ready { info ->
            show("ready: idfm=${info.idfm}, session=${info.sessionNumber}")
        }
        Magnus.config { config, meta ->
            show("config (${meta.source}): title=${config.getString("title")}, limit=${config.getInt("limit")}")
        }
    }

    private fun button(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        setOnClickListener { _: View -> onClick() }
    }

    /**
     * Made-up fields; a repeated order id is ignored by the SDK, so each tap uses a new one. The order id has the
     * shape of a Google Play one (`GPA.` + 4-4-4-5 digits, 24 characters): SubTruck rejects any other length.
     */
    private fun testPurchase() {
        purchaseCount += 1
        val n = purchaseCount
        val serial = (System.currentTimeMillis() / 1000 % 10_000_000L) * 10 + n % 10
        val digits = String.format(Locale.ROOT, "%017d", serial)
        Magnus.trackPurchase(
            MagnusPurchase.Builder(
                "example.premium.monthly", 9.99, "USD", true,
                "example-purchase-token-${System.currentTimeMillis()}-$n",
            )
                .orderId("GPA.${digits.substring(0, 4)}-${digits.substring(4, 8)}-${digits.substring(8, 12)}-${digits.substring(12)}")
                .build(),
        )
        show("test purchase sent (obfuscatedAccountId=${Magnus.obfuscatedAccountId})")
    }

    private fun show(line: String) {
        if (isDestroyed) return
        status.text = if (status.text.startsWith("Waiting")) line else "${status.text}\n$line"
    }
}
