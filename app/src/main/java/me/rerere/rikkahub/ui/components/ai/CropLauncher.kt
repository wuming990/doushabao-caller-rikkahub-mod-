package me.rerere.rikkahub.ui.components.ai

import kotlinx.coroutines.CancellationException
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.common.android.Logging
import me.rerere.common.android.appTempFolder
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.ui.crop.ImageCropDialog
import me.rerere.ui.toast.ToastType
import java.io.File
import java.io.IOException

/**
 * 返回一个打开裁剪对话框的函数。裁好的图片先写成临时的 JPEG 交给 [onCroppedImageReady]，回调结束后删除；
 * 不管裁剪完成还是取消，最后都会调用 [onCleanup]。
 *
 * @param aspectRatio 固定的宽高比（宽 / 高），为空时可以自由裁剪
 */
@Composable
internal fun useCropLauncher(
    onCroppedImageReady: suspend (Uri) -> Unit,
    onCleanup: (() -> Unit)? = null,
    aspectRatio: Float? = null,
): (Uri) -> Unit {
    val open = useScopedCropLauncher(aspectRatio)
    return { uri -> open(uri, onCleanup, onCroppedImageReady) }
}

private class CropRequest(val source: Uri, val cleanup: (() -> Unit)?, val ready: suspend (Uri) -> Unit)

@Composable
internal fun useScopedCropLauncher(aspectRatio: Float? = null): (Uri, (() -> Unit)?, suspend (Uri) -> Unit) -> Unit {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val requests = remember { CropRequestSlot<CropRequest>() }

    fun finish(request: CropRequest) {
        if (requests.finish(request)) request.cleanup?.invoke()
    }
    DisposableEffect(requests) { onDispose { requests.current?.let(::finish) } }

    requests.current?.let { request -> key(request) {
        // The current dialog is independent of older copies that may still be finishing.
        var saving by remember { mutableStateOf(false) }
        ImageCropDialog(
            image = request.source,
            aspectRatio = aspectRatio,
            onDismiss = { finish(request) },
            onConfirm = { bitmap ->
                if (saving || requests.current !== request) return@ImageCropDialog
                saving = true
                scope.launch {
                    var ownedOutput: File? = null
                    try {
                        val jpeg = withContext(Dispatchers.IO) {
                            File.createTempFile("crop_output_", ".jpg", context.appTempFolder).also { file ->
                                ownedOutput = file
                                val encoded = file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
                                if (!encoded) throw IOException("Could not encode cropped image")
                            }
                        }
                        request.ready(jpeg.toUri()) // The consumer owns this read until its callback returns.
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (error: Exception) {
                        Logging.log("CropLauncher", "crop failed: ${error.javaClass.simpleName}")
                        toaster.show("Failed to crop image: ${error.message ?: "unknown error"}", type = ToastType.Error)
                    } finally {
                        ownedOutput?.delete()
                        saving = false
                        finish(request)
                    }
                }
            },
        )
    } }

    return { source, cleanup, ready -> requests.open(CropRequest(source, cleanup, ready))?.cleanup?.invoke() }
}
