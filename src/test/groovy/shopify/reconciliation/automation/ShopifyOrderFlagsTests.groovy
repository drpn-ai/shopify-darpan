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

/**
 * DAR-BE-457 (Aditi: "you should check item fulfilments too"): the Shopify lines with nothing left to fulfil, compared
 * against HotWax completedLineIds ("closedLineIds contains all completedLineIds"), so a line HotWax shipped that Shopify
 * still shows open is a finding even when HotWax has not completed the whole order.
 */
class ShopifyOrderClosedLinesTests {

    private static Map line(Object id, Object unfulfilled, Object requiresShipping = true) {
        return [id: id, quantity: 1, currentQuantity: 1, unfulfilledQuantity: unfulfilled, requiresShipping: requiresShipping]
    }

    @Test void aLineWithNothingLeftToFulfilIsClosed() {
        assertEquals("11,12", ShopifyOrderFlags.closedLineIds([line("12", 0), line("11", 0)]))
    }

    @Test void aLineStillToFulfilIsNot() {
        assertEquals("11", ShopifyOrderFlags.closedLineIds([line("11", 0), line("12", 1)]))
    }

    @Test void aPartlyFulfilledLineIsNotClosed() {
        assertEquals("", ShopifyOrderFlags.closedLineIds([[id: "11", quantity: 2, currentQuantity: 2, unfulfilledQuantity: 1, requiresShipping: true]]))
    }

    @Test void aLineShopifyNeverFulfilsIsClosed() {
        // A membership or shipping protection line: Shopify leaves it unfulfilled for good (DAR-BE-454 Digital-only).
        assertEquals("11,12", ShopifyOrderFlags.closedLineIds([line("11", 0), line("12", 1, false)]))
        assertEquals("12", ShopifyOrderFlags.closedLineIds([line("12", "1", "false")]))
    }

    @Test void quantitiesReadAsTextOrDecimalCount() {
        assertEquals("11", ShopifyOrderFlags.closedLineIds([line("11", "0"), line("12", "1")]))
        assertEquals("11", ShopifyOrderFlags.closedLineIds([line("11", 0.0G), line("12", 2)]))
    }

    @Test void aGidLineIdBecomesItsNumber() {
        assertEquals("50963322536068", ShopifyOrderFlags.closedLineIds([line("gid://shopify/LineItem/50963322536068", 0)]))
    }

    @Test void noLineClosedIsEmptyNotNull() {
        assertEquals("", ShopifyOrderFlags.closedLineIds([line("11", 1)]))
        assertEquals("", ShopifyOrderFlags.closedLineIds([]))
    }

    @Test void linesNotReadClaimNothing() {
        assertEquals(null, ShopifyOrderFlags.closedLineIds(null))
    }

    @Test void aLineWhoseOpenQuantityIsUnknownMakesTheWholeOrderClaimNothing() {
        // A read that did not give unfulfilledQuantity cannot say which lines are open; null, never a guess either way.
        assertEquals(null, ShopifyOrderFlags.closedLineIds([line("11", 0), line("12", null)]))
        assertEquals(null, ShopifyOrderFlags.closedLineIds([line("11", "lots")]))
    }

    @Test void aLineWithNoIdIsLeftOut() {
        assertEquals("11", ShopifyOrderFlags.closedLineIds([line("11", 0), line(null, 0)]))
    }
}
