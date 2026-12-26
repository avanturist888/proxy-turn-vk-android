package com.wdtt.client.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wdtt.client.RemoteConfigState
import com.wdtt.client.RemoteConfigSync
import com.wdtt.client.SettingsStore
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun remoteConfigStatus(state: RemoteConfigState): String {
    if (!state.configured) return "Входы и ссылки VK из файла с проверкой подписи"
    val applied = if (state.lastAppliedSeq > 0L) {
        val time = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date(state.updatedAt))
        "№${state.lastAppliedSeq}, проверен $time"
    } else {
        "ещё не загружен"
    }
    return if (state.lastError.isBlank()) applied else "$applied. Ошибка: ${state.lastError}"
}

@Composable
internal fun RemoteConfigSection(settingsStore: SettingsStore) {
    val state by settingsStore.remoteConfig.collectAsStateWithLifecycle(initialValue = RemoteConfigState())
    var editing by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 16.dp)) {
            Text(
                "Подписанный конфиг",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
            )
            Text(
                remoteConfigStatus(state),
                style = MaterialTheme.typography.bodySmall,
                color = if (state.lastError.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant
                    else MaterialTheme.colorScheme.error,
            )
        }
        TextButton(onClick = { editing = true }) { Text(if (state.configured) "Открыть" else "Настроить") }
    }
    if (editing) RemoteConfigDialog(state) { editing = false }
}

@Composable
private fun RemoteConfigDialog(state: RemoteConfigState, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf(state.url) }
    var key by remember { mutableStateOf(state.publicKey) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf("") }
    val clearing = url.isBlank() && key.isBlank()
    val valid = RemoteConfigSync.isValidUrl(url) && RemoteConfigSync.isValidPublicKey(key)

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Подписанный конфиг", fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("Адрес") },
                    placeholder = { Text("https://example.com/config.json") },
                    singleLine = true,
                    enabled = !busy,
                    isError = url.isNotBlank() && !RemoteConfigSync.isValidUrl(url),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = key,
                    onValueChange = { key = it },
                    label = { Text("Ключ подписи (Ed25519)") },
                    singleLine = true,
                    enabled = !busy,
                    isError = key.isNotBlank() && !RemoteConfigSync.isValidPublicKey(key),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    result.ifBlank { "Ваши профили и пароли сохраняются. Дальше обновляется сам, с интервалом подписок." },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            Button(
                enabled = !busy && (valid || clearing),
                onClick = {
                    busy = true
                    scope.launch {
                        RemoteConfigSync.saveSource(context, url, key)
                        if (clearing) {
                            onDismiss()
                        } else {
                            result = RemoteConfigSync.sync(context, reapply = true).fold({ it }, { it.message.orEmpty() })
                        }
                        busy = false
                    }
                },
            ) { Text(if (busy) "Проверяю…" else if (clearing) "Отключить" else "Сохранить и обновить") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text("Закрыть") }
        },
    )
}
