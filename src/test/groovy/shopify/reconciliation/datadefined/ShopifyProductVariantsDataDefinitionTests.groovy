package shopify.reconciliation.datadefined

import darpan.datasource.DataDefinedExtract
import darpan.datasource.DataSourceDefinitionSupport
import darpan.datasource.DataSourceRunner
import darpan.datasource.GraphQlTransport
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.xml.XmlSlurper
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-035. The Shopify catalogue read as data (SHOPIFY_PRODUCT_VARIANTS_GQL_V1): every variant of a shop, whole, no
 * window, paged queries (never a bulk operation), signed with the X-Shopify-Access-Token header on the shop's own
 * Admin API URL. Variants of draft and archived products are dropped at the read and counted; a variant with no SKU is
 * kept (a run ignores blank keys, DAR-BE-447). Shapes from Gorjana 2026-12-10 (ShopifyCatalogVariantsProbe): 5,322
 * variants, 5,035 active, 4 active with no SKU, 10 gift cards.
 */
class ShopifyProductVariantsDataDefinitionTests {

    static final String ID = "SHOPIFY_PRODUCT_VARIANTS_GQL_V1"
    static final Map CONFIG = [shopApiUrl: "https://shop.example.com/", apiVersion: "2024-10", accessToken: "tok"]
    static final List<String> CONNECTION_FIELDS = ["shopifyAuthConfigId", "shopApiUrl", "apiVersion", "accessToken"]

    private static Map variant(String id, String sku, String status = "ACTIVE", boolean giftCard = false, boolean ships = true) {
        return [legacyResourceId: id, sku: sku, title: "Gold",
                product: [legacyResourceId: "P" + id, status: status, isGiftCard: giftCard, productType: "Rings", title: "Ring " + id],
                inventoryItem: [legacyResourceId: "I" + id, requiresShipping: ships]]
    }

    static final List<Map> VARIANTS = [variant("1", "271-010-185-G"), variant("2", " 143-018-S "), variant("3", "DR-1", "DRAFT"),
                                       variant("4", "AR-1", "ARCHIVED"), variant("5", null), variant("6", "GC-50", "ACTIVE", true, false)]

    static class Server {
        final List<Map> calls = []

        Closure sender() {
            return { String url, Map headers, String body ->
                Map req = (Map) new JsonSlurper().parseText(body)
                Map vars = (Map) (req.variables ?: [:])
                calls << [url: url, headers: headers, query: req.query, vars: vars]
                int first = (vars.first as Number).intValue()
                int after = vars.after ? (vars.after as String).substring(1) as int : 0
                // Two to a page here, so the read must follow the cursor across three pages.
                int size = Math.min(first, 2)
                List<Map> page = VARIANTS.drop(after).take(size)
                boolean more = after + size < VARIANTS.size()
                return [statusCode: 200, body: JsonOutput.toJson([data: [productVariants: [edges: page.collect { [node: it] },
                        pageInfo: [hasNextPage: more, endCursor: more ? "c${after + size}".toString() : null]]],
                        extensions: [cost: [throttleStatus: [maximumAvailable: 2000, currentlyAvailable: 1900, restoreRate: 100]]]])]
            }
        }
    }

    static File seed(String name) {
        return [new File("data/" + name), new File("runtime/component/shopify-darpan/data/" + name)].find { it.exists() }
    }

    static Map definitionRow() {
        def row = new XmlSlurper().parse(seed("ShopifyProductVariantsSeedData.xml")).'**'.find {
            it.name() == "darpan.datasource.DataSourceDefinition" && it.@dataSourceDefinitionId == ID
        }
        assertTrue(row != null && row.size() == 1, "${ID} is seeded")
        return [protocol: row.@protocol.toString(), statusId: row.@statusId.toString(), json: row.definitionJson.text()]
    }

    static Map definition() {
        Map row = definitionRow()
        return DataSourceDefinitionSupport.parse(row.protocol as String, row.json as String, CONNECTION_FIELDS)
    }

    static Map read(Server server) {
        List<Map> records = []
        Map d = definition()
        Map r = new DataSourceRunner(d, new GraphQlTransport(d, CONFIG, server.sender())).run([mode: "all"]) { List<Map> b -> records.addAll(b) }
        return r + [records: new JsonSlurper().parseText(JsonOutput.toJson(records))]
    }

    @Test
    void theDefinitionIsActiveValidAndReadsTheWholeCatalogueWithNoWindow() {
        Map row = definitionRow()
        assertEquals("ACTIVE", row.statusId)
        assertEquals([], DataSourceDefinitionSupport.problems(row.protocol as String, row.json as String))
        Map d = definition()
        assertEquals("all", DataDefinedExtract.modeFor(d, false, true), "a window run still reads the whole catalogue")
        assertEquals(true, ((Map) d.metadata).windowIgnored)
        String doc = ((Map) ((List) d.steps)[0]).document
        assertFalse(doc.contains("mutation") || doc.contains("bulkOperation"), "paged queries only: the bulk slot stays the orders read's")
    }

    @Test
    void everyActiveVariantIsReadFlatAcrossPagesAndTheRestAreCounted() {
        Server server = new Server()
        Map r = read(server)
        assertEquals([], r.errors ?: [])
        Map<String, Map> by = ((List<Map>) r.records).collectEntries { [(it.variantId): it] }
        assertEquals(["1", "2", "5", "6"], by.keySet().sort(), "the draft and archived products' variants are dropped")
        assertEquals(["271-010-185-G", "P1", "Ring 1", "Gold", "Rings", "ACTIVE", false, "I1", true],
                [by["1"].sku, by["1"].productId, by["1"].productTitle, by["1"].variantTitle, by["1"].productType,
                 by["1"].productStatus, by["1"].isGiftCard, by["1"].inventoryItemId, by["1"].requiresShipping])
        assertEquals("143-018-S", by["2"].sku, "a SKU is trimmed, so it pairs with HotWax's and NetSuite's")
        assertEquals(null, by["5"].sku, "no SKU is kept as blank; the run ignores blank keys")
        assertEquals([true, false], [by["6"].isGiftCard, by["6"].requiresShipping])
        assertEquals(6, ((Map) r.counts).variantsRead as int)
        assertEquals(2, ((Map) r.counts).notActiveProductCount as int)
        assertEquals(3, server.calls.size(), "it follows the cursor to the last page")
    }

    @Test
    void itSignsWithTheShopsTokenOnTheShopsOwnAdminApi() {
        Server server = new Server()
        read(server)
        Map call = server.calls[0]
        assertEquals("https://shop.example.com/admin/api/2024-10/graphql.json", call.url)
        assertEquals("tok", ((Map) call.headers)["X-Shopify-Access-Token"])
        assertFalse(((Map) call.headers).containsKey("Authorization"))
    }

    @Test
    void theEndpointIsShopifysOwnRefreshesItsTokenAndOffersEveryRecordField() {
        def doc = new XmlSlurper().parse(seed("ShopifyProductVariantsSeedData.xml"))
        def connector = doc.'**'.find { it.name() == "darpan.reconciliation.SourceSystemConnector" && it.@systemEnumId == "SHOPIFY_PRODUCT_VARIANTS" }
        assertEquals(DataDefinedExtract.SERVICE_NAME, connector.@extractServiceName.toString())
        assertEquals(ID, connector.@dataSourceDefinitionId.toString())
        assertEquals("reconciliation.ShopifyDataDefinedServices.get#ShopifyConnectionFields", connector.@connectionFieldsServiceName.toString(),
                "a Darpan-app install's one-hour token is refreshed before the read signs")
        assertEquals("N", connector.@windowed.toString(), "a catalogue check must never read it as recent-only")
        assertEquals("SHOPIFY_AUTH_PRODUCT_VARIANTS", connector.@expectedSourceConfigType.toString(), "its own type: never shadows SHOPIFY")
        assertEquals("darpan.shopify.ShopifyAuthConfig", connector.@configEntityName.toString())
        def enumRow = doc.'**'.find { it.name() == "moqui.basic.Enumeration" && it.@enumId == "SHOPIFY_PRODUCT_VARIANTS" }
        assertEquals(["DarpanSystemSource", "SHOPIFY"], [enumRow.@enumTypeId.toString(), enumRow.@parentEnumId.toString()])
        List<String> fields = doc.'**'.findAll { it.name() == "darpan.reconciliation.SourceSystemConnectorField" && it.@systemEnumId == "SHOPIFY_PRODUCT_VARIANTS" }
                .collect { it.@fieldPath.toString() }
        Map record = (Map) definition().record
        assertEquals(((List<String>) record.fields).collect { "\$.records[*].${it}".toString() }.sort(), fields.sort(), "every record field is offered, nothing else")
        def primary = doc.'**'.findAll { it.name() == "darpan.reconciliation.SourceSystemConnectorField" && it.@isPrimaryIdCandidate == "Y" }
        assertEquals(['$.records[*].sku', '$.records[*].variantId'], primary.collect { it.@fieldPath.toString() }.sort())
    }
}
