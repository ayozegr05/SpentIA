package com.spentia.app.ui.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import com.spentia.app.data.assistant.LocalAssistant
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
            text = "¡Hola! Soy SpentIA. Este chat se procesa localmente, " +
                "sin enviar tus datos a ningún servidor: \"¿cuánto gasté en " +
                "Mercadona?\", \"¿cuánto gasté en gasolina este mes?\", " +
                "\"resúmeme mis gastos de noviembre\", \"¿qué presupuestos " +
                "he superado?\", \"balance de viajes de 2025\"... " +
                "El escáner de tickets también lee las imágenes en el " +
                "dispositivo; la mejora con IA es opcional y solo ocurre " +
                "si la pides tú.",
            isUser = false
        )
    ),
    val isLoading: Boolean = false
)

@HiltViewModel
class ChatViewModel @Inject constructor(
    private val localAssistant: LocalAssistant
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
            val answer = localAssistant.answer(question.trim())
            _uiState.update {
                it.copy(
                    messages = it.messages + ChatMessage(answer, isUser = false),
                    isLoading = false
                )
            }
        }
    }


}
