package me.rerere.rikkahub.ui.components.ai

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.setValue

// v1057: two crop requests may use equal input URIs but never own the same dialog or temporary output.
internal class CropRequestSlot<T : Any> {
    var current: T? by mutableStateOf(null, referentialEqualityPolicy())
        private set

    fun open(request: T): T? = current.also { current = request }

    fun finish(request: T): Boolean {
        if (current !== request) return false
        current = null
        return true
    }
}

internal fun croppedJpegMime(observed: String?, generatedJpeg: Boolean): String? =
    if (generatedJpeg) "image/jpeg" else observed

// v1057: the camera and gallery share the same attachment sheet, so their close permissions compete.
internal class AttachmentPanelCloseGate {
    private var current: Any? = null

    fun start(): Any = Any().also { current = it }

    fun invalidate() { current = null }

    fun complete(request: Any, dismiss: () -> Unit) {
        if (current !== request) return
        invalidate()
        dismiss()
    }
}
