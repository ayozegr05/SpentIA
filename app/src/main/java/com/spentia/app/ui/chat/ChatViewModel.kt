package com.spentia.app.ui.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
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
            text = "¡Hola! Soy SpentIA. Veo todo tu historial, pregúntame lo que " +
                "quieras: \"¿cuánto gasté en noviembre?\", \"¿cuánto llevo en el " +
                "viaje de La Graciosa?\", \"¿en qué gasto más este año?\"...",
            isUser = false
        )
    ),
    val isLoading: Boolean = false
)

@HiltViewModel
class ChatViewModel @Inject constructor(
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


}
