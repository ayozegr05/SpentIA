package com.spentia.app.ui.dashboard

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.spentia.app.SpentIAApp
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.repository.CategoryRepository
import com.spentia.app.data.repository.ExpenseRepository
import com.spentia.app.simulator.NotificationSimulator
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class CategoryTotal(
    val name: String,
    val colorHex: String,
    val totalCents: Long,
    val count: Int
)

data class MerchantTotal(
    val merchant: String,
    val totalCents: Long,
    val count: Int
)

data class DashboardUiState(
    val totalCents: Long = 0,
    val count: Int = 0,
    val expenses: List<ExpenseEntity> = emptyList(),
    val categories: Map<Long, CategoryEntity> = emptyMap(),
    val byCategory: List<CategoryTotal> = emptyList(),
    val byMerchant: List<MerchantTotal> = emptyList()
)

class DashboardViewModel(
    private val app: SpentIAApp,
    private val expenseRepository: ExpenseRepository,
    categoryRepository: CategoryRepository
) : ViewModel() {

    val uiState: StateFlow<DashboardUiState> = combine(
        expenseRepository.observeCurrentMonth(),
        categoryRepository.observeAll()
    ) { expenses, categories ->
        val catMap = categories.associateBy { it.id }
        DashboardUiState(
            totalCents = expenses.sumOf { it.amountCents },
            count = expenses.size,
            expenses = expenses,
            categories = catMap,
            byCategory = expenses.groupBy { it.categoryId }
                .map { (catId, list) ->
                    CategoryTotal(
                        name = catMap[catId]?.name ?: "Sin categoría",
                        colorHex = catMap[catId]?.colorHex ?: "#9E9E9E",
                        totalCents = list.sumOf { it.amountCents },
                        count = list.size
                    )
                }
                .sortedByDescending { it.totalCents },
            byMerchant = expenses.groupBy { it.merchant ?: "Desconocido" }
                .map { (merchant, list) ->
                    MerchantTotal(merchant, list.sumOf { it.amountCents }, list.size)
                }
                .sortedByDescending { it.totalCents }
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DashboardUiState())

    fun deleteExpense(id: Long) = viewModelScope.launch {
        expenseRepository.deleteById(id)
    }

    fun updateExpense(expense: ExpenseEntity) = viewModelScope.launch {
        expenseRepository.update(expense)
    }

    fun simulateDirect(title: String, text: String, packageName: String) =
        viewModelScope.launch {
            NotificationSimulator.insertDirect(app.database, packageName, title, text)
        }

    companion object {
        val Factory = viewModelFactory {
            initializer {
                val app = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as SpentIAApp
                DashboardViewModel(app, app.expenseRepository, app.categoryRepository)
            }
        }
    }
}
