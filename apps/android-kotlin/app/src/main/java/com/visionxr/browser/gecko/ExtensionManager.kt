package com.visionxr.browser.gecko

import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebExtensionController

/**
 * WebExtensions via GeckoView's WebExtensionController. Install accepts
 * an https .xpi URI (Mozilla-signed required by GeckoView — unsigned or
 * arbitrary packages are rejected by the engine with an InstallException,
 * surfaced here as an error string). Nothing is installed silently: the
 * caller always passes an explicit URI the user entered/picked, and no
 * install prompt delegate is customised (we do not fake permission
 * review we cannot show; see README limitations).
 */
class ExtensionManager(private val runtime: GeckoRuntime) {

    private val controller: WebExtensionController get() = runtime.webExtensionController

    fun install(uri: String, onDone: (String) -> Unit) {
        controller.install(uri).accept(
            { ext -> onDone("Installed: ${ext?.id ?: "extension"}") },
            { err -> onDone("Install failed: ${err?.message ?: "unknown error"}") },
        )
    }

    fun list(onDone: (List<WebExtension>) -> Unit) {
        controller.list().accept(
            { exts -> onDone(exts ?: emptyList()) },
            { _ -> onDone(emptyList()) },
        )
    }

    fun setEnabled(extension: WebExtension, enabled: Boolean, onDone: (String) -> Unit) {
        val result = if (enabled) {
            controller.enable(extension, WebExtensionController.EnableSource.USER)
        } else {
            controller.disable(extension, WebExtensionController.EnableSource.USER)
        }
        result.accept(
            { _ -> onDone(if (enabled) "Enabled ${extension.id}" else "Disabled ${extension.id}") },
            { err -> onDone("Failed: ${err?.message ?: "unknown error"}") },
        )
    }

    fun uninstall(extension: WebExtension, onDone: (String) -> Unit) {
        controller.uninstall(extension).accept(
            { _ -> onDone("Removed ${extension.id}") },
            { err -> onDone("Remove failed: ${err?.message ?: "unknown error"}") },
        )
    }
}
