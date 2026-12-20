package com.wheat.hermesauto.car

/**
 * The one phase the car surface shows, folded from the session state and the
 * dictation controller. Pure so the mapping is unit-testable; the media
 * service turns a phase into metadata and playback state.
 */
object MediaSurfaceState {

    enum class Phase {
        /** Sessions listed, nothing happening: the play button means "talk". */
        IDLE,

        /** The microphone is open; the car's main button is stop (cancel). */
        LISTENING,

        /** A turn is in flight at the gateway: the card shows the spinner. */
        WORKING,

        /** Nothing can be shown (no config, gateway down, auth failed). */
        ERROR,
    }

    fun compute(ui: CarUiState, listening: Boolean): Phase = when {
        // The driver is talking right now — nothing else outranks that.
        listening -> Phase.LISTENING
        ui is CarUiState.Error -> Phase.ERROR
        ui is CarUiState.Ready && ui.rows.any { it.working } -> Phase.WORKING
        // Loading and a settled ready list both idle; the subtitle differs.
        else -> Phase.IDLE
    }
}