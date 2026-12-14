import groovy.json.JsonOutput

/*
 * Bulk-create Enhanced Search filters from the ScriptRunner for Jira Cloud Script Console.
 *
 * UNSUPPORTED: this script drives the same calls the Enhanced Search page makes in the browser,
 * including internal Atlassian and ScriptRunner APIs. These can change without notice, so the
 * script may stop working at any time. Test it on one filter before every bulk run.
 *
 * Before you run it:
 *   1. Check your JQL queries are valid. This script doesn't validate it.
 *   2. Enhanced Search creates every filter as the API token account, so that account must be
 *      allowed to create it. Set ownerAccountId to give the filter to someone else. The script
 *      creates it first, then changes the Jira owner. Enhanced Search still lists the filter
 *      under the API user until the next filter sync. The default interval is 5 minutes.
 *      Change it in ScriptRunner settings:
 *      https://docs.adaptavist.com/sr4jc/latest/get-started/settings/#filter-sync-interval-period
 *   3. Save that account's email and API token in Script Variables. Every ScriptRunner admin can
 *      read Script Variables, so revoke the token when you're done.
 *   4. Run once with DRY_RUN = true and check the log. Then set DRY_RUN = false.
 *   5. The Script Console stops a script after a few minutes. The script stops starting new
 *      filters after TIME_BUDGET_MS and lists the ones it skipped. Run those in a second batch.
 */

// ---------------------------------------------------------------------------
// Inputs
// ---------------------------------------------------------------------------
final DRY_RUN = true // true: only logs what would be created. Set to false to create the filters.

// One entry per filter to create.
// shareWithAll: true shares the filter with all logged-in users, and ignores the listed groups and projects.
// syncFilter: true keeps the Jira filter's results in sync with the ES query.
// ownerAccountId: Atlassian account id that should own the filter. Leave it blank to keep the API user.
final filtersToCreate = [
    [
        name          : 'testCreate9',
        esJql         : 'issueFunction in linkedIssuesOf("project = SHR")',
        groups        : ['Amir Test'],
        projectKeys   : ['MLIM', 'SHR'],
        shareWithAll  : false,
        syncFilter    : true,
        ownerAccountId: '',
    ],
]

final SITE      = baseUrl
final EMAIL     = MLIM_EMAIL     // Save in Script Variables
final API_TOKEN = MLIM_API_TOKEN

// Rate limiting and run time
final MAX_RETRIES              = 4       // Retries after a rate limit (HTTP 429), or a server error on read-only calls
final BASE_BACKOFF_MS          = 2_000L  // Doubles on each retry unless Jira sends Retry-After
final MAX_BACKOFF_MS           = 30_000L
final PAUSE_BETWEEN_FILTERS_MS = 1_000L
final TIME_BUDGET_MS           = 180_000L // Stop starting new filters after this long

// ---------------------------------------------------------------------------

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

// A 200 response from GraphQL can still carry errors. Use their status code if they have one.
def errorStatus = { Object body ->
    if (!(body instanceof Map) || !body['errors']) return null
    def errors = body['errors']
    def first = errors instanceof List ? errors[0] : null
    def code = first instanceof Map ? first['extensions']?['statusCode'] : null
    (code ?: 400) as Integer
}

// Converts an HTTP response into the [status, body, retryAfter] map that withRetry expects.
def fromHttp = { resp ->
    [status: resp.status, body: resp.body, retryAfter: resp.headers?.getFirst('Retry-After')]
}

// Runs `call` and retries the statuses in `retryOn` with exponential backoff.
// Only retry a create on 429: a 5xx can mean the filter was created anyway, and retrying would
// create a duplicate.
def withRetry = { String step, Set<Integer> retryOn, Closure<Map> call ->
    for (int attempt = 0; ; attempt++) {
        Map result = call()
        Integer status = result.status as Integer
        if (status < 300) status = errorStatus(result.body) ?: status
        if (status < 300) return result.body

        boolean retryable = status in retryOn || (500 in retryOn && status >= 500)
        if (!retryable || attempt >= MAX_RETRIES) {
            throw new RuntimeException("${step} failed (HTTP ${status}): ${result.body}")
        }
        String retryAfter = result.retryAfter
        long waitMs = retryAfter?.isNumber() ? (retryAfter as long) * 1000L
                                             : Math.min(MAX_BACKOFF_MS, BASE_BACKOFF_MS * (1L << attempt))
        waitMs += new Random().nextInt(500) // jitter
        logger.warn("${step}: HTTP ${status}, retrying in ${waitMs} ms (attempt ${attempt + 1} of ${MAX_RETRIES})")
        Thread.sleep(waitMs)
    }
}

final RETRY_READ  = [429, 500] as Set<Integer> // 500 here means any 5xx
final RETRY_WRITE = [429] as Set<Integer>

// ---------------------------------------------------------------------------
// Set up the Enhanced Search page context
// ---------------------------------------------------------------------------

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
def invokeExtension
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

        def outer = fromHttp(resp)
        Integer outerStatus = outer.status < 300 ? (errorStatus(outer.body) ?: outer.status) : outer.status
        if (outerStatus >= 300) return outer + [status: outerStatus]

        // The GraphQL call worked. Now check what ScriptRunner returned inside it.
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

// ---------------------------------------------------------------------------
// Create the filters
// ---------------------------------------------------------------------------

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

assert filtersToCreate : "No filters were provided to create."

final SYNC_INTERVAL_HELP = "Enhanced Search still lists a transferred filter under the API user until the next filter sync. The default interval is 5 minutes. It can be viewed or changed in ScriptRunner settings: https://docs.adaptavist.com/sr4jc/latest/get-started/settings/#filter-sync-interval-period"

def accountId = withRetry("Get API user", RETRY_READ) {
    fromHttp(get("${SITE}/rest/api/3/myself")
        .basicAuth(EMAIL, API_TOKEN)
        .asObject(Map))
}['accountId']?.toString()
assert accountId : "Jira /myself did not include an accountId."

def setFilterOwner = { String filterId, String ownerAccountId ->
    withRetry("Set owner of filter ${filterId}", RETRY_WRITE) {
        fromHttp(put("${SITE}/rest/api/3/filter/${filterId}/owner")
            .basicAuth(EMAIL, API_TOKEN)
            .header('Content-Type', 'application/json')
            .body([accountId: ownerAccountId])
            .asObject(Map))
    }
}

def created = []
def failed  = []
def skipped = []
def planned = []
def ownersChanged = []

logger.info("${DRY_RUN ? 'DRY RUN: ' : ''}${filtersToCreate.size()} filter(s) to create on ${SITE} as ${EMAIL}")

filtersToCreate.eachWithIndex { Map f, int i ->
    if (System.currentTimeMillis() - startedAt > TIME_BUDGET_MS) {
        skipped << f.name
        return
    }
    if (i > 0) Thread.sleep(PAUSE_BETWEEN_FILTERS_MS)

    try {
        def newEsFilterBody = [
            filter    : [
                jql         : "created > 3000-12-12", // Placeholder. The ES sync replaces the results.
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
        ]

        def ownerAccountId = f.ownerAccountId?.toString()?.trim()
        def transferOwner = ownerAccountId && ownerAccountId != accountId

        if (DRY_RUN) {
            def plan = [create: newEsFilterBody]
            if (transferOwner) plan.ownerAccountId = ownerAccountId
            logger.info("DRY RUN: would create '${f.name}': ${JsonOutput.toJson(plan)}")
            planned << plan
            created << f.name
            if (transferOwner) ownersChanged << "${f.name} -> ${ownerAccountId}"
            return
        }

        def jiraFilter = invokeExtension(ES_FILTERS_PATH, "POST", RETRY_WRITE, [:], newEsFilterBody)
        def filterId = jiraFilter?['id']?.toString()
        logger.info("Created '${f.name}' (Jira filter ID ${filterId ?: 'unknown'})")
        created << "${f.name} (ID ${filterId ?: 'unknown'})"
        if (transferOwner) {
            if (!filterId) {
                failed << "${f.name}: created, but the response had no filter id, so the owner was not changed."
            } else {
                try {
                    setFilterOwner(filterId, ownerAccountId)
                    ownersChanged << "${f.name} (ID ${filterId}) -> ${ownerAccountId}"
                    logger.info("Set owner of '${f.name}' (ID ${filterId}) to ${ownerAccountId}. ${SYNC_INTERVAL_HELP}")
                } catch (Exception ownerError) {
                    failed << "${f.name} (ID ${filterId}): created, but setting owner ${ownerAccountId} failed: ${ownerError.message}"
                }
            }
        }
    } catch (Exception e) {
        logger.error("Failed to create '${f.name}': ${e.message}")
        failed << "${f.name}: ${e.message}"
    }
}

def waitForSync = !ownersChanged.isEmpty()
def summary = [
    jiraBaseUrl    : SITE,
    dryRun         : DRY_RUN,
    created        : created,
    ownersChanged  : ownersChanged,
    failed         : failed,
    skippedForTime : skipped,
    waitForSync    : waitForSync,
]
if (DRY_RUN) summary.planned = planned
logger.info("Summary: ${JsonOutput.prettyPrint(JsonOutput.toJson(summary))}")
if (waitForSync) logger.warn("waitForSync is true. The Jira owner is already the target account. ${SYNC_INTERVAL_HELP}")
if (skipped) logger.warn("Ran out of time. Run these again in a new batch: ${skipped}")
return summary
