package shopify.graphql

import darpan.facade.common.TenantScopedFinder
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * DAR-BE-309 (S slice, Aditi 2026-12-09 "Default + overrides"). The Shopify Admin API versions Darpan accepts: the shipped
 * default (ShopifySourceCatalog.SUPPORTED_API_VERSIONS), plus every version a super admin saved supported = Y in
 * darpan.shopify.ShopifyApiVersionOverride, less every one saved supported = N (admin save#ShopifyApiVersion). So a new Shopify version
 * needs no deploy. A version in neither is refused, as before. When the table cannot be read the shipped default holds: never
 * "any version".
 */
class ShopifyApiVersions {
    private static final Logger logger = LoggerFactory.getLogger(ShopifyApiVersions)

    static final String SUPPORTED = "Y"
    static final String WITHDRAWN = "N"

    /** Test seam: answers version -> Y/N in place of the table. Null in production. */
    static Closure<Map<String, String>> overridesReader = null

    static void resetForTests() { overridesReader = null }

    /** The versions in effect now: the default plus saved Y, less saved N; the default alone when the overrides cannot be read. */
    static List<String> effective() {
        Map<String, String> saved
        try {
            saved = overrides()
        } catch (Throwable t) {
            logger.warn("Shopify API version overrides could not be read; the shipped list holds: {}", t.toString())
            return ShopifySourceCatalog.SUPPORTED_API_VERSIONS
        }
        return effective(ShopifySourceCatalog.SUPPORTED_API_VERSIONS, saved)
    }

    /** Pure: the default in its order, saved Y versions after it (sorted), less saved N. A key is normalized the catalog's way. */
    static List<String> effective(List<String> defaults, Map<String, String> overrides) {
        Map<String, String> byVersion = [:]
        (overrides ?: [:]).each { Object version, Object flag ->
            String v = ShopifySourceCatalog.normalizeApiVersion(version)
            String f = flag?.toString()?.trim()?.toUpperCase()
            if (v && f in [SUPPORTED, WITHDRAWN]) byVersion.put(v, f)
        }
        List<String> added = byVersion.findAll { it.value == SUPPORTED && !defaults.contains(it.key) }.keySet().sort()
        return (defaults + added).findAll { byVersion.get(it) != WITHDRAWN }.asImmutable()
    }

    /** The saved overrides, version -> Y/N; throws when they cannot be read (effective() then holds the default). */
    static Map<String, String> overrides() {
        if (overridesReader != null) return overridesReader.call()
        // Outside Moqui (unit tests, tools) nothing is saved.
        if (org.moqui.Moqui.getExecutionContextFactory() == null) return [:]
        def ec = org.moqui.Moqui.getExecutionContext()
        return TenantScopedFinder.findGlobalUnscopedPerRequest(ec, "darpan.shopify.ShopifyApiVersionOverride",
                "DAR-BE-309: platform-owned supported-version overrides, no tenant column")
                .selectFields(["apiVersion", "supported"])
                .useCache(true).list()
                .collectEntries { [(ShopifySourceCatalog.normalizeApiVersion(it.apiVersion)): it.supported as String] } as Map<String, String>
    }
}
