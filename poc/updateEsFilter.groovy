import groovy.json.JsonOutput

// ---------------------------------------------------------------------------
// Inputs
// Note: this only updates the ES JQL query as POC.
// ---------------------------------------------------------------------------
final filterId = '14524'
final esJql        = 'issueFunction in linkedIssuesOf("project = SHR")'
final filterName   = 'testUpdate'
final groupNames   = ['Amir Test']
final projectKeys  = ['MLIM']
final shareWithAll = true // If true, this will override groups and projects
final syncFilter   = false

final SITE      = baseUrl
final EMAIL     = MLIM_EMAIL     // Save in Script Variables
final API_TOKEN = MLIM_API_TOKEN

// ---------------------------------------------------------------------------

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
    .basicAuth(EMAIL, API_TOKEN)
    .header('Content-Type', 'application/json')
    .header('Accept', 'application/json')
    .header('X-Atlassian-Token', 'no-check')
    .body([
        extension      : esExtensionContext,
        extensionData  : [type: PAGE_TYPE, jira: [isNewNavigation: true]],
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
    
    return invokeExtensionResponse.body['data']['invokeExtension']['response']['body']?['payload']?['body']
}

// accountId of the API token user (cloudId and activationId already come from the setup above)
final String accountId = get("${SITE}/rest/api/3/myself")
    .basicAuth(EMAIL, API_TOKEN)
    .asObject(Map).body['accountId']

def currentFilter = get("${SITE}/rest/api/3/filter/${filterId}")
    .basicAuth(EMAIL, API_TOKEN)
    .queryString('overrideSharePermissions', true)
    .asObject(Map).body
def currentFilterOwnerAccountId = currentFilter['owner']['accountId']

if (currentFilterOwnerAccountId != accountId) {
    put("${SITE}/rest/api/3/filter/${filterId}/owner")
        .header('Content-Type', 'application/json')
        .body([accountId: accountId])
        .asObject(Map)
}

try {
    def oldFilter
    if (currentFilter['owner']['accountId'] == accountId) {
        // Get filters CREATED BY YOU. No pagination.
        def ownEsFilters = invokeExtension("/sr-dispatcher/jira/token/enhanced-search-filters", "GET") as List
        def currentEsFilter = ownEsFilters.find { it['id']?.toString() == filterId }
        assert currentEsFilter : "Enhanced Search filter ${filterId} not found in your own filters"
        currentEsFilter['name'] = currentFilter['name']

        oldFilter = [
            filter    : [
                jql : currentEsFilter['jqlQuery'],
                name: currentEsFilter['name'],
            ],
            properties: [
                query                     : currentEsFilter['jqlQuery'],
                syncDate                  : currentEsFilter['syncDate'],
                handlersOver25Seconds     : currentEsFilter['handlersOver25Seconds'],
                lastSyncSearchDuration    : currentEsFilter['lastSyncSearchDuration'],
                rhsValuesExceeded         : currentEsFilter['rhsValuesExceeded'],
                syncFilter                : currentEsFilter['syncFilter'],
                totalIssuesFetchedLastSync: currentEsFilter['totalIssuesFetchedLastSync']
            ]
        ]
    } else {
        // Get filters SHARED WITH YOU. Paginated: the response is
        //   [filters: [...], page: [startAt, total, pageSize (fixed at 25, maxResults is ignored), isLast]]
        // startAt is an offset into the underlying Jira filters. Each page drops non-ES filters and
        // re-sorts what is left, so a page can hold fewer than pageSize filters. Always advance
        // startAt by page.pageSize, never by the number of filters returned, or pages overlap.
        def currentEsFilter = null
        def startAt = 0
        while (!currentEsFilter) {
            def sharedPage = invokeExtension("/sr-dispatcher/jira/token/shared-filters?startAt=${startAt}", "GET") as Map
            currentEsFilter = (sharedPage?['filters'] as List)?.find { it['filter']['id']?.toString() == filterId }
            if (currentEsFilter) break

            def page     = sharedPage?['page'] as Map
            def pageSize = (page?['pageSize'] ?: 0) as Integer
            def total    = (page?['total'] ?: 0) as Integer
            if (!page || page['isLast'] || pageSize <= 0) break
            startAt += pageSize
            if (startAt >= total) break
        }

        oldFilter = [
            filter    : [
                jql : currentEsFilter['properties']['jqlQuery'],
                name: currentEsFilter['filter']['name'],
            ],
            properties: [
                query                     : currentEsFilter['properties']['jqlQuery'],
                syncDate                  : currentEsFilter['properties']['syncDate'],
                handlersOver25Seconds     : currentEsFilter['properties']['handlersOver25Seconds'],
                lastSyncSearchDuration    : currentEsFilter['properties']['lastSyncSearchDuration'],
                rhsValuesExceeded         : currentEsFilter['properties']['rhsValuesExceeded'],
                syncFilter                : currentEsFilter['properties']['syncFilter'],
                totalIssuesFetchedLastSync: currentEsFilter['properties']['totalIssuesFetchedLastSync']
            ]
        ]
    }

    def projectIds = projectKeys.collate(50).collectMany { List<String> keyBatch ->
        def values = get("${SITE}/rest/api/3/project/search")
            .basicAuth(EMAIL, API_TOKEN)
            .queryString('keys', keyBatch)
            .queryString('maxResults', 50)
            .asObject(Map)
            .body['values'] as List<Map>
        values.collect { it['id'] }
    }

    def updateEsFilterBody = [
        newFilter: [
            filter    : [
                jql: "created > 3000-12-12",
                name: filterName,
                groups: groupNames,
                projects: projectIds,
                shareWithAll: false
            ],
            properties: [
                query   : esJql,
                syncDate: new Date().time,
                syncFilter: syncFilter
            ]
        ],
        oldFilter: oldFilter
    ]
    if (shareWithAll) {
        updateEsFilterBody['newFilter']['filter']['shareWithAll'] = true
    }

    invokeExtension("/sr-dispatcher/jira/token/enhanced-search-filters/${filterId}", "PUT", [:], updateEsFilterBody)
} finally {
    if (currentFilterOwnerAccountId != accountId) {
        put("${SITE}/rest/api/3/filter/${filterId}/owner")
            .header('Content-Type', 'application/json')
            .body([accountId: currentFilterOwnerAccountId])
            .asObject(Map)
    }
}