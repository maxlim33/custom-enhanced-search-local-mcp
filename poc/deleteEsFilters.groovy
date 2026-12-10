import groovy.json.JsonOutput

// ---------------------------------------------------------------------------
// To look for Enhanced Search filters,
//     (1) In UI, you can navigate System > Filters > Search for "Filter managed by".
//     (2) Programmatically, use standard Jira Rest APIs to loop through all filters and check their descriptions.
//
// ---------------------------------------------------------------------------
// Inputs
// ---------------------------------------------------------------------------
final filterIds = ['14516', '14515', '14517']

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
jiraIds.each { id -> delete("${SITE}/rest/api/3/filter/${id}").basicAuth(EMAIL, API_TOKEN).asString() }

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

esIds.each { id -> invokeExtension("/sr-dispatcher/jira/token/enhanced-search-filters/$id", "DELETE") }
