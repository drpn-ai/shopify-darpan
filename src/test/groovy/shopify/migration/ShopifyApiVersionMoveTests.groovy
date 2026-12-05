package shopify.migration

import org.junit.jupiter.api.Test
import shopify.graphql.ShopifySourceCatalog

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertTrue

/** DAR-BE-456, migration SHOPIFY_API_2026_10: which Shopify connections move to API 2026-10, proven on plain rows (the plan is pure). */
class ShopifyApiVersionMoveTests {

    static Map conn(String id, String version, Map extra = [:]) {
        return [shopifyAuthConfigId: id, companyUserGroupId: "KREWE", tenantName: "Krewe", apiVersion: version] + extra
    }

    @Test
    void theTargetIsAVersionDarpanSupports() {
        assertTrue(ShopifySourceCatalog.SUPPORTED_API_VERSIONS.contains(ShopifyApiVersionMove.TARGET))
        assertEquals("2026-10", ShopifyApiVersionMove.TARGET)
    }

    @Test
    void everyOlderDatedVersionMovesAndNothingElseDoes() {
        Map p = ShopifyApiVersionMove.plan([conn("1", "2024-10"), conn("2", "2025-07"), conn("3", "2026-01"), conn("4", "2026-07"),
                                            conn("5", "2026-10"), conn("6", "2027-01"), conn("7", "unstable")])
        assertEquals(["1", "2", "3", "4"], p.moves*.shopifyAuthConfigId)
        assertTrue(p.moves.every { it.to == "2026-10" })
        assertEquals(["2024-10", "2025-07", "2026-01", "2026-07"], p.moves*.from)
        assertEquals([], p.left)
    }

    @Test
    void switchedOffAndBinnedConnectionsMoveToo_soARestoreIsNotOnADeadVersion() {
        Map p = ShopifyApiVersionMove.plan([conn("1", "2026-01", [isActive: "N"]), conn("2", "2026-01", [isArchived: "Y"])])
        assertEquals(["1", "2"], p.moves*.shopifyAuthConfigId)
        assertTrue(p.moves[0].line.contains("switched off"), p.moves[0].line as String)
        assertTrue(p.moves[1].line.contains("in the bin"), p.moves[1].line as String)
    }

    @Test
    void aStoredValueWithSpacesOrCapitalsIsReadAsItsVersion() {
        Map p = ShopifyApiVersionMove.plan([conn("1", " 2026-01 "), conn("2", "2026-10 ")])
        assertEquals(["1"], p.moves*.shopifyAuthConfigId)
    }

    @Test
    void aValueThatIsNotADatedVersionIsReportedAndLeft() {
        Map p = ShopifyApiVersionMove.plan([conn("1", "2026-1"), conn("2", ""), conn("3", "unstable")])
        assertEquals([], p.moves)
        assertEquals(["1", "2"], p.left*.shopifyAuthConfigId)
    }

    @Test
    void eachLineNamesTheTenantTheConnectionAndTheMove() {
        Map p = ShopifyApiVersionMove.plan([conn("100", "2026-01", [description: "Krewe US"])])
        assertEquals("Krewe (KREWE): connection 100 Krewe US, 2026-01 -> 2026-10", p.moves[0].line)
    }

    @Test
    void aSecondPlanAfterTheMovesChangesNothing() {
        List<Map> rows = [conn("1", "2025-10"), conn("2", "2026-01"), conn("3", "unstable")]
        Map first = ShopifyApiVersionMove.plan(rows)
        List<Map> after = rows.collect { Map r -> first.moves.find { it.shopifyAuthConfigId == r.shopifyAuthConfigId } ? r + [apiVersion: "2026-10"] : r }
        assertEquals([], ShopifyApiVersionMove.plan(after).moves)
    }

    @Test
    void movesAreOrderedByTenantThenConnection() {
        Map p = ShopifyApiVersionMove.plan([conn("200", "2026-01", [companyUserGroupId: "RAILS", tenantName: "Rails"]), conn("101", "2026-01"), conn("100", "2026-01")])
        assertEquals(["100", "101", "200"], p.moves*.shopifyAuthConfigId)
    }
}
