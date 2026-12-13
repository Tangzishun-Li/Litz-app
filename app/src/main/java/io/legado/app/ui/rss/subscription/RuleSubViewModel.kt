// SPDX-License-Identifier: GPL-3.0-only
// HapeLee/legado-with-MD3 @ c42f954830ab2c36ca411dc75d88ccf590ab8ce1
// Litz, 2026-12-14: Use plain Kotlin snapshots, transactional bulk changes, bounded errors and Litz navigation.
package io.legado.app.ui.rss.subscription

import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.legado.app.data.entities.RuleSub
import io.legado.app.data.repository.RuleSubscriptionRepository
import io.legado.app.ui.widget.components.list.ListUiState
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class RuleSubViewModel(
    private val repository: RuleSubscriptionRepository,
) : ViewModel() {
    private val problem = MutableStateFlow(false)
    val readFailure = problem.asStateFlow()
    private val searchKey = MutableStateFlow("")
    private val isSearch = MutableStateFlow(false)
    private val selectedIds = MutableStateFlow<Set<Long>>(emptySet())
    private val editingRule = MutableStateFlow<RuleSub?>(null)
    private val _effects = MutableSharedFlow<RuleSubEffect>(extraBufferCapacity = 16)
    val effects = _effects.asSharedFlow()

    val uiState = combine(
        searchKey,
        isSearch,
        selectedIds,
        editingRule,
        repository.observeAll().catch { problem.value = true; emit(emptyList()) },
    ) { query, searching, selected, editor, items ->
        val filtered = if (searching && query.isNotBlank()) {
            items.filter {
                it.name.contains(query, ignoreCase = true) ||
                    it.url.contains(query, ignoreCase = true)
            }
        } else items
        RuleSubUiState(
            items = filtered.toList(),
            selectedIds = selected.toSet(),
            searchKey = query,
            isSearch = searching,
            editingRule = editor,
        )
    }.flowOn(IO).stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        RuleSubUiState(),
    )

    private fun change(action: suspend () -> Unit) {
        viewModelScope.launch(IO) {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _effects.tryEmit(RuleSubEffect.ShowMessage("未能保存订阅，请检查链接是否重复或存储空间是否充足"))
            }
        }
    }

    fun onIntent(intent: RuleSubIntent) {
        when (intent) {
            is RuleSubIntent.ToggleSearch -> {
                isSearch.value = intent.enabled
                if (!intent.enabled) searchKey.value = ""
            }
            is RuleSubIntent.Search -> searchKey.value = intent.query
            is RuleSubIntent.ToggleSelection -> selectedIds.update {
                if (intent.rule.id in it) it - intent.rule.id else it + intent.rule.id
            }
            is RuleSubIntent.Move -> change {
                val rules = repository.all().toMutableList()
                val position = rules.indexOfFirst { it.id == intent.rule.id }
                if (position in rules.indices && position + intent.by in rules.indices) {
                    rules.add(position + intent.by, rules.removeAt(position))
                    repository.update(*rules.mapIndexed { index, rule -> rule.copy(customOrder = index + 1) }.toTypedArray())
                }
            }
            RuleSubIntent.SelectAll -> selectedIds.value = uiState.value.items.map { it.id }.toSet()
            RuleSubIntent.InvertSelection -> {
                val all = uiState.value.items.map { it.id }.toSet()
                selectedIds.update { all - it }
            }
            RuleSubIntent.ClearSelection -> selectedIds.value = emptySet()
            RuleSubIntent.DeleteSelected -> change {
                val selected = selectedIds.value
                repository.deleteAll(uiState.value.items.filter { it.id in selected })
                selectedIds.value = emptySet()
            }
            is RuleSubIntent.Delete -> change { repository.delete(intent.rule) }
            RuleSubIntent.ResetOrder -> change {
                val rules = repository.all()
                repository.update(*rules.mapIndexed { index, rule -> rule.copy(customOrder = index + 1) }.toTypedArray())
            }
            is RuleSubIntent.Edit -> editingRule.value = intent.rule
            RuleSubIntent.Add -> editingRule.value = RuleSub(customOrder = Int.MAX_VALUE)
            RuleSubIntent.DismissEditor -> editingRule.value = null
            is RuleSubIntent.Save -> save(intent.rule)
            is RuleSubIntent.Open -> _effects.tryEmit(RuleSubEffect.OpenRule(intent.rule))
        }
    }

    private fun save(rule: RuleSub) {
        change {
            val existing = kotlinx.coroutines.withContext(IO) { repository.findByUrl(rule.url) }
            if (existing != null && existing.id != rule.id) {
                _effects.tryEmit(
                    RuleSubEffect.ShowMessage(
                        "订阅地址已存在（${existing.name}）"
                    )
                )
                return@change
            }
            kotlinx.coroutines.withContext(IO) { repository.insert(rule) }
            editingRule.value = null
            _effects.tryEmit(RuleSubEffect.Saved(rule))
        }
    }
}

@Stable
data class RuleSubUiState(
    override val items: List<RuleSub> = emptyList(),
    override val selectedIds: Set<Long> = emptySet(),
    override val searchKey: String = "",
    override val isSearch: Boolean = false,
    override val isLoading: Boolean = false,
    val editingRule: RuleSub? = null,
) : ListUiState<RuleSub>

sealed interface RuleSubIntent {
    data class Move(val rule: RuleSub, val by: Int) : RuleSubIntent
    data class ToggleSearch(val enabled: Boolean) : RuleSubIntent
    data class Search(val query: String) : RuleSubIntent
    data class ToggleSelection(val rule: RuleSub) : RuleSubIntent
    data object SelectAll : RuleSubIntent
    data object InvertSelection : RuleSubIntent
    data object ClearSelection : RuleSubIntent
    data object DeleteSelected : RuleSubIntent
    data class Delete(val rule: RuleSub) : RuleSubIntent
    data object ResetOrder : RuleSubIntent
    data object Add : RuleSubIntent
    data class Edit(val rule: RuleSub) : RuleSubIntent
    data object DismissEditor : RuleSubIntent
    data class Save(val rule: RuleSub) : RuleSubIntent
    data class Open(val rule: RuleSub) : RuleSubIntent
}

sealed interface RuleSubEffect {
    data class OpenRule(val rule: RuleSub) : RuleSubEffect
    data class Saved(val rule: RuleSub) : RuleSubEffect
    data class ShowMessage(val message: String) : RuleSubEffect
}
