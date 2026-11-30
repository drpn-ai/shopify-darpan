package shopify.reconciliation.automation

/**
 * DAR-BE-434 (RAILS R13): Y when Shopify cancelled the order (it keeps cancelledAt then, null otherwise). Compared by the
 * rule "isCancelled requires isCancelled" against the OMS side's isCancelled (statusId ORDER_CANCELLED), so both emit "Y"/"N".
 */
class ShopifyOrderFlags {

    static String isCancelled(Object cancelledAt) {
        return cancelledAt != null && cancelledAt.toString().trim() ? "Y" : "N"
    }
}
