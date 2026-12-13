// SPDX-License-Identifier: GPL-3.0-only
// HapeLee/legado-with-MD3 @ c42f954830ab2c36ca411dc75d88ccf590ab8ce1
// Litz, 2026-12-14: imported from the comic branch, implementation unchanged.
package io.legado.app.ui.widget.components.list

interface ListUiState<T> {
    val items: List<T>
    val selectedIds: Set<Any>
    val searchKey: String
    val isSearch: Boolean
    val isLoading: Boolean
}

data class InteractionState(
    val isSearchMode: Boolean = false,
    val isUploading: Boolean = false,
    val isLoading: Boolean = false
)

interface SelectableItem<T> {
    val id: T
}
