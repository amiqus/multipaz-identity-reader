package org.multipaz.identityreader

import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.darwin.Darwin
import org.multipaz.crypto.Algorithm
import org.multipaz.securearea.CreateKeySettings
import org.multipaz.securearea.KeyInfo
import org.multipaz.util.Logger
import platform.Foundation.setValue
import platform.UIKit.UIActivityViewController
import platform.UIKit.UIApplication
import platform.UIKit.UIDevice
import platform.UIKit.UIViewController
import platform.UIKit.popoverPresentationController
import platform.posix.exit

class IOSPlatformUtils: PlatformUtils {
    override val name: String = UIDevice.currentDevice.systemName() + " " + UIDevice.currentDevice.systemVersion

    // No API to do this on iOS
    override val nfcPollingFramesInsertionSupported = false

    // iOS always shows its own NFC sheet, so there's no background scan to guard.
    override val nfcEnabled = true

    // Not checked on iOS yet; CoreBluetooth reports its state asynchronously.
    override val bluetoothEnabled = true

    override val httpClientEngineFactory: HttpClientEngineFactory<*> = Darwin

    override fun exitApp() {
        exit(0)
    }

    override fun deviceReaderKeySettings(): CreateKeySettings =
        CreateKeySettings(algorithm = Algorithm.ESP256)

    override fun describeKeyStorage(keyInfo: KeyInfo): String = "Secure Enclave"

    override fun shareText(subject: String, text: String) {
        val presenter = topViewController() ?: run {
            Logger.w("Platform", "No view controller to share from")
            return
        }
        val activityViewController = UIActivityViewController(listOf(text), null)
        // Mail uses this as the subject line.
        activityViewController.setValue(subject, forKey = "subject")
        // Required on iPad, where the share sheet is a popover.
        activityViewController.popoverPresentationController?.sourceView = presenter.view
        presenter.presentViewController(activityViewController, animated = true, completion = null)
    }

    override val logDirectory: String? = null

    override fun shareFile(fileName: String, mimeType: String, data: ByteArray) {
        Logger.w("Platform", "Sharing isn't supported on iOS yet")
    }

    override fun zip(files: Map<String, ByteArray>): ByteArray {
        throw NotImplementedError("Zip isn't supported on iOS yet")
    }
}

// The view controller currently on screen, which must present anything new.
private fun topViewController(): UIViewController? {
    var controller = UIApplication.sharedApplication.keyWindow?.rootViewController
    while (controller?.presentedViewController != null) {
        controller = controller.presentedViewController
    }
    return controller
}

actual fun getPlatformUtils(): PlatformUtils = IOSPlatformUtils()
