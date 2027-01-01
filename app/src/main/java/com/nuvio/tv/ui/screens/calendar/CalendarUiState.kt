package com.nuvio.tv.ui.screens.calendar

import com.nuvio.tv.core.calendar.CalendarAgenda

sealed interface CalendarUiState {
    data object Loading : CalendarUiState
    data object EmptyNoSeries : CalendarUiState
    data object EmptyNothingAhead : CalendarUiState
    data class Error(val message: String?) : CalendarUiState
    data class Content(val agenda: CalendarAgenda) : CalendarUiState
}
