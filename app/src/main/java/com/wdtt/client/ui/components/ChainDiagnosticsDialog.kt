package com.wdtt.client.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.wdtt.client.ChainDiagnostics
import com.wdtt.client.ChainReport
import com.wdtt.client.ChainStep

/** Проверка начинается сразу при открытии: отдельного нажатия не нужно. */
@Composable
fun ChainDiagnosticsDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var attempt by remember { mutableIntStateOf(0) }
    var report by remember { mutableStateOf<ChainReport?>(null) }
    LaunchedEffect(attempt) {
        report = null
        report = ChainDiagnostics.run(context)
    }

    val current = report
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(current?.verdict?.title ?: "Проверяю цепочку…", fontWeight = FontWeight.Bold) },
        text = {
            if (current == null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text("Сеть, вход и выход в интернет")
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(current.verdict.advice)
                    current.steps.forEach { StepRow(it) }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Закрыть") }
        },
        dismissButton = {
            if (current != null) {
                Row {
                    TextButton(onClick = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("WDTT Diagnostics", current.asText()))
                    }) { Text("Копировать") }
                    TextButton(onClick = { attempt++ }) { Text("Ещё раз") }
                }
            }
        },
    )
}

@Composable
private fun StepRow(step: ChainStep) {
    val (mark, color) = when (step.ok) {
        true -> "✓" to MaterialTheme.colorScheme.primary
        false -> "✗" to MaterialTheme.colorScheme.error
        null -> "–" to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(mark, color = color, fontWeight = FontWeight.Bold)
        Column {
            Text(step.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(
                step.detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
