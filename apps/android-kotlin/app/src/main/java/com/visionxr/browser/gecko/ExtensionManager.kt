package com.visionxr.browser.gecko

import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebExtensionController

/**
 * WebExtensions manager backed by GeckoView's WebExtensionController.
 *
 * Only Mozilla-signed .xpi packages over HTTPS are accepted (unsigned or
 * incompatible extensions are rejected by GeckoView and surfaced with a
 * readable compatibility message). Not every desktop Firefox extension is
 * compatible with GeckoView on Android.
 */
class ExtensionManager(private val runtime: GeckoRuntime) {

    data class ExtensionInfo(
        val raw: WebExtension,
        val id: String,
        val name: String,
        val version: String,
        val description: String,
        val enabled: Boolean,
        val permissions: List<String>,
    )

    private val controller: WebExtensionController get() = runtime.webExtensionController

    fun install(uri: String, onDone: (ok: Boolean, message: String) -> Unit) {
        if (!uri.startsWith("https://")) {
            onDone(false, "Only https:// Mozilla-signed .xpi URLs are allowed.")
            return
        }
        controller.install(uri).accept(
            { ext ->
                val label = ext?.metaData?.name?.takeIf(String::isNotBlank) ?: ext?.id ?: "extension"
                onDone(true, "Installed: $label")
            },
            { err ->
                val msg = err?.message ?: "Unknown installation error"
                onDone(false, "Install failed (must be Mozilla-signed & GeckoView-compatible): $msg")
            },
        )
    }

    fun list(onDone: (List<ExtensionInfo>) -> Unit) {
        controller.list().accept(
            { exts ->
                val infos = (exts ?: emptyList()).map { ext ->
                    val md = ext.metaData
                    ExtensionInfo(
                        raw = ext,
                        id = ext.id,
                        name = md.name?.takeIf(String::isNotBlank) ?: ext.id,
                        version = md.version,
                        description = md.description.orEmpty(),
                        enabled = md.enabled,
                        permissions = md.requiredPermissions.toList(),
                    )
                }
                onDone(infos)
            },
            { _ -> onDone(emptyList()) },
        )
    }

    fun setEnabled(extension: WebExtension, enabled: Boolean, onDone: (String) -> Unit) {
        val result = if (enabled) {
            controller.enable(extension, WebExtensionController.EnableSource.USER)
        } else {
            controller.disable(extension, WebExtensionController.EnableSource.USER)
        }
        val label = extension.metaData.name?.takeIf(String::isNotBlank) ?: extension.id
        result.accept(
            { _ -> onDone(if (enabled) "Enabled $label" else "Disabled $label") },
            { err -> onDone("Failed: ${err?.message ?: "unknown error"}") },
        )
    }

    fun uninstall(extension: WebExtension, onDone: (String) -> Unit) {
        val label = extension.metaData.name?.takeIf(String::isNotBlank) ?: extension.id
        controller.uninstall(extension).accept(
            { _ -> onDone("Removed $label") },
            { err -> onDone("Remove failed: ${err?.message ?: "unknown error"}") },
        )
    }
}
