package com.spentia.app.ui.rules

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.spentia.app.SpentIAApp
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.MerchantRuleEntity
import com.spentia.app.data.repository.CategoryRepository
import com.spentia.app.data.repository.ExpenseRepository
import com.spentia.app.data.repository.MerchantRuleRepository
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class RulesUiState(
    val rules: List<MerchantRuleEntity> = emptyList(),
    val categories: List<CategoryEntity> = emptyList(),
    val categoriesById: Map<Long, CategoryEntity> = emptyMap()
)

class RulesViewModel(
    private val ruleRepository: MerchantRuleRepository,
    private val expenseRepository: ExpenseRepository,
    categoryRepository: CategoryRepository
) : ViewModel() {

    val uiState: StateFlow<RulesUiState> = combine(
        ruleRepository.observeAll(),
        categoryRepository.observeAll()
    ) { rules, categories ->
        RulesUiState(
            rules = rules,
            categories = categories,
            categoriesById = categories.associateBy { it.id }
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), RulesUiState())

    fun addRule(keyword: String, merchantName: String, categoryId: Long) =
        viewModelScope.launch {
            val normalizedKeyword = keyword.trim().uppercase()
            ruleRepository.add(
                MerchantRuleEntity(
                    keyword = normalizedKeyword,
                    merchantName = merchantName.trim(),
                    categoryId = categoryId
                )
            )
            // Retroactivo: recategoriza los gastos ya guardados que coincidan.
            expenseRepository.recategorizeByKeyword(normalizedKeyword, categoryId)
        }

    fun toggleRule(rule: MerchantRuleEntity) = viewModelScope.launch {
        ruleRepository.update(rule.copy(enabled = !rule.enabled))
    }

    fun deleteRule(rule: MerchantRuleEntity) = viewModelScope.launch {
        ruleRepository.delete(rule)
    }

    companion object {
        val Factory = viewModelFactory {
            initializer {
                val app = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as SpentIAApp
                RulesViewModel(
                    app.merchantRuleRepository,
                    app.expenseRepository,
                    app.categoryRepository
                )
            }
        }
    }
}
