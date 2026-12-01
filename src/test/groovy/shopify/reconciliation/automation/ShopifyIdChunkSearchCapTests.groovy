package shopify.reconciliation.automation

import shopify.graphql.ShopifyProtectedFieldGuard
import shopify.graphql.ShopifySourceCatalog
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-440 (Gorjana RS_100016, 2026-11-30 on). An audit re-checks up to 1,000 older findings by order id; each by-key
 * bulk read searches "(id:<legacy id> OR ...)". 250 fourteen-digit ids make a ~5,250-character search, and the guard
 * (DAR-OPS-029 S15a, OC231) refuses any search over 4,096 before it is sent, so the whole re-check failed. Chunks are
 * now sized so every search fits the guard. Pure: the bulk query is built and checked as it would be sent.
 */
class ShopifyIdChunkSearchCapTests {

    /** Gorjana's legacy order ids are 14 digits (e.g. 19037679845507). */
    private static List<String> ids(int n, long base = 19037600000000L) { (1..n).collect { (base + it).toString() } }

    @Test
    void everyChunkOfAThousandOrderIdsPassesTheSearchGuard() {
        List<String> keys = ids(1000)
        List<List<String>> chunks = ShopifyExtractSupport.lookupIdChunks(keys)
        assertEquals(keys, chunks.flatten(), "every id is read once, in order")
        chunks.each { List<String> chunk ->
            Map built = ShopifyExtractSupport.buildIdsBulkQuery(ShopifySourceCatalog.SHOPIFY_ORDERS, "DarpanShopifyOrdersByIds", chunk)
            assertNull(ShopifyProtectedFieldGuard.refusal(built.queryDocument as String), "a ${chunk.size()}-id chunk is sent")
            assertNull(ShopifyProtectedFieldGuard.refusal(
                    ShopifyExtractSupport.buildIdsBulkQuery(ShopifySourceCatalog.SHOPIFY_ORDERS_WITH_LINES, "DarpanShopifyOrdersByIds", chunk)
                            .queryDocument as String), "with lines too")
        }
        assertTrue(chunks.size() <= 6, "as few reads as the cap allows: ${chunks*.size()}")
    }

    @Test
    void aChunkFillsTheSearchUpToTheCapAndNoFurther() {
        List<List<String>> chunks = ShopifyExtractSupport.lookupIdChunks(ids(400))
        String first = "(" + chunks[0].collect { "id:${it}" }.join(" OR ") + ")"
        assertTrue(first.length() <= ShopifyProtectedFieldGuard.MAX_SEARCH_LENGTH, "${first.length()}")
        String withOneMore = "(" + (chunks[0] + chunks[1][0]).collect { "id:${it}" }.join(" OR ") + ")"
        assertTrue(withOneMore.length() > ShopifyProtectedFieldGuard.MAX_SEARCH_LENGTH, "one more id would not fit")
    }

    @Test
    void shortIdsStillStopAtTheCountLimit() {
        List<List<String>> chunks = ShopifyExtractSupport.lookupIdChunks(ids(251, 100L))
        assertEquals([ShopifyExtractSupport.LOOKUP_IDS_PER_BULK, 1], chunks*.size(), "3-digit ids fit the search; the count still bounds a read")
    }

    @Test
    void noIdsMeanNoChunks() {
        assertEquals([], ShopifyExtractSupport.lookupIdChunks([]))
    }
}
