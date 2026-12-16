package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import com.example.data.PdfAttachment
import com.example.data.ServiceInspectionDraft
import com.example.data.ServiceInspectionRules
import com.example.data.ServiceTaskCatalog
import com.example.data.db.entities.ServiceRecordEntity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun ServiceInspectionDialog(
    vehicleId: String,
    initialMileage: Int?,
    onDismiss: () -> Unit,
    onSave: (ServiceRecordEntity) -> Unit
) {
    val context = LocalContext.current
    var draft by remember {
        mutableStateOf(ServiceInspectionDraft(odometerKm = initialMileage))
    }
    var taskMenuExpanded by remember { mutableStateOf(false) }
    var validationMessage by remember { mutableStateOf<String?>(null) }
    var pickerMessage by remember { mutableStateOf<String?>(null) }

    val pdfPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        val uriString = uri?.toString()
        val displayName = uri?.let { selected ->
            runCatching {
                context.contentResolver.query(selected, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
            }.getOrNull()
        }
        // The rules deliberately preserve the current attachment if the picker is cancelled.
        val result = ServiceInspectionRules.applyPdfPickerResult(
            current = draft.invoicePdfUri?.let { PdfAttachment(it, draft.invoicePdfName ?: "invoice.pdf") },
            pickedUri = uriString,
            pickedDisplayName = displayName
        )
        if (result.rejected) {
            pickerMessage = "Could not retain that document. Choose a PDF from a document provider."
        } else if (!result.cancelled) {
            result.attachment?.let { attachment ->
                val permissionResult = runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        Uri.parse(attachment.uri), Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
                if (permissionResult.isSuccess) {
                    draft = draft.copy(invoicePdfUri = attachment.uri, invoicePdfName = attachment.displayName)
                    pickerMessage = null
                } else {
                    pickerMessage = "This provider did not grant persistent access. Choose a PDF from another document provider."
                }
            }
        }
    }

    val selectedTask = ServiceTaskCatalog.TASKS.firstOrNull { it.id == draft.taskId }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Log service inspection") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Maintenance is saved separately from trip recordings.")
                Box {
                    OutlinedButton(onClick = { taskMenuExpanded = true }, modifier = Modifier.fillMaxWidth()) {
                        Text(selectedTask?.label ?: "Select service task")
                    }
                    DropdownMenu(expanded = taskMenuExpanded, onDismissRequest = { taskMenuExpanded = false }) {
                        ServiceTaskCatalog.TASKS.forEach { task ->
                            DropdownMenuItem(
                                text = { Text(task.label) },
                                onClick = {
                                    draft = draft.copy(taskId = task.id)
                                    taskMenuExpanded = false
                                }
                            )
                        }
                    }
                }
                if (draft.isCustomTask) {
                    OutlinedTextField(
                        value = draft.customTaskLabel,
                        onValueChange = { draft = draft.copy(customTaskLabel = it) },
                        label = { Text("Custom task name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                OutlinedTextField(
                    value = draft.workDescription,
                    onValueChange = { draft = draft.copy(workDescription = it) },
                    label = { Text("Work description / notes") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = if (draft.odometerText.isNotEmpty()) draft.odometerText else draft.odometerKm?.toString().orEmpty(),
                    onValueChange = { text ->
                        draft = draft.copy(odometerText = text, odometerKm = null)
                    },
                    label = { Text("Odometer (km)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = draft.invoiceCostText,
                    onValueChange = { draft = draft.copy(invoiceCostText = it) },
                    label = { Text("Invoice amount (₹)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { pdfPicker.launch(ServiceInspectionRules.PDF_MIME_TYPES) }) {
                        Text(if (draft.hasInvoice) "Replace PDF" else "Attach PDF invoice")
                    }
                    if (draft.hasInvoice) TextButton(onClick = {
                        draft = draft.copy(invoicePdfUri = null, invoicePdfName = null)
                    }) { Text("Remove") }
                }
                draft.invoicePdfUri?.let { uri ->
                    Text(ServiceInspectionRules.invoiceSummary(draft.invoicePdfName, draft.invoiceCostRupees))
                    Text(uri, style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
                }
                pickerMessage?.let { Text(it, color = androidx.compose.material3.MaterialTheme.colorScheme.error) }
                validationMessage?.let { Text(it, color = androidx.compose.material3.MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val validation = draft.validate()
                if (!validation.ok) {
                    validationMessage = validation.message
                } else {
                    val now = Date()
                    val dateString = SimpleDateFormat("dd MMM yyyy", Locale.getDefault()).format(now)
                    runCatching { draft.toRecord(vehicleId, now.time, dateString) }
                        .onSuccess(onSave)
                        .onFailure { validationMessage = it.message ?: "Could not save service record" }
                }
            }) { Text("Save inspection") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
