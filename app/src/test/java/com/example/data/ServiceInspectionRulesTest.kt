package com.example.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceInspectionRulesTest {
    @Test fun serviceTaskMustBeSelectedAndCustomTaskMustHaveItsOwnName() {
        assertFalse(ServiceInspectionDraft().validate().ok)
        assertFalse(ServiceInspectionDraft(taskId = ServiceTaskCatalog.CUSTOM_TASK_ID).validate().ok)
        val custom = ServiceInspectionDraft(
            taskId = ServiceTaskCatalog.CUSTOM_TASK_ID,
            customTaskLabel = "Replace wiper motor",
            workDescription = "Customer supplied part"
        )
        assertTrue(custom.validate().ok)
        assertEquals("Replace wiper motor", custom.resolvedTitle())
        assertEquals("Customer supplied part", custom.workDescription)
        assertFalse(custom.copy(customTaskLabel = "x".repeat(ServiceInspectionRules.MAX_CUSTOM_TASK_CHARS + 1)).validate().ok)
    }

    @Test fun taskChoiceAndWorkDescriptionPersistSeparatelyAsMaintenance() {
        val entity = ServiceInspectionDraft(
            taskId = "engine_oil",
            workDescription = "5W-30 oil, customer requested filter check",
            odometerKm = 12000
        ).toRecord(vehicleId = "vehicle-1", timestamp = 100L, dateString = "16 Dec 2026")
        assertEquals("engine_oil", entity.taskId)
        assertEquals("Engine oil & filter", entity.title)
        assertEquals("5W-30 oil, customer requested filter check", entity.description)
        assertEquals(12000, entity.mileage)
        assertFalse(entity.isCustomTask)
    }

    @Test fun invalidOdometerAndInvoiceAreRejected() {
        assertFalse(ServiceInspectionDraft(taskId = "engine_oil", odometerKm = -1).validate().ok)
        assertFalse(ServiceInspectionDraft(taskId = "engine_oil", odometerText = "12.5").validate().ok)
        assertFalse(ServiceInspectionDraft(taskId = "engine_oil", invoiceCostText = "abc").validate().ok)
        assertFalse(ServiceInspectionDraft(taskId = "engine_oil", invoiceCostText = "-1").validate().ok)
        assertFalse(ServiceInspectionDraft(taskId = "engine_oil", invoicePdfUri = "/tmp/bill.pdf").validate().ok)
    }

    @Test fun invoiceParsingDoesNotTurnUnknownIntoZero() {
        assertEquals(1250.5, ServiceInspectionRules.parseInvoiceCost("₹1,250.50")!!, 0.0)
        assertEquals(1250.0, ServiceInspectionRules.parseInvoiceCost("Rs. 1 250")!!, 0.0)
        assertEquals(0.0, ServiceInspectionRules.parseInvoiceCost("0")!!, 0.0)
        assertNull(ServiceInspectionRules.parseInvoiceCost(null))
        assertNull(ServiceInspectionRules.parseInvoiceCost(""))
        assertNull(ServiceInspectionRules.parseInvoiceCost("-1"))
        assertNull(ServiceInspectionRules.parseInvoiceCost("NaN"))
        assertNull(ServiceInspectionRules.parseInvoiceCost("10000001"))
    }

    @Test fun serviceRecordPersistsInvoiceCostAndPdfMetadataWithoutATripPayload() {
        val record = ServiceInspectionDraft(
            taskId = "brake_fluid",
            workDescription = "Fluid flushed",
            invoiceCostText = "₹2,450",
            invoicePdfUri = "content://provider/brakes.pdf",
            invoicePdfName = "brakes.pdf"
        ).toRecord("vehicle-1", 100L, "16 Dec 2026")
        assertEquals("brake_fluid", record.taskId)
        assertEquals(2450.0, record.invoiceCostRupees!!, 0.0)
        assertEquals("content://provider/brakes.pdf", record.invoicePdfUri)
        assertEquals("brakes.pdf", record.invoicePdfName)
    }

    @Test fun pdfPickerCancellationKeepsExistingAttachmentAndMetadata() {
        val current = PdfAttachment("content://provider/invoice%20final.pdf", "Invoice final.pdf")
        val result = ServiceInspectionRules.applyPdfPickerResult(current, null, null)
        assertTrue(result.cancelled)
        assertFalse(result.rejected)
        assertEquals(current, result.attachment)
    }

    @Test fun pdfMetadataUsesDisplayNameThenUriFallbackAndRejectsUnpersistablePaths() {
        val result = ServiceInspectionRules.applyPdfPickerResult(null, "content://provider/scan%20one.pdf", null)
        assertEquals("scan one.pdf", result.attachment?.displayName)
        assertEquals("content://provider/scan%20one.pdf", result.attachment?.uri)
        assertNull(ServiceInspectionRules.normalizePdfUri("/storage/scan.pdf"))
        assertEquals("bill.pdf", ServiceInspectionRules.pdfDisplayName(" bill.pdf ", "content://provider/other.pdf"))
    }
}
