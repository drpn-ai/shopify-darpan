package shopify.facade.settings

import org.junit.jupiter.api.Test

import java.sql.Timestamp
import java.time.Instant

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/** DAR-ADMIN-020: when each Shopify Admin API version retires, which live connections still name it, and when the alerts room hears. */
class ShopifyApiVersionSupportTests {
    // 09:00 IST on 2026-12-05, the job's hour: 2026-01 (retires 2027-01-16 15:00 UTC) has 42 days left.
    static final Instant DEC_5 = Instant.parse("2026-12-05T03:30:00Z")
    static final Instant DEC_17 = Instant.parse("2026-12-17T03:30:00Z")

    static Map conn(String id, String version, String tenantId = "KREWE", String tenantName = "Krewe") {
        return [shopifyAuthConfigId: id, apiVersion: version, tenantId: tenantId, tenantName: tenantName,
                shopApiUrl: "https://${id}.myshopify.com".toString(), description: "Shop ${id}".toString()]
    }

    static Map entry(List<Map> board, String version) { return board.find { it.apiVersion == version } }

    @Test
    void shopifysRuleIsTheSixteenthOfTheSameMonthAYearLaterAt1500Utc() {
        // shopify.dev/docs/api/usage/versioning, read 2026-12-05: 2026-01 -> 2027-01-16, 2026-04 -> 2027-04-16, 2026-10 -> 2027-10-16.
        assertEquals(Instant.parse("2027-01-16T15:00:00Z"), ShopifyApiVersionSupport.ruleRetiresAt("2026-01"))
        assertEquals(Instant.parse("2027-04-16T15:00:00Z"), ShopifyApiVersionSupport.ruleRetiresAt("2026-04"))
        assertEquals(Instant.parse("2027-10-16T15:00:00Z"), ShopifyApiVersionSupport.ruleRetiresAt("2026-10"))
    }

    @Test
    void unstableAndMalformedVersionsHaveNoRuleDate() {
        assertNull(ShopifyApiVersionSupport.ruleRetiresAt("unstable"))
        assertNull(ShopifyApiVersionSupport.ruleRetiresAt("2026-13"))
        assertNull(ShopifyApiVersionSupport.ruleRetiresAt("2026-1"))
        assertNull(ShopifyApiVersionSupport.ruleRetiresAt(""))
        assertNull(ShopifyApiVersionSupport.ruleRetiresAt(null))
    }

    @Test
    void aVersionInUseWithinNinetyDaysIsDueAndNeedsAttention() {
        List<Map> board = ShopifyApiVersionSupport.board([conn("100", "2026-01")], [:], [], DEC_5)
        Map v = entry(board, "2026-01")
        assertEquals("DUE", v.state)
        assertEquals(42L, v.daysLeft)
        assertEquals("SHOPIFY_RULE", v.dateSource)
        assertEquals(Timestamp.from(Instant.parse("2027-01-16T15:00:00Z")), v.retiresDate)
        assertTrue(v.needsAttention as boolean)
        assertEquals(["100"], ((List<Map>) v.connections)*.shopifyAuthConfigId)
    }

    @Test
    void aKnownVersionNoConnectionUsesIsListedButNeedsNoAttention() {
        Map v = entry(ShopifyApiVersionSupport.board([], [:], ["2026-10", "2025-10"], DEC_5), "2025-10")
        assertEquals("RETIRED", v.state)
        assertFalse(v.needsAttention as boolean)
        assertEquals(0, v.connectionCount)
    }

    @Test
    void aSavedDateWinsOverTheRule() {
        Timestamp moved = Timestamp.from(Instant.parse("2027-02-01T15:00:00Z"))
        Map v = entry(ShopifyApiVersionSupport.board([conn("100", "2026-01")], ["2026-01": [retiresDate: moved, note: "Shopify extended it"]], [], DEC_5), "2026-01")
        assertEquals("RECORDED", v.dateSource)
        assertEquals(moved, v.retiresDate)
        assertEquals(58L, v.daysLeft)
        assertEquals("Shopify extended it", v.note)
        assertTrue(v.needsAttention as boolean)
    }

    @Test
    void retiredAndUndatedVersionsInUseNeedAttention() {
        List<Map> board = ShopifyApiVersionSupport.board([conn("100", "2025-07"), conn("101", "unstable")], [:], [], DEC_5)
        assertEquals("RETIRED", entry(board, "2025-07").state)
        assertTrue(entry(board, "2025-07").needsAttention as boolean)
        assertEquals("UNDATED", entry(board, "unstable").state)
        assertNull(entry(board, "unstable").retiresDate)
        assertTrue(entry(board, "unstable").needsAttention as boolean)
    }

    @Test
    void aVersionMoreThanNinetyDaysOutIsOk() {
        Map v = entry(ShopifyApiVersionSupport.board([conn("100", "2026-10")], [:], ["2026-10"], DEC_5), "2026-10")
        assertEquals("OK", v.state)
        assertFalse(v.needsAttention as boolean)
    }

    @Test
    void versionsAreTrimmedAndLowerCasedSoOneVersionIsOneRow() {
        List<Map> board = ShopifyApiVersionSupport.board([conn("100", "2026-01 "), conn("101", "2026-01"), conn("102", "UNSTABLE")], [:], ["2026-01"], DEC_5)
        assertEquals(["2026-01", "unstable"], board*.apiVersion)
        assertEquals(2, entry(board, "2026-01").connectionCount)
    }

    @Test
    void theBoardSaysWhetherDarpanSupportsEachVersion() {
        List<Map> board = ShopifyApiVersionSupport.board([conn("100", "2024-10")], [:], ["2026-01"], DEC_5)
        assertTrue(entry(board, "2026-01").supportedByDarpan as boolean)
        assertFalse(entry(board, "2024-10").supportedByDarpan as boolean)
    }

    @Test
    void aVersionSavedSupportedShowsOnTheBoardAsSupported() {
        // DAR-BE-309: the board reads the versions in effect, not the shipped list alone.
        Map v = entry(ShopifyApiVersionSupport.board([], [:], ["2026-10", "2027-01"], DEC_5, ["2027-01": "Y"]), "2027-01")
        assertTrue(v.supportedByDarpan as boolean)
        assertEquals("Y", v.supportOverride)
    }

    @Test
    void aWithdrawnVersionInUseIsUnsupportedAndNeedsAttention() {
        // Every read on it is refused, so a live connection on it needs moving whatever its retirement date.
        Map v = entry(ShopifyApiVersionSupport.board([conn("100", "2026-10")], [:], ["2026-07"], DEC_5, ["2026-10": "N"]), "2026-10")
        assertFalse(v.supportedByDarpan as boolean)
        assertEquals("N", v.supportOverride)
        assertEquals("OK", v.state)
        assertTrue(v.needsAttention as boolean)
    }

    @Test
    void aWithdrawnVersionNoConnectionNamesStaysOnTheBoardSoItCanBeUndone() {
        Map v = entry(ShopifyApiVersionSupport.board([], [:], ["2026-07"], DEC_5, ["2026-10": "N"]), "2026-10")
        assertFalse(v.supportedByDarpan as boolean)
        assertFalse(v.needsAttention as boolean)
    }

    @Test
    void noAlertBetweenTheWarningDays() {
        assertNull(ShopifyApiVersionSupport.alertText(ShopifyApiVersionSupport.board([conn("100", "2026-01")], [:], [], DEC_5)))
    }

    @Test
    void theThirtyDayWarningNamesTheVersionTheDateAndEveryConnection() {
        String text = ShopifyApiVersionSupport.alertText(ShopifyApiVersionSupport.board(
                [conn("100", "2026-01"), conn("200", "2026-01", "RAILS", "Rails"), conn("300", "2026-10")], [:], [], DEC_17))
        assertTrue(text.contains("2026-01"), text)
        assertTrue(text.contains("Jan 16, 2027 15:00 UTC"), text)
        assertTrue(text.contains("30 days left"), text)
        assertTrue(text.contains("Krewe (100)") && text.contains("Rails (200)"), text)
        assertFalse(text.contains("2026-10"), text)
    }

    @Test
    void ninetyAndSevenDaysAlsoWarn() {
        Instant ninetyOut = Instant.parse("2027-01-16T15:00:00Z").minusSeconds(90L * 86400 + 3600)
        Instant sevenOut = Instant.parse("2027-01-16T15:00:00Z").minusSeconds(7L * 86400 + 3600)
        assertTrue(ShopifyApiVersionSupport.alertText(ShopifyApiVersionSupport.board([conn("100", "2026-01")], [:], [], ninetyOut)).contains("90 days left"))
        assertTrue(ShopifyApiVersionSupport.alertText(ShopifyApiVersionSupport.board([conn("100", "2026-01")], [:], [], sevenOut)).contains("7 days left"))
    }

    @Test
    void aRetiredOrUndatedVersionInUseWarnsEveryDay() {
        String text = ShopifyApiVersionSupport.alertText(ShopifyApiVersionSupport.board([conn("100", "2025-07"), conn("101", "unstable")], [:], [], DEC_5))
        assertTrue(text.contains("2025-07") && text.contains("retired"), text)
        assertTrue(text.contains("unstable") && text.contains("no retirement date"), text)
    }

    @Test
    void aRetiredVersionNobodyUsesNeverWarns() {
        assertNull(ShopifyApiVersionSupport.alertText(ShopifyApiVersionSupport.board([], [:], ["2025-07"], DEC_5)))
    }
}
