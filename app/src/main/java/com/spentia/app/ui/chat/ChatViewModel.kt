package com.spentia.app.ui.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.spentia.app.SpentIAApp
import com.spentia.app.data.repository.GeminiRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ChatMessage(
    val text: String,
    val isUser: Boolean,
    val timestamp: Long = System.currentTimeMillis()
)

data class ChatUiState(
    val messages: List<ChatMessage> = listOf(
        ChatMessage(
            text = "¡Hola! Soy SpentIA. Pregúntame lo que quieras sobre tus gastos: " +
                "\"¿cuánto llevo gastado este mes?\", \"¿en qué gasto más?\"...",
            isUser = false
        )
    ),
    val isLoading: Boolean = false
)

class ChatViewModel(
    private val geminiRepository: GeminiRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(ChatUiState())
    val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()

    fun send(question: String) {
        if (question.isBlank() || _uiState.value.isLoading) return

        _uiState.update {
            it.copy(
                messages = it.messages + ChatMessage(question.trim(), isUser = true),
                isLoading = true
            )
        }

        viewModelScope.launch {
            val answer = geminiRepository.ask(question.trim())
            _uiState.update {
                it.copy(
                    messages = it.messages + ChatMessage(answer, isUser = false),
                    isLoading = false
                )
            }
        }
    }

    companion object {
        val Factory = viewModelFactory {
            initializer {
                val app = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as SpentIAApp
                ChatViewModel(
                    GeminiRepository(app.expenseRepository, app.categoryRepository)
                )
            }
        }
    }
}
