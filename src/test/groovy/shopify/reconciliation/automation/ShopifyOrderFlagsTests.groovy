package shopify.reconciliation.automation

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals

/**
 * DAR-BE-434 (RAILS R13): an order Shopify cancelled reads isCancelled "Y", compared against HotWax isCancelled
 * ("isCancelled requires isCancelled"). Shopify keeps cancelledAt on a cancelled order and null on any other.
 */
class ShopifyOrderFlagsTests {

    @Test void anOrderWithACancelledAtIsCancelled() { assertEquals("Y", ShopifyOrderFlags.isCancelled("2026-11-09T15:26:33Z")) }
    @Test void anOrderWithNoCancelledAtIsNot() { assertEquals("N", ShopifyOrderFlags.isCancelled(null)) }
    @Test void aBlankCancelledAtIsNot() { assertEquals("N", ShopifyOrderFlags.isCancelled("  ")) }
}
