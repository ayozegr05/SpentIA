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
import com.spentia.app.data.repository.CsvExporter
import com.spentia.app.data.repository.ExpenseRepository
import com.spentia.app.simulator.NotificationSimulator
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class CategoryTotal(
    val categoryId: Long?,
    val name: String,
    val colorHex: String,
    val icon: String,
    val totalCents: Long,
    val count: Int,
    val budgetCents: Long?
) {
    val spentRatio: Float?
        get() = budgetCents?.takeIf { it > 0 }?.let { totalCents.toFloat() / it }
}

data class MerchantTotal(
    val merchant: String,
    val totalCents: Long,
    val count: Int
)

data class DashboardUiState(
    val monthOffset: Long = 0,
    val monthLabel: String = "",
    val totalCents: Long = 0,
    val prevMonthTotalCents: Long = 0,
    val deltaPercent: Float? = null,
    val count: Int = 0,
    val expenses: List<ExpenseEntity> = emptyList(),
    val categories: Map<Long, CategoryEntity> = emptyMap(),
    val categoryList: List<CategoryEntity> = emptyList(),
    val byCategory: List<CategoryTotal> = emptyList(),
    val byMerchant: List<MerchantTotal> = emptyList(),
    val weeklyTotals: List<Long> = emptyList(),
    val weeklyLabels: List<String> = emptyList(),
    val filterCategoryId: Long? = null,
    val filterQuery: String = ""
)

@OptIn(ExperimentalCoroutinesApi::class)
class DashboardViewModel(
    private val app: SpentIAApp,
    private val expenseRepository: ExpenseRepository,
    categoryRepository: CategoryRepository
) : ViewModel() {

    private val monthOffset = MutableStateFlow(0L)
    private val filterCategoryId = MutableStateFlow<Long?>(null)
    private val filterQuery = MutableStateFlow("")

    private val expensesFlow = monthOffset.flatMapLatest { offset ->
        val (from, to) = MonthStats.range(offset)
        expenseRepository.observeBetween(from, to)
    }

    private val prevExpensesFlow = monthOffset.flatMapLatest { offset ->
        val (from, to) = MonthStats.range(offset - 1)
        expenseRepository.observeBetween(from, to)
    }

    val uiState: StateFlow<DashboardUiState> = combine(
        expensesFlow,
        prevExpensesFlow,
        categoryRepository.observeAll(),
        filterCategoryId,
        filterQuery
    ) { expenses, prevExpenses, categories, filterCat, query ->
        val catMap = categories.associateBy { it.id }
        val prevTotal = prevExpenses.sumOf { it.amountCents }
        val total = expenses.sumOf { it.amountCents }

        val filtered = expenses
            .filter { filterCat == null || it.categoryId == filterCat }
            .filter {
                query.isBlank() ||
                    (it.merchant ?: "").contains(query, ignoreCase = true) ||
                    (it.rawText ?: "").contains(query, ignoreCase = true)
            }

        DashboardUiState(
            monthOffset = monthOffset.value,
            monthLabel = MonthStats.label(monthOffset.value),
            totalCents = total,
            prevMonthTotalCents = prevTotal,
            deltaPercent = MonthStats.deltaPercent(total, prevTotal),
            count = filtered.size,
            expenses = filtered,
            categories = catMap,
            categoryList = categories,
            byCategory = expenses.groupBy { it.categoryId }
                .map { (catId, list) ->
                    val cat = catMap[catId]
                    CategoryTotal(
                        categoryId = catId,
                        name = cat?.name ?: "Sin categoría",
                        colorHex = cat?.colorHex ?: "#9E9E9E",
                        icon = cat?.icon ?: "category",
                        totalCents = list.sumOf { it.amountCents },
                        count = list.size,
                        budgetCents = cat?.budgetCents
                    )
                }
                .sortedByDescending { it.totalCents },
            byMerchant = expenses.groupBy { it.merchant ?: "Desconocido" }
                .map { (merchant, list) ->
                    MerchantTotal(merchant, list.sumOf { it.amountCents }, list.size)
                }
                .sortedByDescending { it.totalCents },
            weeklyTotals = MonthStats.weeklyTotals(expenses, monthOffset.value),
            weeklyLabels = MonthStats.weeklyLabels(monthOffset.value),
            filterCategoryId = filterCat,
            filterQuery = query
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DashboardUiState())

    fun previousMonth() {
        monthOffset.value = monthOffset.value - 1
    }

    fun nextMonth() {
        if (monthOffset.value < 0) monthOffset.value = monthOffset.value + 1
    }

    fun setFilterCategory(categoryId: Long?) {
        filterCategoryId.value = categoryId
    }

    fun setFilterQuery(query: String) {
        filterQuery.value = query
    }

    fun deleteExpense(id: Long) = viewModelScope.launch {
        expenseRepository.deleteById(id)
    }

    fun updateExpense(expense: ExpenseEntity) = viewModelScope.launch {
        expenseRepository.update(expense)
    }

    /**
     * Exporta a CSV exactamente lo que se ve ahora mismo
     * (mes seleccionado + filtros activos).
     */
    fun exportCsv(): String {
        val state = uiState.value
        return CsvExporter.buildCsv(state.expenses, state.categories)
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
