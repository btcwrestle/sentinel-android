package com.samourai.sentinel.ui.collectionDetails.send

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.invertedx.hummingbird.URQRView
import com.sparrowwallet.hummingbird.UR
import com.sparrowwallet.hummingbird.registry.RegistryType
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * #706: the review's QR frames were encoded on the caller's thread -
 * the main thread, inside the Compose tap - so a many-input PSBT froze
 * the screen for seconds and the compose bar never drew. The frames are
 * built off the main thread now and handed back on it: setContent
 * returns before any frame exists, and the ready listener fires once,
 * on the main thread, for the latest content only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UrQrFramesOffMainTest {

    // Large enough to need many 40-byte fragments, like a many-input PSBT.
    private fun bigUr(seed: Int): UR =
        UR.fromBytes(RegistryType.CRYPTO_PSBT.type, ByteArray(4000) { (it * seed).toByte() })

    private fun view(): URQRView =
        URQRView(ApplicationProvider.getApplicationContext<Application>())

    private fun idleUntil(timeoutMs: Long = 20_000, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!done() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    @Test
    fun `setContent returns before the frames are built and ready fires after`() {
        val qr = view()
        var ready = 0
        var readyOnMain = true
        qr.setOnFramesReadyListener {
            ready++
            readyOnMain = readyOnMain && Looper.myLooper() == Looper.getMainLooper()
        }
        qr.maxFragmentLength = 40
        qr.setContent(bigUr(3))
        // The encode is off this thread: nothing can have landed yet,
        // because the hand-back is a main-thread message we have not run.
        assertEquals(0, ready)
        idleUntil { ready > 0 }
        assertEquals(1, ready)
        assertEquals(true, readyOnMain)
    }

    @Test
    fun `a superseded build never reports ready - only the latest content does`() {
        val qr = view()
        var ready = 0
        qr.setOnFramesReadyListener { ready++ }
        qr.maxFragmentLength = 40
        qr.setContent(bigUr(3))
        qr.setContent(bigUr(5))
        idleUntil { ready > 0 }
        // Give a stale hand-back a chance to (wrongly) land too.
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertEquals(1, ready)
    }
}
