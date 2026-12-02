package shopify.graphql

/**
 * DAR-BE-447 (5), Aditi 2026-12-02: "nothing should be left unchecked EVER". An order's own lists (its lines, returns, a
 * return's exchange items) come a page at a time inside the orders page; when one says it has more, the rest of that one
 * list is asked for, by cursor, for that node alone, to the end. Only an order with that many pays the extra calls.
 */
class ShopifyNestedPages {

    static final int PAGE_SIZE = 50

    /**
     * The rest of nodeId's field (a connection on typeName, selecting selection on each node), from after to the last page:
     * [ok: true, nodes, calls] or [ok: false, errors, calls]. A cursor that does not move fails it, never a silent stop.
     */
    static Map rest(Closure exec, Map authConfig, Map transportOptions, String nodeId, String typeName, String field,
                    String selection, String after) {
        String document = """query DarpanNestedRest(\$id: ID!, \$first: Int!, \$after: String) {
  node(id: \$id) {
    ... on ${typeName} {
      ${field}(first: \$first, after: \$after) {
        pageInfo { hasNextPage endCursor }
        nodes { ${selection} }
      }
    }
  }
}"""
        List nodes = []
        Set<String> seen = new HashSet<String>([after])
        String cursor = after
        int calls = 0
        while (true) {
            calls++
            Map result = (Map) exec(authConfig, document, [id: nodeId, first: PAGE_SIZE, after: cursor], transportOptions)
            if (result?.ok != true) return [ok: false, calls: calls, errors: ((result?.errors ?: ["no answer"]) as List).collect { it.toString() }]
            Object node = ((Map) (result.data ?: [:])).get("node")
            Object connection = node instanceof Map ? ((Map) node).get(field) : null
            if (!(connection instanceof Map)) return [ok: false, calls: calls, errors: ["Shopify gave no ${field} for ${nodeId}".toString()]]
            nodes.addAll((List) (((Map) connection).get("nodes") ?: []))
            Map pageInfo = (Map) (((Map) connection).get("pageInfo") ?: [:])
            if (pageInfo.get("hasNextPage") != true) return [ok: true, nodes: nodes, calls: calls]
            String next = pageInfo.get("endCursor")?.toString()?.trim()
            if (!next || !seen.add(next)) {
                return [ok: false, calls: calls, errors: ["Shopify said ${nodeId} has more ${field} but gave no new cursor".toString()]]
            }
            cursor = next
        }
    }

    /** The most Shopify gives in one plain list (a list with no cursor, such as Order.refunds or Order.fulfillments). */
    static final int SHOPIFY_MOST = 250

    /**
     * nodeId's plain list field (no cursor), asked for at Shopify's most: [ok: true, nodes, full] or [ok: false, errors].
     * full means it came back with SHOPIFY_MOST items, so there may be more than Shopify will give.
     */
    static Map wholeList(Closure exec, Map authConfig, Map transportOptions, String nodeId, String typeName, String field,
                         String selection) {
        String document = """query DarpanWholeList(\$id: ID!) {
  node(id: \$id) { ... on ${typeName} { ${field}(first: ${SHOPIFY_MOST}) { ${selection} } } }
}"""
        Map result = (Map) exec(authConfig, document, [id: nodeId], transportOptions)
        if (result?.ok != true) return [ok: false, errors: ((result?.errors ?: ["no answer"]) as List).collect { it.toString() }]
        Object node = ((Map) (result.data ?: [:])).get("node")
        Object list = node instanceof Map ? ((Map) node).get(field) : null
        if (!(list instanceof List)) return [ok: false, errors: ["Shopify gave no ${field} for ${nodeId}".toString()]]
        return [ok: true, nodes: list, full: ((List) list).size() >= SHOPIFY_MOST]
    }

    /**
     * The whole of a connection that came back full (it says it has more, or it holds as many as were asked for and
     * carries no cursor): the rest after its cursor, or the whole list again when it has none. [ok, nodes] or [ok: false, errors].
     */
    static Map whole(Closure exec, Map authConfig, Map transportOptions, Object connection, String nodeId, String typeName,
                     String field, String selection) {
        String after = hasMore(connection) ? endCursor(connection) : null
        Map more = rest(exec, authConfig, transportOptions, nodeId, typeName, field, selection, after)
        if (more.ok != true || !after) return more
        return [ok: true, nodes: nodesOf(connection) + (List) more.nodes, calls: more.calls]
    }

    /** Whether a connection may hold more than it returned: it says so, or it is as full as asked (first > 0). */
    static boolean mayHaveMore(Object connection, int first) {
        return hasMore(connection) || (first > 0 && nodesOf(connection).size() >= first)
    }

    /** A connection's nodes, from nodes or edges. */
    static List nodesOf(Object connection) {
        if (!(connection instanceof Map)) return []
        Object nodes = ((Map) connection).get("nodes")
        if (nodes instanceof List) return (List) nodes
        Object edges = ((Map) connection).get("edges")
        return edges instanceof List ? ((List) edges).collect { it instanceof Map ? ((Map) it).get("node") : null }.findAll { it != null } : []
    }

    /** Whether a connection read inside a page says it has more. */
    static boolean hasMore(Object connection) {
        Object pageInfo = connection instanceof Map ? ((Map) connection).get("pageInfo") : null
        return pageInfo instanceof Map && ((Map) pageInfo).get("hasNextPage") == true
    }

    /** The cursor to read the rest of a connection from. */
    static String endCursor(Object connection) {
        Object pageInfo = connection instanceof Map ? ((Map) connection).get("pageInfo") : null
        return pageInfo instanceof Map ? ((Map) pageInfo).get("endCursor")?.toString() : null
    }
}
