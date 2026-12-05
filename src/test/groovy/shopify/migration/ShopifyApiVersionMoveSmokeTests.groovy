package shopify.migration

import darpan.facade.common.TenantAccessSupport
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import darpan.reconciliation.support.SharedMoqui
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.moqui.context.ExecutionContext

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertTrue

/** DAR-BE-456: migration SHOPIFY_API_2026_10 through Moqui: registered, dry run first, then the move, then nothing. */
@SharedMoqui
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation)
class ShopifyApiVersionMoveSmokeTests {
    static final String SERVICE = "migration.ShopifyMigrationServices.migrate#ApiVersionTo202610"
    private ExecutionContext ec

    @BeforeAll
    void setup() {
        ec = ReconciliationSmokeTestSupport.initMoqui(ReconciliationSmokeTestSupport.resolveBackendRoot(), "shopify-api-version-move-smoke")
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)
        // the boot loads no darpan-seed file by itself; a deploy loads this one
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://shopify-darpan/data/ShopifyMigrationSeedData.xml")
        asSystem {
            ec.entity.makeValue("moqui.security.UserGroup").setAll([userGroupId: "MOVE_T2", description: "Second Tenant",
                    groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID]).createOrUpdate()
            connection("MOVE_1", "KREWE", "2026-01")
            connection("MOVE_2", "MOVE_T2", "2025-07", [isActive: "N"])
            connection("MOVE_3", "MOVE_T2", "2026-01", [isArchived: "Y"])
            connection("MOVE_4", "KREWE", "unstable")
            connection("MOVE_5", "KREWE", "2026-10")
        }
    }

    @AfterAll
    void cleanup() {
        asSystem {
            ec.entity.find("darpan.shopify.ShopifyAuthConfig").condition("shopifyAuthConfigId", "like", "MOVE_%").deleteAll()
            ec.entity.find("darpan.migration.DarpanMigration").condition("migrationId", "SHOPIFY_API_2026_10").deleteAll()
        }
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void clear() { ec.message.clearErrors() }

    @Test @Order(1)
    void theMigrationIsRegisteredWithADryRun() {
        def row = asSystem { ec.entity.find("darpan.migration.DarpanMigration").condition("migrationId", "SHOPIFY_API_2026_10").useCache(false).one() }
        assertNotNull(row)
        assertEquals(SERVICE, row.serviceName)
        assertEquals("shopify-darpan", row.componentName)
        assertEquals("Y", row.supportsDryRun)
    }

    @Test @Order(2)
    void theDryRunNamesEveryMoveAndChangesNothing() {
        Map out = call(true)
        assertEquals(3, out.rowsChangedCount)
        String text = (out.messages as List).join("\n")
        assertTrue(text.startsWith("Would move 3 Shopify connection(s) to API 2026-10."), text)
        assertTrue(text.contains("Krewe (KREWE): connection MOVE_1, 2026-01 -> 2026-10"), text)
        assertTrue(text.contains("Second Tenant (MOVE_T2): connection MOVE_2 (switched off), 2025-07 -> 2026-10"), text)
        assertFalse(text.contains("MOVE_4") || text.contains("MOVE_5"), text)
        assertEquals("2026-01", version("MOVE_1"))
    }

    @Test @Order(3)
    void theRunMovesOlderVersionsInEveryTenantAndLeavesTheRest() {
        Map out = call(false)
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertEquals(3, out.rowsChangedCount)
        assertEquals(["2026-10", "2026-10", "2026-10", "unstable", "2026-10"], ["MOVE_1", "MOVE_2", "MOVE_3", "MOVE_4", "MOVE_5"].collect { version(it) })
    }

    @Test @Order(4)
    void aSecondRunChangesNothing() {
        assertEquals(0, call(false).rowsChangedCount)
    }

    private Map call(boolean dryRun) {
        return ec.service.sync().name(SERVICE).parameters([dryRun: dryRun]).disableAuthz().call() as Map
    }

    private String version(String id) {
        return asSystem { ec.entity.find("darpan.shopify.ShopifyAuthConfig").condition("shopifyAuthConfigId", id).useCache(false).one()?.apiVersion as String }
    }

    private void connection(String id, String tenant, String version, Map extra = [:]) {
        ec.entity.makeValue("darpan.shopify.ShopifyAuthConfig").setAll([shopifyAuthConfigId: id, companyUserGroupId: tenant,
                shopApiUrl: "https://${id.toLowerCase()}.myshopify.com".toString(), apiVersion: version, accessToken: "shpat_test"] + extra).createOrUpdate()
    }

    private <T> T asSystem(Closure<T> body) {
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try { return body.call() } finally { if (!wasDisabled) ec.artifactExecution.enableAuthz() }
    }
}
