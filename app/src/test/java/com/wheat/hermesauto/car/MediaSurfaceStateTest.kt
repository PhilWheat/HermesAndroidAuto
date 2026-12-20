package com.wheat.hermesauto.car

import com.wheat.hermesauto.hermes.SessionSummary
import org.junit.Assert.assertEquals
import org.junit.Test

class MediaSurfaceStateTest {

    private fun row(working: Boolean = false) = SessionRow(
        summary = SessionSummary(
            id = "s1",
            title = "Session",
            preview = null,
            lastActiveMs = 1_000L,
            unread = false,
            pinned = false,
            model = null,
            source = "local",
            archived = false,
            hidden = false,
            profile = "default",
        ),
        messages = emptyList(),
        working = working,
    )

    @Test
    fun `listening outranks every other phase`() {
        assertEquals(
            MediaSurfaceState.Phase.LISTENING,
            MediaSurfaceState.compute(CarUiState.Ready(listOf(row(working = true))), listening = true),
        )
        assertEquals(
            MediaSurfaceState.Phase.LISTENING,
            MediaSurfaceState.compute(CarUiState.Error("gateway down"), listening = true),
        )
    }

    @Test
    fun `an error state shows the error phase`() {
        assertEquals(
            MediaSurfaceState.Phase.ERROR,
            MediaSurfaceState.compute(CarUiState.Error("gateway down"), listening = false),
        )
    }

    @Test
    fun `any working row shows the working phase`() {
        assertEquals(
            MediaSurfaceState.Phase.WORKING,
            MediaSurfaceState.compute(
                CarUiState.Ready(listOf(row(), row().copy(summary = row().summary.copy(id = "s2")), row(working = true))),
                listening = false,
            ),
        )
    }

    @Test
    fun `a settled ready list idles`() {
        assertEquals(
            MediaSurfaceState.Phase.IDLE,
            MediaSurfaceState.compute(CarUiState.Ready(listOf(row(), row().copy(summary = row().summary.copy(id = "s2")))), listening = false),
        )
    }

    @Test
    fun `loading idles too — the subtitle carries the difference`() {
        assertEquals(
            MediaSurfaceState.Phase.IDLE,
            MediaSurfaceState.compute(CarUiState.Loading, listening = false),
        )
    }
}