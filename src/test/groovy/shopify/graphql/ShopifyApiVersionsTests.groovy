package shopify.graphql

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import shopify.facade.settings.ShopifyInstallSupport

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-309 (S slice, Aditi 2026-12-09 "Default + overrides"): the Shopify Admin API versions Darpan accepts are the shipped
 * default plus the versions a super admin saved supported (Y), less the ones saved withdrawn (N), read from
 * darpan.shopify.ShopifyApiVersionOverride. A table that cannot be read gives the shipped default; an unlisted version is refused as before.
 */
class ShopifyApiVersionsTests {

    @AfterEach
    void reset() { ShopifyApiVersions.resetForTests() }

    @Test
    void aVersionSavedSupportedIsAccepted() {
        ShopifyApiVersions.overridesReader = { -> ["2027-01": "Y"] }

        assertTrue(ShopifyApiVersions.effective().contains("2027-01"))
        assertNotNull(ShopifySourceCatalog.requireSource(ShopifySourceCatalog.SHOPIFY_ORDERS, "2027-01"))
        assertTrue(ShopifyApiVersions.effective().containsAll(ShopifySourceCatalog.SUPPORTED_API_VERSIONS), "the default stays")
    }

    @Test
    void aDefaultVersionSavedWithdrawnIsRefused() {
        ShopifyApiVersions.overridesReader = { -> ["2026-01": "N"] }

        assertFalse(ShopifyApiVersions.effective().contains("2026-01"))
        IllegalArgumentException refused = assertThrows(IllegalArgumentException) {
            ShopifySourceCatalog.requireSource(ShopifySourceCatalog.SHOPIFY_ORDERS, "2026-01")
        }
        assertEquals("Shopify source SHOPIFY_ORDERS is not available for API version 2026-01.", refused.message)
        assertNotNull(ShopifySourceCatalog.requireSource(ShopifySourceCatalog.SHOPIFY_ORDERS, "2026-10"), "the other defaults stay")
    }

    @Test
    void aTableThatCannotBeReadGivesTheShippedDefault() {
        ShopifyApiVersions.overridesReader = { -> throw new IllegalStateException("database unavailable") }

        assertEquals(ShopifySourceCatalog.SUPPORTED_API_VERSIONS, ShopifyApiVersions.effective())
        assertNotNull(ShopifySourceCatalog.requireSource(ShopifySourceCatalog.SHOPIFY_ORDERS, "2026-10"))
        assertNull(ShopifySourceCatalog.getSource(ShopifySourceCatalog.SHOPIFY_ORDERS, "2031-01"), "still not open to any version")
    }

    @Test
    void aVersionNeitherShippedNorSavedIsRefusedAsBefore() {
        ShopifyApiVersions.overridesReader = { -> ["2027-01": "Y"] }

        IllegalArgumentException refused = assertThrows(IllegalArgumentException) {
            ShopifySourceCatalog.requireSource(ShopifySourceCatalog.SHOPIFY_ORDERS, "2031-01")
        }
        assertEquals("Shopify source SHOPIFY_ORDERS is not available for API version 2031-01.", refused.message)
        assertFalse(ShopifySourceCatalog.listSources("2031-01").any())
    }

    @Test
    void theLineUnitsSourceRefusesRetired202410() {
        // Aditi 2026-12-09 "Drop 2024-10": Shopify retired it, and DAR-BE-456 moved every prod connection to 2026-10.
        assertNull(ShopifySourceCatalog.getSource(ShopifySourceCatalog.SHOPIFY_ORDER_LINE_UNITS, "2024-10"))
        assertNotNull(ShopifySourceCatalog.getSource(ShopifySourceCatalog.SHOPIFY_ORDER_LINE_UNITS, "2026-10"))
    }

    @Test
    void aNewInstallTakesTheNewestDatedVersionInEffect() {
        ShopifyApiVersions.overridesReader = { -> ["2027-01": "Y"] }
        assertEquals("2027-01", ShopifyInstallSupport.defaultApiVersion())

        // Withdrawing the newest shipped version must not leave new installs on a version every read refuses.
        ShopifyApiVersions.overridesReader = { -> ["2026-10": "N"] }
        assertEquals("2026-07", ShopifyInstallSupport.defaultApiVersion())
    }

    @Test
    void aSourceAnswersTheVersionsInEffectNow() {
        ShopifyApiVersions.overridesReader = { -> ["2027-01": "Y", "2025-07": "N"] }

        List<String> versions = ShopifySourceCatalog.requireSource(ShopifySourceCatalog.SHOPIFY_ORDER_LINE_UNITS, "2026-10").supportedApiVersions as List<String>
        assertTrue(versions.contains("2027-01"))
        assertFalse(versions.contains("2025-07"))
        assertFalse(versions.contains("2024-10"))
    }
}
