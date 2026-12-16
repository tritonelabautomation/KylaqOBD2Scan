package com.example.data

import com.example.data.db.entities.ServiceRecordEntity
import java.util.Locale

/**
 * Service-inspection domain rules, kept free of Android/Compose types so they can be unit
 * tested on the JVM.
 *
 * Two rules drive the design:
 *  - A **task selection** and a **free-text work description** are different fields. The task
 *    says what job was done; the description is the owner's notes. An explicit "Custom task"
 *    option is supported for work that is not in the service plan.
 *  - A workshop visit is a **maintenance record**, never a drive. Saving one writes a
 *    [ServiceRecordEntity] and never a TripEntity.
 */

data class ServiceTask(val id: String, val label: String)

object ServiceTaskCatalog {
    const val CUSTOM_TASK_ID = "custom"

    val TASKS: List<ServiceTask> = listOf(
        ServiceTask("engine_oil", "Engine oil & filter"),
        ServiceTask("cabin_filter", "Cabin / pollen filter"),
        ServiceTask("air_filter", "Engine air filter"),
        ServiceTask("brake_fluid", "Brake fluid change"),
        ServiceTask("coolant", "Coolant check / top-up"),
        ServiceTask("spark_plugs", "Spark plugs"),
        ServiceTask("tyre_rotation", "Tyre rotation & pressure"),
        ServiceTask("battery", "Battery & charging check"),
        ServiceTask("general_inspection", "General inspection"),
        ServiceTask(CUSTOM_TASK_ID, "Custom task / work")
    )

    fun isCustom(id: String?): Boolean = id == CUSTOM_TASK_ID
    fun isKnown(id: String?): Boolean = id != null && TASKS.any { it.id == id }
    fun labelFor(id: String?): String? = TASKS.firstOrNull { it.id == id }?.label
}

data class PdfAttachment(val uri: String, val displayName: String)

/** Outcome of the document picker. Cancellation must NOT erase an already attached bill. */
data class PdfPickerResult(
    val attachment: PdfAttachment?,
    val cancelled: Boolean,
    val rejected: Boolean
)

data class ServiceInspectionValidation(
    val ok: Boolean,
    val taskError: String? = null,
    val customTaskError: String? = null,
    val odometerError: String? = null,
    val invoiceError: String? = null,
    val pdfError: String? = null
) {
    val errors: List<String>
        get() = listOfNotNull(taskError, customTaskError, odometerError, invoiceError, pdfError)
    val message: String get() = errors.joinToString(" · ")
}

object ServiceInspectionRules {
    const val PDF_MIME = "application/pdf"
    val PDF_MIME_TYPES: Array<String> = arrayOf(PDF_MIME)
    const val MAX_ODOMETER_KM = 2_000_000
    const val MAX_INVOICE_RUPEES = 10_000_000.0
    const val MAX_CUSTOM_TASK_CHARS = 80
    private const val MAX_NAME_CHARS = 80

    private val CURRENCY_NOISE = Regex("(?i)(\u20b9|inr|rs\\.?|,|\\s)")

    /**
     * "₹1,250.50", "Rs. 1250", "INR 1 250" and "1250.5" all parse to the same amount.
     * Blank, negative, non-finite or absurd values return null instead of a made-up number:
     * an unparseable bill is unknown, never free.
     */
    fun parseInvoiceCost(raw: String?): Double? {
        val cleaned = raw?.replace(CURRENCY_NOISE, "")?.trim().orEmpty()
        if (cleaned.isEmpty()) return null
        val value = cleaned.toDoubleOrNull() ?: return null
        if (!value.isFinite() || value < 0.0 || value > MAX_INVOICE_RUPEES) return null
        return value
    }

    /** Only URIs the app can take a persistent read grant on are worth storing. */
    fun normalizePdfUri(raw: String?): String? {
        val uri = raw?.trim().orEmpty()
        if (uri.isEmpty()) return null
        if (!uri.startsWith("content://") && !uri.startsWith("file://")) return null
        return uri
    }

    /** DISPLAY_NAME is optional from a provider; fall back to the URI's last segment. */
    fun pdfDisplayName(raw: String?, uri: String?): String? {
        val name = raw?.trim().orEmpty()
        if (name.isNotEmpty()) return name.take(MAX_NAME_CHARS)
        val segment = uri?.substringAfterLast('/', "")?.substringBefore('?').orEmpty()
        val decoded = try {
            java.net.URLDecoder.decode(segment, "UTF-8")
        } catch (e: IllegalArgumentException) {
            segment
        }
        return decoded.trim().takeIf { it.isNotEmpty() }?.take(MAX_NAME_CHARS)
    }

    fun invoiceSummary(name: String?, cost: Double?): String {
        val label = name?.takeIf { it.isNotBlank() } ?: "invoice.pdf"
        val amount = cost?.let { String.format(Locale.US, " · ₹%.2f", it) }.orEmpty()
        return label + amount
    }

    /**
     * Applies a document-picker result.
     *  - `pickedUri == null` means the user cancelled: keep the existing attachment and its
     *    metadata untouched (no silent loss of an invoice).
     *  - A non-content/file URI is rejected rather than persisted as a dead reference.
     */
    fun applyPdfPickerResult(
        current: PdfAttachment?,
        pickedUri: String?,
        pickedDisplayName: String?
    ): PdfPickerResult {
        if (pickedUri == null) {
            return PdfPickerResult(attachment = current, cancelled = true, rejected = false)
        }
        val normalized = normalizePdfUri(pickedUri)
            ?: return PdfPickerResult(attachment = current, cancelled = false, rejected = true)
        val name = pdfDisplayName(pickedDisplayName, normalized) ?: "invoice.pdf"
        return PdfPickerResult(
            attachment = PdfAttachment(normalized, name),
            cancelled = false,
            rejected = false
        )
    }
}

/** Complete state of the "Log service inspection" dialog. */
data class ServiceInspectionDraft(
    val taskId: String? = null,
    val customTaskLabel: String = "",
    val workDescription: String = "",
    val odometerKm: Int? = null,
    /** Raw field text detects malformed input instead of silently treating it as missing. */
    val odometerText: String = "",
    val invoiceCostText: String = "",
    val invoicePdfUri: String? = null,
    val invoicePdfName: String? = null
) {
    val isCustomTask: Boolean get() = ServiceTaskCatalog.isCustom(taskId)
    val invoiceCostRupees: Double? get() = ServiceInspectionRules.parseInvoiceCost(invoiceCostText)
    val effectiveOdometerKm: Int? get() = if (odometerText.isBlank()) odometerKm else odometerText.trim().toIntOrNull()
    val hasInvoice: Boolean get() = !invoicePdfUri.isNullOrBlank()

    /** The selected task label, or the owner's own text for the explicit custom task. */
    fun resolvedTitle(): String =
        if (isCustomTask) customTaskLabel.trim()
        else ServiceTaskCatalog.labelFor(taskId).orEmpty()

    fun validate(): ServiceInspectionValidation {
        val taskError = when {
            taskId.isNullOrBlank() -> "Pick a service task"
            !ServiceTaskCatalog.isKnown(taskId) -> "Unknown service task"
            else -> null
        }
        val customTaskError = if (isCustomTask) {
            val label = customTaskLabel.trim()
            when {
                label.isEmpty() -> "Enter the custom task"
                label.length > ServiceInspectionRules.MAX_CUSTOM_TASK_CHARS -> "Task name is too long"
                else -> null
            }
        } else null
        val odometerError = when {
            odometerText.isNotBlank() && effectiveOdometerKm == null -> "Enter a whole-number odometer value"
            effectiveOdometerKm != null && (effectiveOdometerKm!! < 0 || effectiveOdometerKm!! > ServiceInspectionRules.MAX_ODOMETER_KM) -> "Odometer is out of range"
            else -> null
        }
        val invoiceError = when {
            invoiceCostText.isBlank() -> null
            invoiceCostRupees == null -> "Enter a valid invoice amount"
            else -> null
        }
        val pdfError = when {
            invoicePdfUri.isNullOrBlank() -> null
            ServiceInspectionRules.normalizePdfUri(invoicePdfUri) == null -> "Invoice must be a PDF document"
            else -> null
        }
        val errors = listOf(taskError, customTaskError, odometerError, invoiceError, pdfError)
        return ServiceInspectionValidation(
            ok = errors.all { it == null },
            taskError = taskError,
            customTaskError = customTaskError,
            odometerError = odometerError,
            invoiceError = invoiceError,
            pdfError = pdfError
        )
    }

    /**
     * Maps the dialog state onto the existing `service_records` Room entity. It never
     * produces a trip: maintenance stays separate from drives.
     */
    fun toRecord(vehicleId: String, timestamp: Long, dateString: String): ServiceRecordEntity {
        require(validate().ok) { "Cannot persist an invalid service inspection" }
        val uri = invoicePdfUri?.let { ServiceInspectionRules.normalizePdfUri(it) }
        return ServiceRecordEntity(
            vehicleId = vehicleId,
            timestamp = timestamp,
            dateString = dateString,
            title = resolvedTitle(),
            description = workDescription.trim(),
            mileage = effectiveOdometerKm,
            taskId = taskId,
            isCustomTask = isCustomTask,
            invoiceCostRupees = invoiceCostRupees,
            invoicePdfUri = uri,
            invoicePdfName = invoicePdfName?.takeIf { it.isNotBlank() }
                ?: uri?.let { ServiceInspectionRules.pdfDisplayName(null, it) }
        )
    }
}
