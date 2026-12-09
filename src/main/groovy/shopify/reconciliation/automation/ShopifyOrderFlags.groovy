package shopify.reconciliation.automation

/**
 * DAR-BE-434 (RAILS R13): Y when Shopify cancelled the order (it keeps cancelledAt then, null otherwise). Compared by the
 * rule "isCancelled requires isCancelled" against the OMS side's isCancelled (statusId ORDER_CANCELLED), so both emit "Y"/"N".
 */
class ShopifyOrderFlags {

    static String isCancelled(Object cancelledAt) {
        return cancelledAt != null && cancelledAt.toString().trim() ? "Y" : "N"
    }

    /**
     * DAR-BE-457 (Aditi: "you should check item fulfilments too"): the order's lines with nothing left to fulfil, by their
     * numeric line id (the id HotWax keeps as an item's externalId), comma-joined and sorted. A line is closed when its
     * unfulfilledQuantity is 0, or when Shopify never fulfils it (requiresShipping false: a membership, shipping
     * protection). Compared by "closedLineIds contains all completedLineIds", so a line HotWax shipped that Shopify still
     * shows open is a finding even when HotWax has not completed the whole order.
     * Null claims nothing: the lines were not read (the extract option withLineItems is off), or a line's open quantity
     * is missing or not a number, so which lines are open is unknown. No line closed is "".
     */
    static String closedLineIds(Object lineItems) {
        if (!(lineItems instanceof Collection)) return null
        SortedSet<String> closed = new TreeSet<String>()
        for (Object entry : (Collection) lineItems) {
            if (!(entry instanceof Map)) continue
            Map line = (Map) entry
            boolean neverFulfilled = line.get("requiresShipping") == Boolean.FALSE ||
                    line.get("requiresShipping")?.toString()?.trim()?.equalsIgnoreCase("false")
            BigDecimal open = number(line.get("unfulfilledQuantity"))
            if (open == null && !neverFulfilled) return null
            String id = lineId(line.get("id"))
            if (id && (neverFulfilled || open.signum() == 0)) closed.add(id)
        }
        return closed.join(",")
    }

    /**
     * DAR-BE-427: the latest of the order's fulfillments' createdAt, as a UTC instant ("2026-11-29T06:57:00Z"): when
     * Shopify made the fulfillment that left the order FULFILLED. The fulfillment sync buffer is measured from it (MEPHISTO
     * 2026-11-29: fulfilled 06:50-06:57 UTC, HotWax completed 07:01, read at 07:00). Null claims nothing: no fulfillment,
     * fulfillments not read, or one whose time is missing or unreadable (it could be the latest, so an older time would
     * end the buffer early).
     */
    static String lastFulfillmentAt(Object fulfillments) {
        if (!(fulfillments instanceof Collection) || ((Collection) fulfillments).isEmpty()) return null
        java.time.Instant last = null
        for (Object entry : (Collection) fulfillments) {
            Object created = entry instanceof Map ? ((Map) entry).get("createdAt") : null
            if (created == null || !created.toString().trim()) return null
            java.time.Instant at
            try {
                at = java.time.OffsetDateTime.parse(created.toString().trim()).toInstant()
            } catch (java.time.format.DateTimeParseException ignored) {
                return null
            }
            if (last == null || at.isAfter(last)) last = at
        }
        return last.toString()
    }

    private static BigDecimal number(Object value) {
        if (value == null) return null
        try { return new BigDecimal(value.toString().trim()) } catch (NumberFormatException ignored) { return null }
    }

    /** A line's numeric id: "50963322536068" as it is, the number at the end of "gid://shopify/LineItem/50963322536068". */
    private static String lineId(Object id) {
        String text = id?.toString()?.trim()
        if (!text) return null
        def matcher = text =~ /(\d+)$/
        return matcher.find() ? matcher.group(1) : text
    }
}
