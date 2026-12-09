package shopify.graphql

import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.ZonedDateTime

import static darpan.common.ValueSupport.normalize
import static darpan.common.ValueSupport.normalizeBool
import static darpan.common.ValueSupport.normalizeInt

class ShopifyGraphqlQueryBuilder {
    static final String DEFAULT_SOURCE_DEFINITION_ID = ShopifySourceCatalog.SHOPIFY_ORDERS

    static Map<String, Object> buildQuery(Map<String, Object> requirements) {
        Map<String, Object> resolved = resolveSourceSelection(requirements, false)
        Map<String, Object> source = (Map<String, Object>) resolved.source
        Map<String, Map<String, Object>> fieldsByPath = (Map<String, Map<String, Object>>) resolved.fieldsByPath
        List<String> selectedFieldPaths = (List<String>) resolved.selectedFieldPaths

        Map<String, Object> filters = normalizeFilters(source, requirements?.filters as Map)
        Integer pageSize = clampPageSize(requirements?.pageSize, source.defaultPageSize as Integer, source.maxPageSize as Integer)
        String afterCursor = normalize(requirements?.afterCursor)
        Boolean reverse = normalizeBool(requirements?.reverse, false)
        Map<String, Object> connectionPageSizes = resolveConnectionPageSizes(fieldsByPath, selectedFieldPaths, requirements?.connectionPageSizes as Map)
        String sortKey = resolveSortKey(source, filters)

        Map<String, Map> selectionTree = buildSelectionTree(fieldsByPath, selectedFieldPaths)
        Map<String, Object> variables = [
            first  : pageSize,
            after  : afterCursor,
            query  : buildSearchQuery(source, filters),
            reverse: reverse,
        ]
        connectionPageSizes.each { String key, Object value -> variables[key] = value }

        String operationName = operationNameFor(source.sourceDefinitionId as String)
        String queryDocument = renderQueryDocument(source, selectionTree, operationName, connectionPageSizes.keySet() as Set<String>, sortKey)

        return [
            sourceDefinitionId: source.sourceDefinitionId,
            operationName     : operationName,
            queryDocument     : queryDocument,
            variables         : variables,
            sortKey           : sortKey,
            selectedFieldPaths: selectedFieldPaths,
            filters           : filters,
            outputShape       : [
                rootPath      : "data.${source.queryRoot}",
                edgePath      : "data.${source.queryRoot}.edges",
                nodePath      : "data.${source.queryRoot}.edges.node",
                cursorPath    : "data.${source.queryRoot}.edges.cursor",
                pageInfoPath  : "data.${source.queryRoot}.pageInfo",
                paginationType: source.paginationStrategy,
            ],
        ]
    }

    /**
     * The opening every builder shares: resolve the catalog source for the requested id and API
     * version, then the field selection (required fields first, then the requested ones or the
     * source's defaults), rejecting any path the source does not define. Bulk documents fall back to
     * defaultBulkSelectedFieldPaths when the source declares one.
     *
     * @return [source, fieldsByPath, selectedFieldPaths]
     */
    private static Map<String, Object> resolveSourceSelection(Map<String, Object> requirements, boolean bulkDefaults) {
        String sourceDefinitionId = ShopifySourceCatalog.normalizeSourceDefinitionId(requirements?.sourceDefinitionId) ?: DEFAULT_SOURCE_DEFINITION_ID
        String apiVersion = ShopifySourceCatalog.normalizeApiVersion(requirements?.apiVersion)
        Map<String, Object> source = ShopifySourceCatalog.requireSource(sourceDefinitionId, apiVersion)
        Map<String, Map<String, Object>> fieldsByPath = ShopifySourceCatalog.fieldsByPath(source)

        List defaultFieldPaths = (bulkDefaults ?
                (source.defaultBulkSelectedFieldPaths ?: source.defaultSelectedFieldPaths) :
                source.defaultSelectedFieldPaths) as List
        List<String> selectedFieldPaths = resolveFieldPaths(source, requirements?.selectedFieldPaths as Collection, defaultFieldPaths)
        List<String> invalidFields = selectedFieldPaths.findAll { String fieldPath -> !fieldsByPath.containsKey(fieldPath) }
        if (invalidFields) {
            throw new IllegalArgumentException("Unsupported Shopify field path(s) for ${source.sourceDefinitionId}: ${invalidFields.join(', ')}.")
        }
        return [source: source, fieldsByPath: fieldsByPath, selectedFieldPaths: selectedFieldPaths]
    }

    private static List<String> resolveFieldPaths(Map<String, Object> source, Collection requestedFieldPaths, List defaultFieldPaths) {
        List<String> requested = ShopifySourceCatalog.normalizeFieldPaths(requestedFieldPaths)
        if (!requested) requested = new ArrayList(defaultFieldPaths ?: [])

        List<String> required = ((List<Map<String, Object>>) (source.fields ?: []))
            .findAll { Map<String, Object> field -> field.required == true }
            .collect { Map<String, Object> field -> field.fieldPath.toString() }

        return (required + requested).findAll { it }.unique()
    }

    /**
     * Build a Shopify Bulk Operations query document from the same source catalog the cursor
     * builder uses. bulkOperationRunQuery rejects variable definitions, so the search query is
     * embedded literally (escaped) and no pagination, cursor, or pageInfo artifacts are emitted —
     * Shopify streams the complete result set to JSONL.
     */
    static Map<String, Object> buildBulkQuery(Map<String, Object> requirements) {
        Map<String, Object> resolved = resolveSourceSelection(requirements, true)
        Map<String, Object> source = (Map<String, Object>) resolved.source
        Map<String, Map<String, Object>> fieldsByPath = (Map<String, Map<String, Object>>) resolved.fieldsByPath
        List<String> selectedFieldPaths = (List<String>) resolved.selectedFieldPaths
        // Bulk JSONL returns nested-connection children as separate __parentId lines that the order
        // record parser would misread as orders, so connection-bearing fields are rejected here.
        //
        // DAR-BE-050: an ITEM-grain source inverts that - the child lines ARE its records - so a
        // source may opt out explicitly. The flag lives on the SOURCE and never on the field,
        // because the same lineItems.* field definitions are shared with the cursor path and with
        // the orders source, which must keep rejecting them. Relaxing this per-FIELD would quietly
        // let a connection into the ORDERS bulk query, which is the exact misreading the comment
        // above warns about.
        boolean allowsBulkConnections = source.allowsBulkConnections == true
        List<String> connectionFields = allowsBulkConnections ? [] :
                selectedFieldPaths.findAll { String fieldPath -> normalize(fieldsByPath[fieldPath]?.connectionRoot) }
        if (connectionFields) {
            throw new IllegalArgumentException("Shopify bulk extraction does not support connection field(s): ${connectionFields.join(', ')}.")
        }

        Map<String, Object> filters = normalizeFilters(source, requirements?.filters as Map)
        String searchQuery = buildSearchQuery(source, filters)
        String sortKey = resolveSortKey(source, filters)
        Map<String, Map> selectionTree = buildSelectionTree(fieldsByPath, selectedFieldPaths)
        String operationName = normalize(requirements?.operationName) ?: "${operationNameFor(source.sourceDefinitionId as String)}BulkExtract"
        String queryDocument = renderBulkQueryDocument(source, selectionTree, operationName, searchQuery, sortKey)

        return [
            sourceDefinitionId: source.sourceDefinitionId,
            operationName     : operationName,
            queryDocument     : queryDocument,
            searchQuery       : searchQuery,
            sortKey           : sortKey,
            selectedFieldPaths: selectedFieldPaths,
            filters           : filters,
        ]
    }

    private static Map<String, Object> normalizeFilters(Map<String, Object> source, Map rawFilters) {
        Map<String, Map<String, Object>> supportedFilters = (Map<String, Map<String, Object>>) (source.supportedFilters ?: [:])
        Map<String, Object> filters = [:]
        (rawFilters ?: [:]).each { Object key, Object value ->
            String filterKey = normalize(key)
            String filterValue = normalize(value)
            if (!filterKey || !filterValue) return
            if (!supportedFilters.containsKey(filterKey)) {
                throw new IllegalArgumentException("Unsupported Shopify filter '${filterKey}' for ${source.sourceDefinitionId}.")
            }
            Map<String, Object> filterDefinition = supportedFilters[filterKey]
            filterValue = normalizeFilterValue(filterKey, filterValue, filterDefinition)
            if (filterValue.contains('"') || filterValue.contains("\n") || filterValue.contains("\r")) {
                throw new IllegalArgumentException("Shopify filter '${filterKey}' contains unsupported characters.")
            }
            filters[filterKey] = filterValue
        }
        return filters
    }

    private static String normalizeFilterValue(String filterKey, String filterValue, Map<String, Object> filterDefinition) {
        if (filterDefinition?.type == "datetime") return normalizeDateTimeFilterValue(filterKey, filterValue)
        // One search token (open, closed, open,closed): a space, parenthesis or quote would join more terms into the search.
        if (filterDefinition?.type == "keyword" && filterValue =~ /[\s()'"]/) {
            throw new IllegalArgumentException("Shopify filter '${filterKey}' takes one value (no spaces, parentheses or quotes).")
        }
        if (filterDefinition?.type == "idList") {
            List<String> ids = filterValue.split(",").collect { it.trim() }.findAll { it }
            // Digits only: the ids are joined into Shopify's search syntax, so anything else could change the search.
            if (!ids || ids.any { !(it ==~ /\d+/) }) {
                throw new IllegalArgumentException("Shopify filter '${filterKey}' takes legacy order ids (digits) only.")
            }
            return ids.join(",")
        }
        return filterValue
    }

    private static String buildSearchQuery(Map<String, Object> source, Map<String, Object> filters) {
        Map<String, Map<String, Object>> supportedFilters = (Map<String, Map<String, Object>>) (source.supportedFilters ?: [:])
        List<String> terms = []
        filters.each { String filterKey, Object value ->
            Map<String, Object> filterDefinition = supportedFilters[filterKey]
            if (filterDefinition?.type == "idList") {
                terms.add("(" + value.toString().split(",").collect { "${filterDefinition.queryName}:${it}" }.join(" OR ") + ")")
                return
            }
            terms.add("${filterDefinition.queryName}:${filterDefinition.comparator}${renderSearchValue(filterDefinition, value)}")
        }
        return terms.join(" ")
    }

    private static String normalizeDateTimeFilterValue(String filterKey, String rawValue) {
        if (rawValue.contains("'") || rawValue.contains('"') || rawValue.contains("\n") || rawValue.contains("\r")) {
            throw new IllegalArgumentException("Shopify filter '${filterKey}' contains unsupported characters.")
        }

        List<Closure<Instant>> parsers = [
            { String text -> Instant.parse(text) },
            { String text -> OffsetDateTime.parse(text).toInstant() },
            { String text -> ZonedDateTime.parse(text).toInstant() },
            { String text -> LocalDateTime.parse(text).toInstant(ZoneOffset.UTC) },
        ]
        for (Closure<Instant> parser : parsers) {
            try {
                return parser(rawValue).toString()
            } catch (Exception ignored) {
            }
        }
        throw new IllegalArgumentException("Shopify filter '${filterKey}' must be an ISO-8601 date-time.")
    }

    private static String renderSearchValue(Map<String, Object> filterDefinition, Object rawValue) {
        String value = rawValue?.toString() ?: ""
        if (filterDefinition?.type == "datetime") return "'${value.replace("'", "\\'")}'"
        return value
    }

    private static String resolveSortKey(Map<String, Object> source, Map<String, Object> filters) {
        Map<String, Map<String, Object>> supportedFilters = (Map<String, Map<String, Object>>) (source.supportedFilters ?: [:])
        for (String filterKey : filters.keySet()) {
            String filterSortKey = normalize(supportedFilters[filterKey]?.sortKey)?.toUpperCase()
            if (filterSortKey) return filterSortKey
        }
        return normalize(source.defaultSortKey)?.toUpperCase() ?: "UPDATED_AT"
    }

    private static Integer clampPageSize(Object rawPageSize, Integer defaultPageSize, Integer maxPageSize) {
        Integer pageSize = normalizeInt(rawPageSize, defaultPageSize ?: 100)
        return Math.max(1, Math.min(maxPageSize ?: 250, pageSize))
    }

    private static Map<String, Object> resolveConnectionPageSizes(Map<String, Map<String, Object>> fieldsByPath,
            List<String> selectedFieldPaths, Map rawConnectionPageSizes) {
        Map<String, Object> pageSizes = [:]
        selectedFieldPaths.each { String fieldPath ->
            Map<String, Object> field = fieldsByPath[fieldPath]
            String connectionRoot = normalize(field?.connectionRoot)
            if (!connectionRoot) return

            String variableName = "${connectionRoot}First"
            Integer defaultPageSize = (field.connectionDefaultPageSize ?: 50) as Integer
            Integer maxPageSize = (field.connectionMaxPageSize ?: 100) as Integer
            pageSizes[variableName] = clampPageSize(rawConnectionPageSizes?.get(variableName) ?: rawConnectionPageSizes?.get(connectionRoot), defaultPageSize, maxPageSize)
        }
        return pageSizes
    }

    private static Map<String, Map> buildSelectionTree(Map<String, Map<String, Object>> fieldsByPath, List<String> selectedFieldPaths) {
        Map<String, Map> tree = [:]
        selectedFieldPaths.each { String fieldPath ->
            String selectionPath = fieldsByPath[fieldPath]?.selectionPath
            if (!selectionPath) return
            addSelectionPath(tree, selectionPath.tokenize("."))
        }
        return tree
    }

    private static void addSelectionPath(Map<String, Map> tree, List<String> segments) {
        Map<String, Map> currentTree = tree
        segments.each { String segment ->
            currentTree = (Map<String, Map>) currentTree.computeIfAbsent(segment) { [:] }
        }
    }

    /**
     * A by-id fetch of the SAME node selection {@link #buildQuery} renders for a search.
     *
     * <p>DAR-BE-037. The returns pair stopped discovering orders through {@code orders(query:)} —
     * live-probed at 33.4% coverage of the OMS population, because {@code orders(query:)} offers no
     * filter keyed on when a return was CREATED and an order's {@code updated_at} is not reliably
     * bumped when one is. Discovery moved to return-dated events, which yield order IDS, and those
     * are resolved here.</p>
     *
     * <p>Rendered from the same catalog and the same selection tree as the search document on
     * purpose: two hand-kept selections would drift, and the record shape downstream
     * ({@code toRecords}) has to be identical whichever way the order arrived. There is no
     * {@code $query}, {@code $first}, {@code $after} or sort key — a by-id fetch has no search,
     * no page and no order.</p>
     */
    static Map<String, Object> buildNodesQuery(Map<String, Object> requirements) {
        Map<String, Object> resolved = resolveSourceSelection(requirements, false)
        Map<String, Object> source = (Map<String, Object>) resolved.source
        Map<String, Map<String, Object>> fieldsByPath = (Map<String, Map<String, Object>>) resolved.fieldsByPath
        List<String> selectedFieldPaths = (List<String>) resolved.selectedFieldPaths
        String nodeType = normalize(source.nodeType)
        if (!nodeType) {
            throw new IllegalArgumentException("Source ${source.sourceDefinitionId} declares no nodeType; nodes(ids:) needs a concrete type to fragment on.")
        }

        Map<String, Object> connectionPageSizes = resolveConnectionPageSizes(fieldsByPath, selectedFieldPaths, requirements?.connectionPageSizes as Map)
        Map<String, Map> selectionTree = buildSelectionTree(fieldsByPath, selectedFieldPaths)
        // viaEventSubject (DAR-BE-447 (8)): ids name events, and each event's subject is read with the same selection.
        // Shopify answers nodes(ids: [order]) with null past its 60-day read limit, but not the subject of the order's event.
        boolean viaEventSubject = requirements?.viaEventSubject == true
        String operationName = "${operationNameFor(source.sourceDefinitionId as String)}${viaEventSubject ? 'ByEventSubjects' : 'ByIds'}"
        String queryDocument = renderNodesQueryDocument(source, nodeType, selectionTree, operationName,
                connectionPageSizes.keySet() as Set<String>, viaEventSubject)

        Map<String, Object> variables = [:]
        connectionPageSizes.each { String key, Object value -> variables[key] = value }
        return [
            sourceDefinitionId : source.sourceDefinitionId,
            operationName      : operationName,
            queryDocument      : queryDocument,
            variables          : variables,
            connectionPageSizes: connectionPageSizes,
            nodeType           : nodeType,
        ] as Map<String, Object>
    }

    private static String renderNodesQueryDocument(Map<String, Object> source, String nodeType,
            Map<String, Map> selectionTree, String operationName, Set<String> connectionPageSizeVariables,
            boolean viaEventSubject = false) {
        List<String> variableDefinitions = ["\$ids: [ID!]!"]
        connectionPageSizeVariables.sort().each { String variableName ->
            variableDefinitions.add("\$${variableName}: Int!")
        }
        String nodeSelections = renderSelectionTree(selectionTree, 4, connectionPageSizeVariables)
        String typed = """    ... on ${nodeType} {
${nodeSelections}
    }"""
        if (viaEventSubject) typed = "    ... on BasicEvent { subject {\n${typed}\n    } }"
        return """query ${operationName}(${variableDefinitions.join(', ')}) {
  nodes(ids: \$ids) {
${typed}
  }
}"""
    }

    private static String renderQueryDocument(Map<String, Object> source, Map<String, Map> selectionTree, String operationName,
            Set<String> connectionPageSizeVariables, String sortKey) {
        List<String> variableDefinitions = [
            "\$first: Int!",
            "\$after: String",
            "\$query: String",
            "\$reverse: Boolean!",
        ]
        connectionPageSizeVariables.sort().each { String variableName ->
            variableDefinitions.add("\$${variableName}: Int!")
        }

        String rootArgs = "first: \$first, after: \$after, query: \$query, sortKey: ${sortKey}, reverse: \$reverse"
        String nodeSelections = renderSelectionTree(selectionTree, 5, connectionPageSizeVariables)
        return """query ${operationName}(${variableDefinitions.join(', ')}) {
  ${source.queryRoot}(${rootArgs}) {
    edges {
      cursor
      node {
${nodeSelections}
      }
    }
    pageInfo {
      hasNextPage
      endCursor
    }
  }
}"""
    }

    private static String renderBulkQueryDocument(Map<String, Object> source, Map<String, Map> selectionTree, String operationName,
            String searchQuery, String sortKey) {
        String nodeSelections = renderSelectionTree(selectionTree, 4, Collections.<String>emptySet())
        String escapedSearchQuery = ShopifyBulkOperationClient.escapeGraphqlString(searchQuery ?: "")
        return """query ${operationName} {
  ${source.queryRoot}(query: "${escapedSearchQuery}", sortKey: ${sortKey}) {
    edges {
      node {
${nodeSelections}
      }
    }
  }
}"""
    }

    private static String renderSelectionTree(Map<String, Map> tree, int indentLevel, Set<String> connectionPageSizeVariables) {
        String indent = "  " * indentLevel
        return tree.keySet().sort().collect { String fieldName ->
            Map<String, Map> childTree = tree[fieldName]
            String renderedFieldName = renderFieldName(fieldName, connectionPageSizeVariables)
            if (!childTree) return "${indent}${renderedFieldName}"
            return "${indent}${renderedFieldName} {\n${renderSelectionTree(childTree, indentLevel + 1, connectionPageSizeVariables)}\n${indent}}"
        }.join("\n")
    }

    private static String renderFieldName(String fieldName, Set<String> connectionPageSizeVariables) {
        String variableName = "${fieldName}First"
        return connectionPageSizeVariables.contains(variableName) ? "${fieldName}(first: \$${variableName})" : fieldName
    }

    private static String operationNameFor(String sourceDefinitionId) {
        return sourceDefinitionId.toLowerCase().split("_").collect { String part -> part.capitalize() }.join("")
    }
}
