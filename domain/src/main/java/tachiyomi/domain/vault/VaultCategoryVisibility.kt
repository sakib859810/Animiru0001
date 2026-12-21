package tachiyomi.domain.vault

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** App-process visibility signal consumed by repositories; starts locked and empty. */
object VaultCategoryVisibility {
    data class State(val protectedIds: Set<Long> = emptySet(), val unlocked: Boolean = false) {
        val hiddenIds: Set<Long> get() = if (unlocked) emptySet() else protectedIds
    }

    private val mutableState = MutableStateFlow(State())
    val state: StateFlow<State> = mutableState.asStateFlow()

    fun setProtectedIds(ids: Set<Long>) = mutableState.update { it.copy(protectedIds = ids) }
    fun setUnlocked(unlocked: Boolean) = mutableState.update { it.copy(unlocked = unlocked) }
}
