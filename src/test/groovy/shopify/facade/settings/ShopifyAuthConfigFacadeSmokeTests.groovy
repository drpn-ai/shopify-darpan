package shopify.facade.settings

import darpan.facade.common.TenantAccessSupport
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ArtifactExecutionInfo
import org.moqui.context.ExecutionContext

import java.nio.file.Path
import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ShopifyAuthConfigFacadeSmokeTests {
    private static final String TEST_USER_ID = "TEST_CUSTOMER_USER"
    private static final String KREWE = "KREWE"
    private static final String GORJANA = "GORJANA"
    private static final Timestamp TEST_FROM_DATE = Timestamp.valueOf("2026-05-01 00:00:00")

    private ExecutionContext ec

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "shopify-auth-config-smoke")
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/DarpanSystemSourceSeedData.xml",
                "component://darpan/data/DatasetSeedData.xml")
        seedPermissionGroup(TenantAccessSupport.DARPAN_TENANT_ADMIN_GROUP_ID, "Can manage tenant-scoped Darpan settings")
        seedPermissionGroup(TenantAccessSupport.DARPAN_COMPANY_VIEW_ONLY_GROUP_ID, "Can view tenant-scoped Darpan data but cannot mutate it")
        replaceTenantPermission(KREWE, TenantAccessSupport.DARPAN_COMPANY_VIEW_ONLY_GROUP_ID)
        seedTenant(GORJANA, "Gorjana")
        seedShopifyFixtures()
    }

    @AfterAll
    void cleanup() {
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void clearErrors() {
        ec.message.clearErrors()
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, KREWE)
    }

    @Test
    void listsOnlyReturnRowsForTheActiveTenant() {
        assertTenantVisibleRows(KREWE, ["KREWE_SHOPIFY"])
        assertTenantVisibleRows(GORJANA, ["GORJANA_SHOPIFY"])
    }

    @Test
    void listAndGetResponsesOnlyExposeSecretIndicators() {
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, KREWE)

        Map<String, Object> listResult = listFacade()
        List<Map<String, Object>> configs = (List<Map<String, Object>>) (listResult.shopifyAuthConfigs ?: [])
        assertEquals(["KREWE_SHOPIFY"], configs.collect { Map<String, Object> row -> row.shopifyAuthConfigId })
        assertTrue(configs.first().hasAccessToken as boolean)
        assertEquals("America/Chicago", configs.first().timeZone)
        assertNoRawCredentialFields(configs)

        ec.message.clearErrors()
        Map<String, Object> getResult = getFacade("KREWE_SHOPIFY")
        assertTrue((Boolean) getResult.ok, getResult.errors?.toString())
        Map<String, Object> config = (Map<String, Object>) getResult.shopifyAuthConfig
        assertTrue(config.hasAccessToken as boolean)
        assertEquals("America/Chicago", config.timeZone)
        assertNoRawCredentialFields(getResult.shopifyAuthConfig)
    }

    @Test
    void viewOnlyTenantCanReadButCannotCreateOrUpdateConfigs() {
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, KREWE)

        Map<String, Object> listResult = listFacade()
        assertTrue((Boolean) listResult.ok, listResult.errors?.toString())

        ec.message.clearErrors()
        Map<String, Object> createResult = saveFacade([
            description        : "Blocked view-only create",
            shopApiUrl         : "https://blocked.myshopify.com/admin/api",
            apiVersion         : "2025-10",
            accessToken        : "blocked-token",
            canReadOrders      : true,
        ])
        assertFalse((Boolean) createResult.ok)
        assertTrue((createResult.errors ?: []).join(" ").contains("view access"))
        assertNull(findOne([description: "Blocked view-only create"]))

        ec.message.clearErrors()
        Map<String, Object> updateResult = saveFacade([
            shopifyAuthConfigId: "KREWE_SHOPIFY",
            description        : "Blocked view-only update",
            shopApiUrl         : "https://blocked-update.myshopify.com/admin/api",
            apiVersion         : "2025-10",
            canReadOrders      : false,
        ])
        assertFalse((Boolean) updateResult.ok)
        assertTrue((updateResult.errors ?: []).join(" ").contains("view access"))
        assertEquals("Krewe Shopify", findOne([shopifyAuthConfigId: "KREWE_SHOPIFY"]).description)
    }

    @Test
    void activeTenantCannotUpdateAnotherTenantConfig() {
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, GORJANA)

        Map<String, Object> result = saveFacade([
            shopifyAuthConfigId: "KREWE_SHOPIFY",
            description        : "Cross tenant edit",
            shopApiUrl         : "https://cross-tenant.myshopify.com/admin/api",
            apiVersion         : "2025-10",
            canReadOrders      : true,
        ])

        assertFalse((Boolean) result.ok)
        // DAR-BE-005 (Task 7): collapsed to the same "was not found" text a nonexistent id would
        // produce. GORJANA has no standing on KREWE_SHOPIFY at all (not owner, not a shared peer),
        // so the old distinguishing "is not available in your active tenant" message would have
        // let any authenticated caller probe arbitrary ids for existence — the exact oracle class
        // Task 4 closed for grants and Task 6 closed for the reference validators.
        assertTrue((result.errors ?: []).join(" ").contains("was not found"))
        assertEquals("Krewe Shopify", findOne([shopifyAuthConfigId: "KREWE_SHOPIFY"]).description)
    }

    /** DAR-BE-135: a named id only updates. Another tenant's id and a missing one answer alike; neither creates. */
    @Test
    void aForeignIdAndAMissingIdAnswerAlikeAndNeitherCreatesARow() {
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, GORJANA)
        Map<String, Object> params = [description: "Probe", shopApiUrl: "https://probe.myshopify.com/admin/api",
                                      apiVersion: "2025-10", accessToken: "probe-token", canReadOrders: true]

        Map<String, Object> foreign = saveFacade(params + [shopifyAuthConfigId: "KREWE_SHOPIFY"])
        ec.message.clearErrors()
        Map<String, Object> missing = saveFacade(params + [shopifyAuthConfigId: "NO_SUCH_SHOPIFY"])

        assertFalse((Boolean) foreign.ok)
        assertFalse((Boolean) missing.ok)
        assertEquals(["Shopify auth config 'KREWE_SHOPIFY' was not found."], foreign.errors)
        assertEquals(["Shopify auth config 'NO_SUCH_SHOPIFY' was not found."], missing.errors)
        assertNull(findOne([shopifyAuthConfigId: "NO_SUCH_SHOPIFY"]), "a caller-named id must never create a row")
        assertEquals("Krewe Shopify", findOne([shopifyAuthConfigId: "KREWE_SHOPIFY"]).description)
    }

    @Test
    void saveRejectsShopApiUrlsOutsideTheOutboundPolicy() {
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, GORJANA)

        Map<String, Object> nonPartnerResult = saveFacade([
            shopifyAuthConfigId: "GORJANA_BAD_HOST",
            description        : "Non-partner host",
            shopApiUrl         : "https://example.com/admin/api",
            apiVersion         : "2025-10",
            accessToken        : "blocked-token",
        ])
        assertFalse((Boolean) nonPartnerResult.ok)
        assertTrue((nonPartnerResult.errors ?: []).join(" ").contains("allow-list"))
        assertNull(findOne([shopifyAuthConfigId: "GORJANA_BAD_HOST"]))

        ec.message.clearErrors()
        Map<String, Object> httpResult = saveFacade([
            shopifyAuthConfigId: "GORJANA_HTTP",
            description        : "Plain http",
            shopApiUrl         : "http://gorjana.myshopify.com/admin/api",
            apiVersion         : "2025-10",
            accessToken        : "blocked-token",
        ])
        assertFalse((Boolean) httpResult.ok)
        assertTrue((httpResult.errors ?: []).join(" ").contains("https"))
        assertNull(findOne([shopifyAuthConfigId: "GORJANA_HTTP"]))
    }

    @Test
    void savingWithoutReplacementTokenPreservesStoredToken() {
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, GORJANA)

        Map<String, Object> result = saveFacade([
            shopifyAuthConfigId: "GORJANA_SHOPIFY",
            description        : "Gorjana Shopify Updated",
            shopApiUrl         : "https://gorjana.myshopify.com/admin/api/", // same shop: a moved one needs the token again (DAR-BE-255)
            apiVersion         : "2025-10",
            accessToken        : "",
            isActive           : true,
            canReadOrders      : false,
        ])

        assertTrue((Boolean) result.ok, result.errors?.toString())
        def saved = findOne([shopifyAuthConfigId: "GORJANA_SHOPIFY"])
        assertEquals("gorjana-shopify-token", saved.accessToken)
        assertEquals("https://gorjana.myshopify.com/admin/api", saved.shopApiUrl)
        assertEquals("America/Los_Angeles", saved.timeZone)
        assertEquals("N", saved.canReadOrders)
        assertTrue(((Map<String, Object>) result.savedShopifyAuthConfig).hasAccessToken as boolean)
    }

    @Test
    void tenantAdminCanPersistOrderReadPermissionCheckbox() {
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, GORJANA)

        Map<String, Object> createResult = saveFacade([
            description        : "Created Shopify",
            shopApiUrl         : "https://created.myshopify.com/admin/api",
            apiVersion         : "2025-10",
            timeZone           : "America/New_York",
            accessToken        : "created-shopify-token",
            isActive           : true,
            canReadOrders      : true,
        ])

        assertTrue((Boolean) createResult.ok, createResult.errors?.toString())
        String createdId = ((Map<String, Object>) createResult.savedShopifyAuthConfig).shopifyAuthConfigId
        assertTrue(createdId ==~ /\d+/, "DAR-BE-135: a new config takes a minted id, got ${createdId}")
        assertTenantOwnership([shopifyAuthConfigId: createdId])
        assertEquals("Y", findOne([shopifyAuthConfigId: createdId]).canReadOrders)
        assertEquals("America/New_York", findOne([shopifyAuthConfigId: createdId]).timeZone)
        assertTrue(((Map<String, Object>) createResult.savedShopifyAuthConfig).canReadOrders as boolean)
    }

    @Test
    void saveRejectsInvalidTimezone() {
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, GORJANA)

        Map<String, Object> result = saveFacade([
            shopifyAuthConfigId: "GORJANA_BAD_TZ",
            description        : "Bad timezone",
            shopApiUrl         : "https://bad-tz.myshopify.com/admin/api",
            apiVersion         : "2025-10",
            timeZone           : "Central",
            accessToken        : "bad-tz-token",
            canReadOrders      : true,
        ])

        assertFalse((Boolean) result.ok)
        assertTrue((result.errors ?: []).join(" ").contains("Shopify timezone is invalid"))
        assertNull(findOne([shopifyAuthConfigId: "GORJANA_BAD_TZ"]))
    }

    @Test
    void tenantAdminCanDeleteOwnConfigButViewOnlyTenantCannotDelete() {
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, GORJANA)

        Map<String, Object> createResult = saveFacade([
            description        : "Delete Shopify",
            shopApiUrl         : "https://delete.myshopify.com/admin/api",
            apiVersion         : "2025-10",
            accessToken        : "delete-shopify-token",
            isActive           : true,
            canReadOrders      : true,
        ])
        assertTrue((Boolean) createResult.ok, createResult.errors?.toString())
        String createdId = ((Map<String, Object>) createResult.savedShopifyAuthConfig).shopifyAuthConfigId
        assertTenantOwnership([shopifyAuthConfigId: createdId])

        ec.message.clearErrors()
        Map<String, Object> deleteResult = deleteFacade(createdId)
        assertTrue((Boolean) deleteResult.ok, deleteResult.errors?.toString())
        assertEquals(true, deleteResult.deleted)
        assertEquals(createdId, deleteResult.deletedShopifyAuthConfigId)
        assertNull(findOne([shopifyAuthConfigId: createdId]))

        ec.message.clearErrors()
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, KREWE)
        Map<String, Object> blockedResult = deleteFacade("KREWE_SHOPIFY")
        assertFalse((Boolean) blockedResult.ok)
        assertTrue((blockedResult.errors ?: []).join(" ").contains("view access"))
        assertEquals("Krewe Shopify", findOne([shopifyAuthConfigId: "KREWE_SHOPIFY"]).description)
    }

    /**
     * OC232 (DAR-BE-420, Shopify): deleting a connection drops the data kept for it, in the owner and in every tenant that
     * ever read through it (a revoked peer; an active grant blocks the delete), so a later shop/redact, which finds a store
     * only through its connections, leaves nothing behind. Another connection's copy stays.
     */
    @Test
    void deletingAConnectionDropsWhatEveryTenantKeptThroughIt() {
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, GORJANA)
        Map<String, Object> created = saveFacade([description: "Kept delete", shopApiUrl: "https://kept-delete.myshopify.com/admin/api",
                apiVersion: "2025-10", accessToken: "kept-delete-token", isActive: true])
        assertTrue((Boolean) created.ok, created.errors?.toString())
        String id = ((Map<String, Object>) created.savedShopifyAuthConfig).shopifyAuthConfigId
        ec.entity.makeValue("moqui.basic.EnumerationType").setAll([enumTypeId: "DarpanSharedConfigType", description: "shared config types"]).createOrUpdate()
        ec.entity.makeValue("moqui.basic.Enumeration").setAll([enumId: "SCFG_SHOPIFY_AUTH", description: "Shopify auth config",
                enumTypeId: "DarpanSharedConfigType"]).createOrUpdate()
        ec.entity.makeValue("darpan.auth.ConfigTenantAccess").setAll([configTypeEnumId: "SCFG_SHOPIFY_AUTH", configId: id, tenantUserGroupId: KREWE,
                fromDate: TEST_FROM_DATE, thruDate: Timestamp.valueOf("2026-06-01 00:00:00")]).createOrUpdate()
        try {
            keptCopy(GORJANA, "XDEL_DS_G", id)
            keptCopy(KREWE, "XDEL_DS_K", id)
            keptCopy(GORJANA, "XDEL_DS_OTHER", "GORJANA_SHOPIFY")
            ec.message.clearErrors()
            Map<String, Object> deleted = deleteFacade(id)
            assertTrue((Boolean) deleted.ok, deleted.errors?.toString())
            assertFalse(keptDataLeft(GORJANA, "XDEL_DS_G", id), "the owner's kept data goes with the connection")
            assertFalse(keptDataLeft(KREWE, "XDEL_DS_K", id), "a former peer's kept data read through it goes too")
            assertTrue(keptDataLeft(GORJANA, "XDEL_DS_OTHER", "GORJANA_SHOPIFY"), "another connection's copy stays")
        } finally {
            ec.entity.find("darpan.auth.ConfigTenantAccess").condition("configId", id).deleteAll()
            ec.entity.find("darpan.shopify.ShopifyDeletedConnection").condition("shopifyAuthConfigId", id).deleteAll()
            ["darpan.idindex.RecordIdIndex", "darpan.idindex.RecordIdIndexCursor", "darpan.idindex.RecordIdIndexDrop", "darpan.dataset.DatasetRead",
             "darpan.dataset.Dataset"].each { ec.entity.find(it).condition("companyUserGroupId", "in", [GORJANA, KREWE]).deleteAll() }
        }
    }

    /**
     * OC245 (Aditi 2026-11-29): deleting a connection leaves a tombstone, one row per tenant that read the store through it (the
     * owner and a revoked peer), so a later shop/redact can still find and erase that store's audit evidence. It holds the store
     * and the app, never the token; and shop/redact deletes it.
     */
    @Test
    void deletingAConnectionLeavesATombstoneForEveryTenantThatReadThroughIt() {
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, GORJANA)
        Map<String, Object> created = saveFacade([description: "Tombstone", shopApiUrl: "https://Tomb-Stone.myshopify.com/admin/api",
                apiVersion: "2025-10", accessToken: "tombstone-token", isActive: true])
        assertTrue((Boolean) created.ok, created.errors?.toString())
        String id = ((Map<String, Object>) created.savedShopifyAuthConfig).shopifyAuthConfigId
        ec.entity.makeValue("moqui.basic.EnumerationType").setAll([enumTypeId: "DarpanSharedConfigType", description: "shared config types"]).createOrUpdate()
        ec.entity.makeValue("moqui.basic.Enumeration").setAll([enumId: "SCFG_SHOPIFY_AUTH", description: "Shopify auth config",
                enumTypeId: "DarpanSharedConfigType"]).createOrUpdate()
        ec.entity.makeValue("darpan.auth.ConfigTenantAccess").setAll([configTypeEnumId: "SCFG_SHOPIFY_AUTH", configId: id, tenantUserGroupId: KREWE,
                fromDate: TEST_FROM_DATE, thruDate: Timestamp.valueOf("2026-06-01 00:00:00")]).createOrUpdate()
        try {
            ec.message.clearErrors()
            Map<String, Object> deleted = deleteFacade(id)
            assertTrue((Boolean) deleted.ok, deleted.errors?.toString())
            List rows = ec.entity.find("darpan.shopify.ShopifyDeletedConnection").condition("shopifyAuthConfigId", id).useCache(false).list()
            assertEquals([GORJANA, KREWE] as Set, rows*.tenantUserGroupId as Set, "the owner and the revoked peer")
            assertEquals(["tomb-stone.myshopify.com"], rows*.shopDomain.unique())
            assertTrue(rows.every { it.deletedDate != null })
            assertEquals(["shopifyAuthConfigId", "tenantUserGroupId", "shopDomain", "shopifyAppId", "deletedDate"] as Set,
                    ec.entity.getEntityDefinition("darpan.shopify.ShopifyDeletedConnection").getAllFieldNames()
                            .findAll { !(it in ["lastUpdatedStamp"]) } as Set, "minimal fields: no token, no secret")

            ec.message.clearErrors()
            Map out = ec.service.sync().name("privacy.ShopifyPrivacyRequestServices.redact#Shop")
                    .parameters([shopDomain: "tomb-stone.myshopify.com"]).disableAuthz().call()
            assertFalse(ec.message.hasError(), ec.message.errorsString)
            assertTrue(((Map) out.result.deletedByTenant).keySet().containsAll([GORJANA, KREWE]))
            assertEquals(0L, ec.entity.find("darpan.shopify.ShopifyDeletedConnection").condition("shopifyAuthConfigId", id).useCache(false).count(),
                    "shop/redact deletes the tombstone")
        } finally {
            ec.entity.find("darpan.auth.ConfigTenantAccess").condition("configId", id).deleteAll()
            ec.entity.find("darpan.shopify.ShopifyDeletedConnection").condition("shopifyAuthConfigId", id).deleteAll()
        }
    }

    private void keptCopy(String t, String datasetId, String connection) {
        Timestamp now = ec.user.nowTimestamp
        ec.entity.makeValue("darpan.dataset.Dataset").setAll([datasetId: datasetId, companyUserGroupId: t, systemEnumId: "SHOPIFY",
                sourceConfigId: connection, optionsHash: "h-${datasetId}".toString(), statusId: "DST_ACTIVE", readRuleEnumId: "DRR_CHANGED_SINCE",
                idField: "id", stampField: "updatedAt", windowField: "createdAt"]).createOrUpdate()
        ec.entity.makeValue("darpan.dataset.DatasetRead").setAll([datasetId: datasetId, readSeqId: "000001", companyUserGroupId: t,
                readKindEnumId: "DRK_FULL", statusId: "DRS_DONE", readAt: now]).createOrUpdate()
        ec.entity.makeValue("darpan.idindex.RecordIdIndex").setAll([rowKey: "rk-${datasetId}".toString(), companyUserGroupId: t, idNorm: "1001",
                idRaw: "1001", systemCode: "SHOPIFY", systemEnumId: "SHOPIFY", connectionId: connection, recordKind: "ORDER", recordKey: "1001",
                fieldPath: "id", role: "OWN", lastSeenAt: now]).createOrUpdate()
        File dir = darpan.dataset.DatasetRefreshSupport.datasetDir(ec, t, datasetId)
        dir.mkdirs()
        new File(dir, "current.json").text = '{"version":"v1"}'
    }

    private boolean keptDataLeft(String t, String datasetId, String connection) {
        return ec.entity.find("darpan.dataset.Dataset").condition([companyUserGroupId: t, datasetId: datasetId]).useCache(false).count() > 0 ||
                ec.entity.find("darpan.idindex.RecordIdIndex").condition([companyUserGroupId: t, connectionId: connection]).useCache(false).count() > 0 ||
                darpan.dataset.DatasetRefreshSupport.datasetDir(ec, t, datasetId).exists()
    }

    private void assertTenantVisibleRows(String tenantId, List<String> expectedIds) {
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, tenantId)
        ec.message.clearErrors()

        Map<String, Object> result = listFacade()
        assertTrue((Boolean) result.ok, result.errors?.toString())
        List<Map<String, Object>> configs = (List<Map<String, Object>>) (result.shopifyAuthConfigs ?: [])
        List<String> visibleIds = configs.collect { Map<String, Object> row -> row.shopifyAuthConfigId }
        assertTrue(visibleIds.containsAll(expectedIds), "Expected ${expectedIds} in ${visibleIds}")
        assertTrue(configs.every { Map<String, Object> row -> row.companyUserGroupId == tenantId })
    }

    private Map<String, Object> listFacade() {
        return (Map<String, Object>) ec.service.sync()
            .name("facade.ShopifyFacadeServices.list#ShopifyAuthConfigs")
            .parameters([
                pageIndex: 0,
                pageSize : 20,
                query    : "",
            ])
            .disableAuthz()
            .call()
    }

    private Map<String, Object> getFacade(String configId) {
        return (Map<String, Object>) ec.service.sync()
            .name("facade.ShopifyFacadeServices.get#ShopifyAuthConfig")
            .parameters([shopifyAuthConfigId: configId])
            .disableAuthz()
            .call()
    }

    private Map<String, Object> saveFacade(Map<String, Object> parameters) {
        return (Map<String, Object>) ec.service.sync()
            .name("facade.ShopifyFacadeServices.save#ShopifyAuthConfig")
            .parameters(parameters)
            .disableAuthz()
            .call()
    }

    private Map<String, Object> deleteFacade(String configId) {
        return (Map<String, Object>) ec.service.sync()
            .name("facade.ShopifyFacadeServices.delete#ShopifyAuthConfig")
            .parameters([shopifyAuthConfigId: configId])
            .disableAuthz()
            .call()
    }

    private void assertTenantOwnership(Map<String, Object> pkFields) {
        def record = findOne(pkFields)
        assertEquals(GORJANA, record.companyUserGroupId)
        assertEquals(TEST_USER_ID, record.createdByUserId)
    }

    private def findOne(Map<String, Object> pkFields) {
        return ec.entity.find(ShopifyAuthConfigSupport.ENTITY_NAME)
            .condition(pkFields)
            .disableAuthz()
            .useCache(false)
            .one()
    }

    private void seedPermissionGroup(String permissionGroupId, String description) {
        upsertEntityValue("moqui.security.UserGroup", [userGroupId: permissionGroupId], [
            userGroupId    : permissionGroupId,
            description    : description,
            groupTypeEnumId: TenantAccessSupport.DARPAN_PERMISSION_GROUP_TYPE_ENUM_ID,
        ])
    }

    private void seedTenant(String tenantId, String label) {
        upsertEntityValue("moqui.security.UserGroup", [userGroupId: tenantId], [
            userGroupId    : tenantId,
            description    : label,
            groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID,
        ])
        upsertEntityValue("moqui.security.UserGroupMember", [
            userGroupId: tenantId,
            userId     : TEST_USER_ID,
            fromDate   : TEST_FROM_DATE,
        ], [
            userGroupId: tenantId,
            userId     : TEST_USER_ID,
            fromDate   : TEST_FROM_DATE,
        ])
        replaceTenantPermission(tenantId, TenantAccessSupport.DARPAN_TENANT_ADMIN_GROUP_ID)
    }

    private void replaceTenantPermission(String tenantId, String permissionGroupId) {
        boolean alreadyDisabled = ec.artifactExecution.disableAuthz()
        ArtifactExecutionInfo aei = ec.artifactExecution.push(
            "replaceShopifyTenantPermission",
            ArtifactExecutionInfo.AT_OTHER,
            ArtifactExecutionInfo.AUTHZA_ALL,
            false
        )
        ec.artifactExecution.setAnonymousAuthorizedAll()
        try {
            ec.entity.find(TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME)
                .condition("tenantUserGroupId", tenantId)
                .condition("userId", TEST_USER_ID)
                .disableAuthz()
                .useCache(false)
                .list()
                .each { it.delete() }
        } finally {
            ec.artifactExecution.pop(aei)
            if (!alreadyDisabled) ec.artifactExecution.enableAuthz()
        }
        upsertEntityValue(TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME, [
            tenantUserGroupId    : tenantId,
            userId               : TEST_USER_ID,
            permissionUserGroupId: permissionGroupId,
            fromDate             : TEST_FROM_DATE,
        ], [
            tenantUserGroupId    : tenantId,
            userId               : TEST_USER_ID,
            permissionUserGroupId: permissionGroupId,
            fromDate             : TEST_FROM_DATE,
        ])
    }

    private void seedShopifyFixtures() {
        upsertEntityValue(ShopifyAuthConfigSupport.ENTITY_NAME, [shopifyAuthConfigId: "KREWE_SHOPIFY"], [
            shopifyAuthConfigId: "KREWE_SHOPIFY",
            description        : "Krewe Shopify",
            companyUserGroupId : KREWE,
            createdByUserId    : TEST_USER_ID,
            shopApiUrl         : "https://krewe.myshopify.com/admin/api",
            apiVersion         : "2025-10",
            timeZone           : "America/Chicago",
            accessToken        : "krewe-shopify-token",
            isActive           : "Y",
            canReadOrders      : "Y",
        ])
        upsertEntityValue(ShopifyAuthConfigSupport.ENTITY_NAME, [shopifyAuthConfigId: "GORJANA_SHOPIFY"], [
            shopifyAuthConfigId: "GORJANA_SHOPIFY",
            description        : "Gorjana Shopify",
            companyUserGroupId : GORJANA,
            createdByUserId    : TEST_USER_ID,
            shopApiUrl         : "https://gorjana.myshopify.com/admin/api",
            apiVersion         : "2025-10",
            timeZone           : "America/Los_Angeles",
            accessToken        : "gorjana-shopify-token",
            isActive           : "Y",
            canReadOrders      : "Y",
        ])
    }

    private static void assertNoRawCredentialFields(Object payload) {
        if (payload instanceof Map) {
            Map map = (Map) payload
            ["accessToken", "password", "privateKey", "apiToken", "privateKeyPem"].each { String fieldName ->
                assertFalse(map.containsKey(fieldName), "Response must not expose ${fieldName}: ${map}")
            }
            map.values().each { Object value -> assertNoRawCredentialFields(value) }
        } else if (payload instanceof Iterable) {
            ((Iterable) payload).each { Object value -> assertNoRawCredentialFields(value) }
        }
    }

    private void upsertEntityValue(String entityName, Map<String, Object> pkFields, Map<String, Object> fields) {
        boolean alreadyDisabled = ec.artifactExecution.disableAuthz()
        ArtifactExecutionInfo aei = ec.artifactExecution.push(
            "seedShopifyAuthConfig",
            ArtifactExecutionInfo.AT_OTHER,
            ArtifactExecutionInfo.AUTHZA_ALL,
            false
        )
        ec.artifactExecution.setAnonymousAuthorizedAll()
        try {
            def existing = ec.entity.find(entityName)
                .condition(pkFields)
                .disableAuthz()
                .useCache(false)
                .one()
            if (existing != null) return

            ec.service.sync()
                .name("store#${entityName}")
                .parameters(fields)
                .disableAuthz()
                .call()
        } finally {
            ec.artifactExecution.pop(aei)
            if (!alreadyDisabled) ec.artifactExecution.enableAuthz()
        }
    }
}
