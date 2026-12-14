import groovy.json.JsonOutput

/*
 * Bulk-update Enhanced Search filters from the ScriptRunner for Jira Cloud Script Console.
 *
 * UNSUPPORTED: this script drives the same calls the Enhanced Search page makes in the browser,
 * including internal Atlassian and ScriptRunner APIs. These can change without notice, so the
 * script may stop working at any time. Test it on one filter before every bulk run.
 *
 * Two runs. Jira only lets the owner edit a filter, and Enhanced Search copies that owner on
 * its background sync. Changing the owner and editing the filter in one run can happen before
 * that sync, so the filter may briefly keep its old query and settings such as sync can be reset.
 *
 *   step = 'claim'   Make the API user the Jira owner. This does not edit the filter and does
 *                    not give it back. When a filter was owned by someone else, wait at least
 *                    one filter sync interval. The default is 5 minutes. Change it in
 *                    ScriptRunner settings:
 *                    https://docs.adaptavist.com/sr4jc/latest/get-started/settings/#filter-sync-interval-period
 *                    During that wait the original owner cannot edit the filter.
 *   step = 'apply'   Update an Enhanced Search filter, or add an existing native Jira filter to
 *                    Enhanced Search. oldFilter.jql and oldFilter.name come from the Jira filter.
 *                    Enhanced Search properties come from the API user's own list, then from
 *                    filters shared with that user. A native filter is in neither list, so those
 *                    properties are empty defaults and the update still adds it to Enhanced Search.
 *                    Copy originalOwnerAccountId from the claim summary. After a successful update,
 *                    the script gives the filter back to that owner.
 *
 * Before you run it:
 *   1. Check your JQL queries are valid. This script doesn't validate them.
 *   2. Save the API user's email and token in Script Variables. Every ScriptRunner admin can
 *      read Script Variables, so revoke the token when you're done.
 *   3. Run once with DRY_RUN = true and check the log. Then set DRY_RUN = false.
 *   4. The Script Console stops a script after a few minutes. The script stops starting new
 *      filters after TIME_BUDGET_MS and lists the ones it skipped. Run those in a second batch.
 */

// ---------------------------------------------------------------------------
// Inputs
// ---------------------------------------------------------------------------
final DRY_RUN = true // true: only logs what this step would do. Set to false to change filters.
final step = 'claim' // 'claim' or 'apply'. After a real claim, follow the log before setting this to 'apply'.

// One entry per filter to update.
// shareWithAll: true shares the filter with all logged-in users, and ignores the listed groups and projects.
// syncFilter: true keeps the Jira filter's results in sync with the ES query. Omitted means true.
// originalOwnerAccountId: copy this from the claim summary on apply. Leave it blank when the API user already owned the filter.
final filtersToUpdate = [
    [
        filterId               : '14524',
        name                   : 'testUpdate',
        esJql                  : 'issueFunction in linkedIssuesOf("project = SHR")',
        groups                 : ['Amir Test'],
        projectKeys            : ['MLIM'],
        shareWithAll           : true,
        syncFilter             : false,
        originalOwnerAccountId : '',
    ],
]

final SITE      = baseUrl
final EMAIL     = MLIM_EMAIL     // Save in Script Variables
final API_TOKEN = MLIM_API_TOKEN

// Rate limiting and run time
final MAX_RETRIES              = 4
final BASE_BACKOFF_MS          = 2_000L
final MAX_BACKOFF_MS           = 30_000L
final PAUSE_BETWEEN_FILTERS_MS = 1_000L
final TIME_BUDGET_MS           = 180_000L

final SYNC_INTERVAL_HELP = "The default filter sync interval is 5 minutes. It can be viewed or changed in ScriptRunner settings: https://docs.adaptavist.com/sr4jc/latest/get-started/settings/#filter-sync-interval-period"

// ---------------------------------------------------------------------------

assert step in ['claim', 'apply'] : "step must be 'claim' or 'apply'. Received: ${step}"
assert filtersToUpdate : "No filters were provided to update."

final APP_ID                          = "1dd33d5a-4685-4816-9851-1b36b2fb3dbd" // ScriptRunner for Jira Cloud
final PAGE_TYPE                       = "jira:globalPage"
final INVOKE_EXTENSION_PQ_HASH        = "17357ad13472c97d7073c2a1eb4b600d98011b17893ba0a316e9e5de283bfc82"
final INVOKE_EXTENSION_OPERATION_NAME = "useInvokeExtensionRelayMutation"
final CLIENT_KEY_PATH                 = "/sr-dispatcher/jira/frontend-context/jql-search"
final ES_FILTERS_PATH                 = "/sr-dispatcher/jira/token/enhanced-search-filters"

final startedAt = System.currentTimeMillis()

// ---------------------------------------------------------------------------
// HTTP helpers: fail loudly, back off on rate limits
// ---------------------------------------------------------------------------

def errorStatus = { Object body ->
    if (!(body instanceof Map) || !body['errors']) return null
    def errors = body['errors']
    def first = errors instanceof List ? errors[0] : null
    def code = first instanceof Map ? first['extensions']?['statusCode'] : null
    (code ?: 400) as Integer
}

def fromHttp = { resp ->
    [status: resp.status, body: resp.body, retryAfter: resp.headers?.getFirst('Retry-After')]
}

def withRetry = { String label, Set<Integer> retryOn, Closure<Map> call ->
    for (int attempt = 0; ; attempt++) {
        Map result = call()
        Integer status = result.status as Integer
        if (status < 300) status = errorStatus(result.body) ?: status
        if (status < 300) return result.body

        boolean retryable = status in retryOn || (500 in retryOn && status >= 500)
        if (!retryable || attempt >= MAX_RETRIES) {
            throw new RuntimeException("${label} failed (HTTP ${status}): ${result.body}")
        }
        String retryAfter = result.retryAfter
        long waitMs = retryAfter?.isNumber() ? (retryAfter as long) * 1000L
                                             : Math.min(MAX_BACKOFF_MS, BASE_BACKOFF_MS * (1L << attempt))
        waitMs += new Random().nextInt(500)
        logger.warn("${label}: HTTP ${status}, retrying in ${waitMs} ms (attempt ${attempt + 1} of ${MAX_RETRIES})")
        Thread.sleep(waitMs)
    }
}

final RETRY_READ  = [429, 500] as Set<Integer> // 500 here means any 5xx
final RETRY_WRITE = [429] as Set<Integer>

def accountId = withRetry("Get API user", RETRY_READ) {
    fromHttp(get("${SITE}/rest/api/3/myself")
        .basicAuth(EMAIL, API_TOKEN)
        .asObject(Map))
}['accountId']?.toString()
assert accountId : "Jira /myself did not include an accountId."

def lookUpProjectIds = { List<String> projectKeys ->
    def keys = (projectKeys ?: []).collect { it?.toString()?.trim() }.findAll { it }
    if (!keys) return []
    def ids = []
    def found = [] as Set
    keys.collate(50).each { List<String> keyBatch ->
        def startAt = 0
        while (true) {
            def page = withRetry("Look up projects ${keyBatch}", RETRY_READ) {
                fromHttp(get("${SITE}/rest/api/3/project/search")
                    .basicAuth(EMAIL, API_TOKEN)
                    .queryString('keys', keyBatch)
                    .queryString('startAt', startAt)
                    .queryString('maxResults', 50)
                    .asObject(Map))
            }
            def values = (page['values'] as List<Map>) ?: []
            values.each {
                if (it['id'] != null) ids << it['id'].toString()
                if (it['key']) found << it['key'].toString()
            }
            if (!values || page['isLast'] != false) break
            startAt += values.size()
        }
    }
    def missing = keys.findAll { !(it in found) }
    if (missing) {
        throw new RuntimeException("Could not resolve Jira project keys: ${missing.join(', ')}")
    }
    ids
}

def setFilterOwner = { String filterId, String ownerAccountId ->
    withRetry("Set owner of filter ${filterId}", RETRY_WRITE) {
        fromHttp(put("${SITE}/rest/api/3/filter/${filterId}/owner")
            .basicAuth(EMAIL, API_TOKEN)
            .header('Content-Type', 'application/json')
            .body([accountId: ownerAccountId])
            .asObject(Map))
    }
}

def getJiraFilter = { String filterId ->
    withRetry("Get filter ${filterId}", RETRY_READ) {
        fromHttp(get("${SITE}/rest/api/3/filter/${filterId}")
            .basicAuth(EMAIL, API_TOKEN)
            .queryString('overrideSharePermissions', true)
            .asObject(Map))
    }
}

// ---------------------------------------------------------------------------
// Enhanced Search page context. Apply needs it. Claim only changes the Jira owner.
// ---------------------------------------------------------------------------

def invokeExtension = null
def ownEsFilters = []

if (step == 'apply') {
    final tenantInfo = withRetry("Get cloud ID", RETRY_READ) {
        fromHttp(get("${SITE}/_edge/tenant_info").asObject(Map))
    }
    final CLOUD_ID = tenantInfo['cloudId']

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

    final contextsResponse = withRetry("Get Jira extension contexts", RETRY_READ) {
        fromHttp(post("${SITE}/gateway/api/graphql")
            .basicAuth(EMAIL, API_TOKEN)
            .header("Content-Type", "application/json")
            .body(JIRA_CONTEXTS_QUERY)
            .asObject(Map))
    }
    final tenantContexts     = contextsResponse['data']?['tenantContexts'] as List
    final extensionContexts  = contextsResponse['data']?['extensionContexts'] as List
    final esExtensionContext = extensionContexts?[0]?['extensionsByType']?.find { it['appId'] == APP_ID && it['type'] == PAGE_TYPE }
    if (!esExtensionContext) {
        throw new RuntimeException("ScriptRunner for Jira Cloud isn't installed on ${SITE}, or ${EMAIL} can't access it")
    }

    final String WORKSPACE_ID        = tenantContexts[0]?['activationIdByProduct']['active']
    final String ENV_ID              = esExtensionContext['environmentId']
    final String ENV_TYPE            = esExtensionContext['environmentType']
    final String EXTENSION_ID        = esExtensionContext['id']
    final String MODULE_KEY          = esExtensionContext['key']
    final String APP_VERSION         = esExtensionContext['appVersion']
    final String INSTALLATION_ID     = esExtensionContext['installationId']
    final String INSTALLATION_REGION = esExtensionContext['remoteInstallationRegion']

    final tokenResponse = withRetry("Get Forge context token", RETRY_READ) {
        fromHttp(post("${SITE}/rest/internal/2/forge/context/token")
            .basicAuth(EMAIL, API_TOKEN)
            .header('Content-Type', 'application/json')
            .header('Accept', 'application/json')
            .header('X-Atlassian-Token', 'no-check')
            .body([
                extension      : esExtensionContext,
                extensionData  : [
                    "type": PAGE_TYPE,
                    "jira": ["isNewNavigation": true]
                ],
                useWorkspaceAri: true
            ])
            .asObject(Map))
    }
    final TOKEN = tokenResponse['token'] as String

    def CLIENT_KEY = ''
    invokeExtension = { String path, String method, Set<Integer> retryOn, Map additionalHeaders = [:], Map body = [:] ->
        if (!CLIENT_KEY && path != CLIENT_KEY_PATH) {
            CLIENT_KEY = invokeExtension(CLIENT_KEY_PATH, "GET", RETRY_READ)?['clientKey']
        }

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

        withRetry("${method} ${path}", retryOn) {
            def resp = post("${SITE}/gateway/api/graphql/pq/${INVOKE_EXTENSION_PQ_HASH}")
                .queryString("operation", INVOKE_EXTENSION_OPERATION_NAME)
                .basicAuth(EMAIL, API_TOKEN)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .body(JsonOutput.toJson(query))
                .asObject(Map)
            logger.warn "invokeExtensionResponse: ${resp.body}"

            def outer = fromHttp(resp)
            Integer outerStatus = outer.status < 300 ? (errorStatus(outer.body) ?: outer.status) : outer.status
            if (outerStatus >= 300) return outer + [status: outerStatus]

            def invocation = outer.body['data']?['invokeExtension']
            Integer invocationError = errorStatus(invocation)
            if (invocation == null || invocationError) {
                return [status: invocationError ?: 500, body: invocation ?: outer.body]
            }
            def payload = invocation['response']?['body']?['payload']
            Integer innerStatus = (payload?['status'] ?: payload?['statusCode'] ?: 200) as Integer
            [status: innerStatus, body: payload?['body']]
        }
    }

    def loaded = invokeExtension(ES_FILTERS_PATH, "GET", RETRY_READ)
    if (!(loaded instanceof List)) {
        throw new RuntimeException("Expected a list of owned Enhanced Search filters, got: ${loaded}")
    }
    ownEsFilters = loaded
}

// ---------------------------------------------------------------------------
// Claim or apply every filter
// ---------------------------------------------------------------------------

def claimed = []
def updated = []
def restored = []
def failed = []
def skipped = []
def planned = []

logger.info("${DRY_RUN ? 'DRY RUN: ' : ''}${step} ${filtersToUpdate.size()} filter(s) on ${SITE} as ${EMAIL}")

filtersToUpdate.eachWithIndex { Map f, int i ->
    def filterId = f.filterId?.toString()?.trim()
    if (System.currentTimeMillis() - startedAt > TIME_BUDGET_MS) {
        skipped << (filterId ?: "(missing filterId at index ${i})")
        return
    }
    if (i > 0) Thread.sleep(PAUSE_BETWEEN_FILTERS_MS)

    try {
        if (!filterId) throw new RuntimeException("Filter at index ${i} is missing filterId.")
        def currentFilter = getJiraFilter(filterId)
        logger.warn "currentFilter: $currentFilter"
        def currentOwnerAccountId = currentFilter['owner']?.getAt('accountId')?.toString()
        if (!currentOwnerAccountId) {
            throw new RuntimeException("Filter ${filterId} did not include an owner accountId.")
        }

        if (step == 'claim') {
            def alreadyOwned = currentOwnerAccountId == accountId
            def claimedFilter = [
                filterId               : filterId,
                name                   : currentFilter['name'],
                originalOwnerAccountId : currentOwnerAccountId,
                alreadyOwned           : alreadyOwned,
            ]
            if (DRY_RUN) {
                planned << [action: alreadyOwned ? 'already-owned' : 'claim'] + claimedFilter
            } else if (!alreadyOwned) {
                setFilterOwner(filterId, accountId)
            }
            claimed << claimedFilter
            return
        }

        if (currentOwnerAccountId != accountId) {
            throw new RuntimeException("Filter ${filterId} is owned by ${currentOwnerAccountId}. Run step 'claim', wait at least one filter sync interval, then run 'apply' with originalOwnerAccountId. ${SYNC_INTERVAL_HELP}")
        }

        def originalOwnerAccountId = f.originalOwnerAccountId?.toString()?.trim() ?: accountId
        def currentEsFilter = ownEsFilters.find { it['id']?.toString() == filterId }
        def esProperties
        if (currentEsFilter) {
            esProperties = [
                query                     : currentEsFilter['jqlQuery'],
                syncDate                  : currentEsFilter['syncDate'],
                handlersOver25Seconds     : currentEsFilter['handlersOver25Seconds'],
                lastSyncSearchDuration    : currentEsFilter['lastSyncSearchDuration'],
                rhsValuesExceeded         : currentEsFilter['rhsValuesExceeded'],
                syncFilter                : currentEsFilter['syncFilter'],
                totalIssuesFetchedLastSync: currentEsFilter['totalIssuesFetchedLastSync'],
            ]
        } else {
            // The Jira owner may already be the API user while Enhanced Search still lists the
            // filter under filters shared with that user. Page shared-filters the same way as
            // the single-filter proof of concept: advance startAt by page.pageSize.
            def sharedEsFilter = null
            def startAt = 0
            while (!sharedEsFilter) {
                def sharedPage = invokeExtension("/sr-dispatcher/jira/token/shared-filters?startAt=${startAt}", "GET", RETRY_READ) as Map
                sharedEsFilter = (sharedPage?['filters'] as List)?.find { it['filter']?.getAt('id')?.toString() == filterId }
                if (sharedEsFilter) break

                def page = sharedPage?['page'] as Map
                def pageSize = (page?['pageSize'] ?: 0) as Integer
                def total = (page?['total'] ?: 0) as Integer
                if (!page || page['isLast'] || pageSize <= 0) break
                startAt += pageSize
                if (startAt >= total) break
            }
            def sharedProperties = sharedEsFilter?.getAt('properties')
            currentEsFilter = sharedEsFilter
            esProperties = sharedProperties ? [
                query                     : sharedProperties['jqlQuery'],
                syncDate                  : sharedProperties['syncDate'],
                handlersOver25Seconds     : sharedProperties['handlersOver25Seconds'],
                lastSyncSearchDuration    : sharedProperties['lastSyncSearchDuration'],
                rhsValuesExceeded         : sharedProperties['rhsValuesExceeded'],
                syncFilter                : sharedProperties['syncFilter'],
                totalIssuesFetchedLastSync: sharedProperties['totalIssuesFetchedLastSync'],
            ] : [
                query                     : '',
                syncDate                  : 0,
                handlersOver25Seconds     : [],
                lastSyncSearchDuration    : 0,
                rhsValuesExceeded         : [],
                syncFilter                : false,
                totalIssuesFetchedLastSync: 0,
            ]
        }
        logger.warn "currentEsFilter: $currentEsFilter"

        def oldFilter = [
            filter    : [
                jql : currentFilter['jql'],
                name: currentFilter['name'],
            ],
            properties: esProperties,
        ]
        def newEsFilterBody = [
            newFilter: [
                filter    : [
                    jql         : "created > 3000-12-12",
                    name        : f.name,
                    groups      : f.groups ?: [],
                    projects    : lookUpProjectIds(f.projectKeys as List<String>),
                    shareWithAll: f.containsKey('shareWithAll') ? f.shareWithAll : false,
                ],
                properties: [
                    query     : f.esJql,
                    syncDate  : new Date().time,
                    syncFilter: f.containsKey('syncFilter') ? f.syncFilter : true,
                ]
            ],
            oldFilter: oldFilter,
        ]

        if (DRY_RUN) {
            planned << [filterId: filterId] + newEsFilterBody
            updated << filterId
            return
        }

        invokeExtension("${ES_FILTERS_PATH}/${filterId}", "PUT", RETRY_WRITE, [:], newEsFilterBody)
        updated << "${filterId} \"${f.name}\""

        if (originalOwnerAccountId != accountId) {
            try {
                setFilterOwner(filterId, originalOwnerAccountId)
                restored << filterId
            } catch (Exception restoreError) {
                failed << "${filterId}: updated, but restoring owner ${originalOwnerAccountId} failed: ${restoreError.message}"
            }
        }
    } catch (Exception e) {
        failed << "${filterId ?: i}: ${e.message}"
    }
}

def waitForSync = claimed.any { !it.alreadyOwned }
def summary = [
    jiraBaseUrl    : SITE,
    dryRun         : DRY_RUN,
    step           : step,
    claimed        : claimed,
    updated        : updated,
    restored       : restored,
    failed         : failed,
    skippedForTime : skipped,
    waitForSync    : waitForSync,
]
if (DRY_RUN) summary.planned = planned

logger.info("Summary: ${JsonOutput.prettyPrint(JsonOutput.toJson(summary))}")
if (waitForSync) {
    logger.warn("waitForSync is true. Wait at least one filter sync interval before step 'apply'. ${SYNC_INTERVAL_HELP} During the wait the original owners cannot edit those filters. Copy each originalOwnerAccountId onto the same filter, then set step to 'apply'.")
}
if (skipped) logger.warn("Ran out of time. Run these again in a new batch: ${skipped}")
return summary
