package com.spentia.app.ui.categories

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.repository.CategoryRepository
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@HiltViewModel
class CategoriesViewModel @Inject constructor(
    private val categoryRepository: CategoryRepository
) : ViewModel() {

    val categories: StateFlow<List<CategoryEntity>> = categoryRepository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun add(category: CategoryEntity) = viewModelScope.launch {
        categoryRepository.add(category)
    }

    fun update(category: CategoryEntity) = viewModelScope.launch {
        categoryRepository.update(category)
    }

    fun delete(category: CategoryEntity) = viewModelScope.launch {
        categoryRepository.deleteCascade(category)
    }


}
