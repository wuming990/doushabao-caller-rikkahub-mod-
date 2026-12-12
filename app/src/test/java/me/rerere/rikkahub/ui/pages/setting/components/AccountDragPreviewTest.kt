package me.rerere.rikkahub.ui.pages.setting.components

import java.lang.reflect.Method
import org.junit.Assert
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AccountDragPreviewTest {
    // Original row spans, with an 8 px gap: [20,54], [62,102], [110,190],
    // [198,250], [258,350], [358,382]. Row 2 is the dragged row.
    private val originalCenters = listOf(37f, 82f, 150f, 224f, 304f, 370f)

    @Test
    fun downwardPreviewShiftsOnlyCrossedRowsUp() {
        listOf(0f, 0f, -60.75f, -60.75f, -60.75f, 0f).forEachIndexed { index, expected ->
            assertEquals(
                "row $index", expected,
                previewOffset(index = index, from = 1, to = 4, draggedHeight = 53.5f, gap = 7.25f),
                0f,
            )
        }
    }

    @Test
    fun upwardPreviewShiftsOnlyCrossedRowsDown() {
        listOf(0f, 93.5f, 93.5f, 93.5f, 0f, 0f).forEachIndexed { index, expected ->
            assertEquals(
                "row $index", expected,
                previewOffset(index = index, from = 4, to = 1, draggedHeight = 84f, gap = 9.5f),
                0f,
            )
        }
    }

    @Test
    fun previewAtTheSourceIndexLeavesAllRowsInPlace() {
        for (index in 0..4) {
            assertEquals(
                "row $index", 0f,
                previewOffset(index = index, from = 2, to = 2, draggedHeight = 72f, gap = 10f),
                0f,
            )
        }
    }

    @Test
    fun translationKeepsAnOffCenterGrabUnderThePointer() {
        val translation = dragTranslation(
            pointerY = 95f, grabbedAt = 17f, rowTop = 110f, rowHeight = 80f,
            listTop = 20f, listBottom = 382f,
        )
        assertEquals(-32f, translation, 0f) // The translated top must be 78.
    }

    @Test
    fun translationTracksPageScrollWithAStationaryPointer() {
        val before = dragTranslation(
            pointerY = 159f, grabbedAt = 17f, rowTop = 110f, rowHeight = 80f,
            listTop = 20f, listBottom = 382f,
        )
        val after = dragTranslation(
            pointerY = 159f, grabbedAt = 17f, rowTop = 65f, rowHeight = 80f,
            listTop = -25f, listBottom = 337f,
        )
        // After a 45 px scroll, the translated top is still 142 in window coordinates.
        assertEquals(32f, before, 0f)
        assertEquals(77f, after, 0f)
    }

    @Test
    fun translationClampsTheEntireRowToBothListBounds() {
        val atTop = dragTranslation(
            pointerY = 42f, grabbedAt = 17f, rowTop = 110f, rowHeight = 80f,
            listTop = 35f, listBottom = 325f,
        )
        val atBottom = dragTranslation(
            pointerY = 320f, grabbedAt = 17f, rowTop = 110f, rowHeight = 80f,
            listTop = 35f, listBottom = 325f,
        )
        assertEquals(-75f, atTop, 0f) // Top clamps to 35.
        assertEquals(135f, atBottom, 0f) // Top clamps to 245 so the bottom stays at 325.
    }

    @Test
    fun downwardDropUsesTheBottomEdgeAndFarthestCrossedCenter() {
        assertNull(dropAt(33f)) // Bottom 223 has not crossed center 224.
        assertEquals(3, dropAt(35f)) // Bottom 225 crosses 224; the dragged center is only 185.
        assertEquals(5, dropAt(181f)) // Bottom 371 passes all three centers below the source.
    }

    @Test
    fun upwardDropUsesTheTopEdgeAndFarthestCrossedCenter() {
        assertNull(dropAt(-27f)) // Top 83 has not crossed center 82.
        assertEquals(1, dropAt(-29f)) // Top 81 crosses 82; the dragged center is still 121.
        assertEquals(0, dropAt(-74f)) // Top 36 passes both centers above the source.
    }

    @Test
    fun movingBackFallsBackToANearerTargetThenClearsTheDrop() {
        assertEquals(5, dropAt(181f))
        assertEquals(4, dropAt(115f)) // Bottom 305 is back between 304 and 370.
        assertNull(dropAt(33f)) // Bottom is back above 224 even before reaching the origin.
    }

    @Test
    fun stationaryRowHasNoDropTarget() {
        assertNull(dropAt(0f))
    }

    @Test
    fun nonFiniteDragCoordinatesHaveNoDropTarget() {
        assertNull(dropAt(Float.NaN))
        assertNull(dropAt(Float.POSITIVE_INFINITY))
        assertNull(dropAt(-29f, rowTop = Float.NEGATIVE_INFINITY))
        assertNull(dropAt(35f, rowHeight = Float.POSITIVE_INFINITY))
    }

    @Test
    fun missingOrNonFiniteOriginalCentersCannotBeTargets() {
        for (center in listOf(null, Float.NaN, Float.NEGATIVE_INFINITY)) {
            assertNull(
                "target center $center",
                previewDropIndex(
                    from = 0, rowCount = 2, translation = 35f, rowTop = 110f, rowHeight = 80f,
                    centerY = { index -> if (index == 1) center else 150f },
                ),
            )
        }
    }

    private fun dropAt(translation: Float, rowTop: Float = 110f, rowHeight: Float = 80f): Int? =
        previewDropIndex(
            from = 2, rowCount = originalCenters.size, translation = translation,
            rowTop = rowTop, rowHeight = rowHeight, centerY = { originalCenters[it] },
        )

    private fun previewOffset(index: Int, from: Int, to: Int, draggedHeight: Float, gap: Float): Float =
        previewMethod(
            "accountDragPreviewOffset",
            Int::class.java, Int::class.java, Int::class.java, Float::class.java, Float::class.java,
        ).invoke(null, index, from, to, draggedHeight, gap) as Float

    private fun dragTranslation(
        pointerY: Float,
        grabbedAt: Float,
        rowTop: Float,
        rowHeight: Float,
        listTop: Float,
        listBottom: Float,
    ): Float = previewMethod(
        "accountDragTranslation",
        Float::class.java, Float::class.java, Float::class.java,
        Float::class.java, Float::class.java, Float::class.java,
    ).invoke(null, pointerY, grabbedAt, rowTop, rowHeight, listTop, listBottom) as Float

    private fun previewDropIndex(
        from: Int,
        rowCount: Int,
        translation: Float,
        rowTop: Float,
        rowHeight: Float,
        centerY: (Int) -> Float?,
    ): Int? = previewMethod(
        "accountPreviewDropIndex",
        Int::class.java, Int::class.java, Float::class.java, Float::class.java, Float::class.java,
        Function1::class.java,
    ).invoke(null, from, rowCount, translation, rowTop, rowHeight, centerY) as Int?

    private fun previewMethod(name: String, vararg parameterTypes: Class<*>): Method = try {
        Class.forName("me.rerere.rikkahub.ui.pages.setting.components.AccountDragPreviewKt")
            .getDeclaredMethod(name, *parameterTypes)
            .apply { isAccessible = true }
    } catch (failure: ReflectiveOperationException) {
        Assert.fail("Missing production drag preview API $name: ${failure.message}")
        throw failure // Assert.fail always throws despite its Java void return type.
    }
}
