package me.rerere.rikkahub.ui.pages.setting.components

import org.junit.Assert.*
import org.junit.Test

class CropRequestIsolationTest {
    private fun locate(name: String) = try {
        Class.forName("me.rerere.rikkahub.ui.components.ai.$name")
    } catch (_: ClassNotFoundException) { throw AssertionError("Crop request ownership is not wired: $name") }

    @Test fun aStaleCropCannotClearANewerRequestEvenIfBothPickedTheSameFile() {
        val type = locate("CropRequestSlot")
        val slot = type.getDeclaredConstructor().newInstance()
        val first = String(charArrayOf('a'))
        val second = String(charArrayOf('a'))
        val open = type.getDeclaredMethod("open", Any::class.java)
        val finish = type.getDeclaredMethod("finish", Any::class.java)
        val current = type.getDeclaredMethod("getCurrent")
        open.invoke(slot, first); assertSame(first, current.invoke(slot))
        open.invoke(slot, second); assertEquals(false, finish.invoke(slot, first))
        assertSame(second, current.invoke(slot)); assertEquals(true, finish.invoke(slot, second)); assertNull(current.invoke(slot))
    }

    @Test fun delayedGalleryCopyCannotDismissTheCameraCropThatStartedAfterIt() {
        val gate = locate("AttachmentPanelCloseGate")
        val instance = gate.getDeclaredConstructor().newInstance()
        val start = gate.getDeclaredMethod("start")
        val complete = gate.getDeclaredMethod("complete", Any::class.java, Function0::class.java)
        var dismissals = 0
        val dismiss: () -> Unit = { dismissals++ }
        val gallery = start.invoke(instance)
        val camera = start.invoke(instance)
        complete.invoke(instance, gallery, dismiss)
        assertEquals(0, dismissals)
        complete.invoke(instance, camera, dismiss)
        complete.invoke(instance, camera, dismiss)
        assertEquals(1, dismissals)
    }

    @Test fun openingTheGalleryChooserRevokesCameraCloseBeforeAnyGalleryFileIsPicked() {
        val gate = locate("AttachmentPanelCloseGate")
        val instance = gate.getDeclaredConstructor().newInstance()
        val camera = gate.getDeclaredMethod("start").invoke(instance)
        gate.getDeclaredMethod("start").invoke(instance)
        val oldDismiss: () -> Unit = { fail("Old camera closes new gallery") }
        gate.getDeclaredMethod("complete", Any::class.java, Function0::class.java).invoke(instance, camera, oldDismiss)
    }

    @Test fun onlyTheLocallyGeneratedJpegCanSupplyAMissingImageType() {
        val pick = locate("CropRequestSlotKt").getDeclaredMethod("croppedJpegMime", String::class.java, Boolean::class.javaPrimitiveType)
        assertEquals("image/jpeg", pick.invoke(null, null, true))
        assertEquals("image/jpeg", pick.invoke(null, "application/octet-stream", true))
        assertEquals("text/plain", pick.invoke(null, "text/plain", false))
        assertNull(pick.invoke(null, null, false))
    }
}
