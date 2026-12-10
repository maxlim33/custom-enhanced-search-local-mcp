import groovy.json.JsonOutput

// ---------------------------------------------------------------------------
// Inputs
// UNSUPPORTED POC. Two runs: set step to 'claim', then set step to 'apply'.
// ---------------------------------------------------------------------------
final step = 'claim' // 'claim' or 'apply'. After claim, follow the log before setting this to 'apply'.
final originalOwnerAccountId = '' // From the claim log. Leave blank when the API user already owned the filter.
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

assert step in ['claim', 'apply'] : "step must be 'claim' or 'apply'. Received: ${step}"

// accountId of the API token user
final String accountId = get("${SITE}/rest/api/3/myself")
    .basicAuth(EMAIL, API_TOKEN)
    .asObject(Map).body['accountId']?.toString()
assert accountId : "Jira /myself did not include an accountId."

def currentFilter = get("${SITE}/rest/api/3/filter/${filterId}")
    .basicAuth(EMAIL, API_TOKEN)
    .queryString('overrideSharePermissions', true)
    .asObject(Map).body
def currentFilterOwnerAccountId = currentFilter['owner']?.getAt('accountId')?.toString()
assert currentFilterOwnerAccountId : "Filter ${filterId} did not include an owner accountId."

if (step == 'claim') {
    if (currentFilterOwnerAccountId == accountId) {
        logger.info("Filter ${filterId} is already owned by the API user. originalOwnerAccountId=${accountId}. The filter was not updated and the owner was not changed. Set step to 'apply'. Leave originalOwnerAccountId blank, or set it to ${accountId}.")
    } else {
        put("${SITE}/rest/api/3/filter/${filterId}/owner")
            .basicAuth(EMAIL, API_TOKEN)
            .header('Content-Type', 'application/json')
            .body([accountId: accountId])
            .asObject(Map)
        logger.info("Claimed filter ${filterId}. originalOwnerAccountId=${currentFilterOwnerAccountId}. The filter was not updated and the owner was not restored. Wait at least one filter sync interval, then set step to 'apply' and pass originalOwnerAccountId. The default interval is 5 minutes. It can be viewed or changed in ScriptRunner settings: https://docs.adaptavist.com/sr4jc/latest/get-started/settings/#filter-sync-interval-period. During the wait the original owner cannot edit the filter.")
    }
    return
}

assert currentFilterOwnerAccountId == accountId : "Filter ${filterId} is owned by ${currentFilterOwnerAccountId}. Run step 'claim', wait at least one filter sync interval, then run 'apply' with originalOwnerAccountId. The default interval is 5 minutes. It can be viewed or changed in ScriptRunner settings: https://docs.adaptavist.com/sr4jc/latest/get-started/settings/#filter-sync-interval-period."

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

// Own filters only. Do not read shared-filters; a missing id means Enhanced Search has not synced the new owner yet.
def ownEsFilters = invokeExtension("/sr-dispatcher/jira/token/enhanced-search-filters", "GET") as List
def currentEsFilter = ownEsFilters.find { it['id']?.toString() == filterId }
assert currentEsFilter : "Enhanced Search has not caught up for filter ${filterId}. It is not in the API user's own Enhanced Search filters yet. Wait at least one filter sync interval, then run apply again. The default interval is 5 minutes. It can be viewed or changed in ScriptRunner settings: https://docs.adaptavist.com/sr4jc/latest/get-started/settings/#filter-sync-interval-period."
currentEsFilter['name'] = currentFilter['name']

def oldFilter = [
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
logger.info("Updated filter ${filterId}.")

def ownerToRestore = originalOwnerAccountId?.toString()?.trim()
if (ownerToRestore && ownerToRestore != accountId) {
    put("${SITE}/rest/api/3/filter/${filterId}/owner")
        .basicAuth(EMAIL, API_TOKEN)
        .header('Content-Type', 'application/json')
        .body([accountId: ownerToRestore])
        .asObject(Map)
    logger.info("Restored filter ${filterId} to owner ${ownerToRestore}.")
} else {
    logger.info("Filter ${filterId} stays with the API user. The owner was not changed.")
}