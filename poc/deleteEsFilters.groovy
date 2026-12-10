import groovy.json.JsonOutput

// ---------------------------------------------------------------------------
// To look for Enhanced Search filters,
//     (1) In UI, you can navigate System > Filters > Search for "Filter managed by".
//     (2) Programmatically, use standard Jira Rest APIs to loop through all filters and check their descriptions.
//
// ---------------------------------------------------------------------------
// Inputs
//
// Enhanced Search deletes are two runs. Jira only lets the owner delete an
// Enhanced Search filter, and Enhanced Search copies that owner on its
// background sync. Changing the owner and deleting in one run can happen
// before that sync.
//
//   step = 'claim'   Make the API user the Jira owner of each Enhanced Search
//                    filter. This does not delete anything, and it does not
//                    give the filter back. Native Jira filters are left alone.
//                    When a filter was owned by someone else, wait at least one
//                    filter sync interval. The default is 5 minutes. Change it
//                    in ScriptRunner settings:
//                    https://docs.adaptavist.com/sr4jc/latest/get-started/settings/#filter-sync-interval-period
//   step = 'delete'  Delete a native Jira filter with the Jira API. No owner
//                    change. Delete an Enhanced Search filter through the Forge
//                    app only after it appears in the API user's own Enhanced
//                    Search filters. Do not change the owner back.
// ---------------------------------------------------------------------------
final filterIds = ['14516', '14515', '14517']
final step      = 'claim' // 'claim' or 'delete'
final DRY_RUN   = true

final SITE      = baseUrl
final EMAIL     = MLIM_EMAIL     // Save in Script Variables
final API_TOKEN = MLIM_API_TOKEN

// ---------------------------------------------------------------------------

final ES_DESCRIPTION_PREFIXES = ['Filter managed by Enhanced Search', 'Filter managed by ScriptRunner']

def lookupFilters = { Collection<String> ids ->
    Map<String, Map> found = [:]
    ids.collate(100).each { batch ->
        def request = get("${SITE}/rest/api/3/filter/search")
            .basicAuth(EMAIL, API_TOKEN)
            .header('Accept', 'application/json')
            .queryString('expand', 'description,owner')
            .queryString('overrideSharePermissions', 'true')
            .queryString('maxResults', '100')
        batch.each { request.queryString('id', it) }   // id=1&id=2&...
        def resp = request.asObject(Map)
        if (resp.status != 200) {
            throw new IllegalStateException("Filter lookup failed (HTTP ${resp.status}): ${resp.body}")
        }
        (resp.body['values'] as List<Map>).each { found[it['id'].toString()] = it }
    }
    found
}

def isEsManaged = { Map filter ->
    def description = (filter['description'] ?: '').toString().trim()
    ES_DESCRIPTION_PREFIXES.any { description.startsWith(it) }
}

final ids     = filterIds.collect { it.toString().trim() }.findAll { it }.unique()
final filters = lookupFilters(ids)

final notFound = ids.findAll { !filters[it] }
final esIds    = ids.findAll { filters[it] && isEsManaged(filters[it]) }
final jiraIds  = ids.findAll { filters[it] && !isEsManaged(filters[it]) }

def describe = { String id ->
    "${id} \"${filters[id]['name']}\" (owner: ${filters[id]['owner']?['displayName'] ?: 'unknown'})"
}

notFound.each { logger.warn("Skipping ${it}: not found, or not visible to ${EMAIL}") }
esIds.each    { logger.info("Enhanced Search filter: ${describe(it)}") }
jiraIds.each  { logger.info("Standard Jira filter:   ${describe(it)}") }

final String accountId = get("${SITE}/rest/api/3/myself")
    .basicAuth(EMAIL, API_TOKEN)
    .asObject(Map).body['accountId']

def changeOwner = { String id, String newOwnerAccountId ->
    def resp = put("${SITE}/rest/api/3/filter/${id}/owner")
        .basicAuth(EMAIL, API_TOKEN)
        .header('Content-Type', 'application/json')
        .header('Accept', 'application/json')
        .body([accountId: newOwnerAccountId])
        .asObject(Map)
    if (!(resp.status in [200, 204])) {
        throw new IllegalStateException("Owner change failed for ${id} (HTTP ${resp.status}): ${resp.body}")
    }
}

if (step == 'claim') {
    def claimedFromSomeoneElse = false
    esIds.each { id ->
        def ownerAccountId = filters[id]['owner']?['accountId']?.toString()
        if (!ownerAccountId) {
            logger.warn("Skipping ${id}: filter did not include an owner accountId")
            return
        }
        if (ownerAccountId == accountId) {
            logger.info("Already owned by the API user: ${describe(id)}")
            return
        }
        claimedFromSomeoneElse = true
        if (DRY_RUN) {
            logger.info("Would claim ${describe(id)}. Original owner ${ownerAccountId} is not restored.")
        } else {
            changeOwner(id, accountId)
            logger.info("Claimed ${describe(id)}. Original owner ${ownerAccountId} is not restored.")
        }
    }
    jiraIds.each { logger.info("Native Jira filter ${describe(it)}: no ownership change. Delete it with step = 'delete'.") }
    if (claimedFromSomeoneElse) {
        logger.info("Wait at least one filter sync interval before step = 'delete'. The default is 5 minutes: https://docs.adaptavist.com/sr4jc/latest/get-started/settings/#filter-sync-interval-period")
    }
    return
}

if (step != 'delete') {
    throw new IllegalArgumentException("step must be 'claim' or 'delete'. Received: ${step}")
}

jiraIds.each { id ->
    if (DRY_RUN) {
        logger.info("Would delete native Jira filter ${describe(id)} without changing its owner")
        return
    }
    def resp = delete("${SITE}/rest/api/3/filter/${id}").basicAuth(EMAIL, API_TOKEN).asString()
    if (!(resp.status in [200, 204])) {
        logger.warn("Jira delete failed for ${id} (HTTP ${resp.status}): ${resp.body}")
        return
    }
    logger.info("Deleted native Jira filter ${describe(id)}")
}

if (!esIds) return

final APP_ID                          = "1dd33d5a-4685-4816-9851-1b36b2fb3dbd" // ScriptRunner for Jira Cloud
final PAGE_TYPE                       = "jira:globalPage"
final INVOKE_EXTENSION_PQ_HASH        = "17357ad13472c97d7073c2a1eb4b600d98011b17893ba0a316e9e5de283bfc82"
final INVOKE_EXTENSION_OPERATION_NAME = "useInvokeExtensionRelayMutation"
final CLIENT_KEY_PATH                 = "/sr-dispatcher/jira/frontend-context/jql-search"

final CLOUD_ID = get("${baseUrl}/_edge/tenant_info").asObject(Map).body['cloudId']
final JIRA_CONTEXTS_QUERY = [
    operationName: "retrieveJiraContexts",
    query        : '''query retrieveJiraContexts($cloudIds:[ID!], $contextIds:[ID!]!, $type:String!) {
      tenantContexts(cloudIds:$cloudIds) {
        activationIdByProduct(product:"jira") { active }
      }
      extensionContexts(contextIds:$contextIds) {
        extensionsByType(type:$type) { id key appId type environmentId environmentKey environmentType installationId
          remoteInstallationRegion appVersion scopes properties
          userAccess { hasAccess enabled }
          egress { addresses type category inScopeEUD }
        }
      }
    }''',
    variables    : [
        cloudIds  : [CLOUD_ID],
        contextIds: ["ari:cloud:jira::site/${CLOUD_ID}".toString()],
        type      : PAGE_TYPE
    ]
]

final contextsResponse = post("${baseUrl}/gateway/api/graphql")
    .basicAuth(EMAIL, API_TOKEN)
    .header("Content-Type", "application/json")
    .body(JIRA_CONTEXTS_QUERY)
    .asObject(Map).body
final tenantContexts     = contextsResponse['data']?['tenantContexts'] as List
final extensionContexts  = contextsResponse['data']?['extensionContexts'] as List
final esExtensionContext = extensionContexts[0]?['extensionsByType']?.find { it['appId'] == APP_ID && it['type'] == PAGE_TYPE }

final String WORKSPACE_ID        = tenantContexts[0]?['activationIdByProduct']['active']
final String ENV_ID              = esExtensionContext['environmentId']
final String ENV_TYPE            = esExtensionContext['environmentType']
final String EXTENSION_ID        = esExtensionContext['id']
final String MODULE_KEY          = esExtensionContext['key']
final String APP_VERSION         = esExtensionContext['appVersion']
final String INSTALLATION_ID     = esExtensionContext['installationId']
final String INSTALLATION_REGION = esExtensionContext['remoteInstallationRegion']

final TOKEN = post("${SITE}/rest/internal/2/forge/context/token")
    .basicAuth(MLIM_EMAIL, MLIM_API_TOKEN)
    .header('Content-Type', 'application/json')
    .header('Accept', 'application/json')
    .header('X-Atlassian-Token', 'no-check')
    .body([
        extension        : esExtensionContext,
        extensionData  : [
            "type": PAGE_TYPE,
            "jira": ["isNewNavigation": true]
        ],
        useWorkspaceAri: true
    ])
    .asObject(Map).body['token'] as String

def CLIENT_KEY = ''
def invokeExtension
invokeExtension = { String path, String method, Map additionalHeaders = [:], Map body = [:] ->
    if (!CLIENT_KEY && path != CLIENT_KEY_PATH) CLIENT_KEY = invokeExtension(CLIENT_KEY_PATH, "GET")?['clientKey']

    def query = [
        operationName: INVOKE_EXTENSION_OPERATION_NAME,
        variables    : [
            input: [
                contextIds : ["ari:cloud:jira:${CLOUD_ID}:workspace/${WORKSPACE_ID}".toString()],
                extensionId: EXTENSION_ID,
                payload    : [
                    call        : [
                        path      : path,
                        method    : method,
                        headers   : [
                            *:additionalHeaders,
                            Accept: "application/json",
                        ],
                        invokeType: "ui-remote-fetch"
                    ],
                    context     : [
                        cloudId        : CLOUD_ID,
                        localId        : EXTENSION_ID,
                        environmentId  : ENV_ID,
                        environmentType: ENV_TYPE,
                        moduleKey      : MODULE_KEY,
                        siteUrl        : SITE,
                        appVersion     : APP_VERSION,
                        extension      : [
                            type: PAGE_TYPE,
                            jira: [isNewNavigation: true]
                        ]
                    ],
                    contextToken: TOKEN
                ],
                entryPoint : "resolver"
            ]
        ]
    ]
    
    if (CLIENT_KEY) query['variables']['input']['payload']['call']['headers']['clientKey'] = CLIENT_KEY
    if (body) query['variables']['input']['payload']['call']['body'] = body

    def invokeExtensionResponse = post("${SITE}/gateway/api/graphql/pq/${INVOKE_EXTENSION_PQ_HASH}")
        .queryString("operation", INVOKE_EXTENSION_OPERATION_NAME)
        .basicAuth(EMAIL, API_TOKEN)
        .header("Content-Type", "application/json")
        .header("Accept", "application/json")
        .body(JsonOutput.toJson(query))
        .asObject(Map)
    
    return invokeExtensionResponse.body['data']['invokeExtension']['response']?['body']?['payload']?['body']
}

def ownEsFilters = invokeExtension("/sr-dispatcher/jira/token/enhanced-search-filters", "GET") as List
def ownIds = (ownEsFilters ?: []).collect { it['id']?.toString() } as Set

esIds.each { id ->
    def ownerAccountId = filters[id]['owner']?['accountId']?.toString()
    if (ownerAccountId != accountId) {
        logger.warn("Skipping ${id}: owned by ${ownerAccountId}. Run step = 'claim', wait one filter sync interval, then run step = 'delete'. Do not change the owner back.")
        return
    }
    if (!(id in ownIds)) {
        logger.warn("Skipping ${id}: Enhanced Search has not caught up. It is not in the API user's own Enhanced Search filters yet. Wait one filter sync interval, then run step = 'delete' again. The default is 5 minutes. Do not change the owner back.")
        return
    }
    if (DRY_RUN) {
        logger.info("Would delete Enhanced Search filter ${describe(id)} without changing the owner back")
        return
    }
    invokeExtension("/sr-dispatcher/jira/token/enhanced-search-filters/$id", "DELETE")
    logger.info("Deleted Enhanced Search filter ${describe(id)}")
}
