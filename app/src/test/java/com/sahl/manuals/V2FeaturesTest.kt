package com.sahl.manuals

import com.sahl.manuals.data.FtsSearchEngine
import com.sahl.manuals.data.ManualBookmark
import com.sahl.manuals.model.ManualCatalogScanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V2FeaturesTest {

    @Test
    fun ftsQueryBuilderQuotesHyphensAndPartNumbers() {
        assertNull(FtsSearchEngine.buildFtsMatchQuery("   "))
        assertEquals("\"E-402\"*", FtsSearchEngine.buildFtsMatchQuery("E-402"))
        assertEquals("\"pump\"* \"90123-AB\"*", FtsSearchEngine.buildFtsMatchQuery("pump 90123-AB"))
        assertEquals("\"a\" \"valve\"*", FtsSearchEngine.buildFtsMatchQuery("a valve"))
    }

    @Test
    fun pdfManualItemInfersVendorMachineAndCategory() {
        val diasorin = ManualCatalogScanner.buildPdfManualItem(
            pdfUriString = "content://test/diasorin.pdf",
            fileName = "DiaSorin_Liaison_XL_Service_Bulletin_v2.4.pdf",
            fileSizeBytes = 1024L * 1024L,
            folderPathHint = "Manuals/DiaSorin",
        )
        assertTrue(diasorin.isPdf)
        assertEquals("DiaSorin", diasorin.vendor)
        assertEquals("Liaison", diasorin.machine)
        assertEquals("Bulletin", diasorin.category)
        assertEquals("v2.4", diasorin.version)

        val grifols = ManualCatalogScanner.buildPdfManualItem(
            pdfUriString = "content://test/panther.pdf",
            fileName = "Panther_Quick_Guide_Rev.14.pdf",
            fileSizeBytes = 512L * 1024L,
            folderPathHint = "02_Grifols/Panther",
        )
        assertEquals("Grifols", grifols.vendor)
        assertEquals("Panther", grifols.machine)
        assertEquals("PDF Manual", grifols.category)
        assertEquals("Rev.14", grifols.version)

        val biomerieux = ManualCatalogScanner.buildPdfManualItem(
            pdfUriString = "content://test/vitek.pdf",
            fileName = "Vitek_TSB_Alert.pdf",
            fileSizeBytes = 256L * 1024L,
            folderPathHint = "biomerieux",
        )
        assertEquals("bioMérieux", biomerieux.vendor)
        assertEquals("Vitek", biomerieux.machine)
        assertEquals("Bulletin", biomerieux.category)
    }

    @Test
    fun bookmarkJsonRoundTrip() {
        val orig = ManualBookmark(
            manualId = "grifols_panther",
            manualTitle = "Panther Service Manual",
            zipUriString = "content://tree/panther.zip",
            entryPath = "Default.htm",
            pagePath = "Content/Error_E402.htm",
            pageTitle = "Fluidics Pump Fault E-402",
            note = "Check pressure sensor seal first",
            createdAtMs = 1700000000000L,
        )
        val restored = ManualBookmark.fromJson(orig.toJson())
        assertNotNull(restored)
        assertEquals(orig, restored)
    }
}
