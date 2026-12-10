const APP_ID = "1dd33d5a-4685-4816-9851-1b36b2fb3dbd";
const PAGE_TYPE = "jira:globalPage";
const INVOKE_EXTENSION_PQ_HASH =
  "17357ad13472c97d7073c2a1eb4b600d98011b17893ba0a316e9e5de283bfc82";
const INVOKE_EXTENSION_OPERATION_NAME = "useInvokeExtensionRelayMutation";
const CLIENT_KEY_PATH = "/sr-dispatcher/jira/frontend-context/jql-search";
const PLACEHOLDER_FILTER_JQL = "created > 3000-12-12";
const PROJECT_SEARCH_PAGE_SIZE = 50;
const FILTER_SEARCH_PAGE_SIZE = 100;
const ES_DESCRIPTION_PREFIXES = [
  "Filter managed by Enhanced Search",
  "Filter managed by ScriptRunner",
];

const RETRIEVE_JIRA_CONTEXTS_QUERY = `query retrieveJiraContexts($cloudIds:[ID!], $contextIds:[ID!]!, $type:String!) {
  tenantContexts(cloudIds:$cloudIds) {
    activationIdByProduct(product:"jira") { active }
  }
  extensionContexts(contextIds:$contextIds) {
    extensionsByType(type:$type) {
      id key appId type environmentId environmentKey environmentType installationId
      remoteInstallationRegion appVersion scopes properties
      userAccess { hasAccess enabled }
      egress { addresses type category inScopeEUD }
    }
  }
}`;

interface JiraUser {
  accountId: string;
  displayName?: string;
}

interface JiraFilter {
  id: string | number;
  name: string;
  description?: unknown;
  jql?: string;
  owner: JiraUser;
}

interface FilterSearchPage {
  values?: JiraFilter[];
  isLast?: boolean;
}

interface ExtensionContext {
  id?: string;
  key?: string;
  appId?: string;
  type?: string;
  environmentId?: string;
  environmentType?: string;
  appVersion?: string;
  [key: string]: unknown;
}

interface RetrieveJiraContextsData {
  tenantContexts?: Array<{
    activationIdByProduct?: { active?: string };
  }>;
  extensionContexts?: Array<{
    extensionsByType?: ExtensionContext[];
  }>;
}

interface OwnEsFilter {
  id?: string | number;
  name?: string;
  jqlQuery?: unknown;
  syncDate?: unknown;
  handlersOver25Seconds?: unknown;
  lastSyncSearchDuration?: unknown;
  rhsValuesExceeded?: unknown;
  syncFilter?: unknown;
  totalIssuesFetchedLastSync?: unknown;
}

interface SharedEsFilter {
  filter?: { id?: string | number; name?: string };
  properties?: {
    jqlQuery?: unknown;
    syncDate?: unknown;
    handlersOver25Seconds?: unknown;
    lastSyncSearchDuration?: unknown;
    rhsValuesExceeded?: unknown;
    syncFilter?: unknown;
    totalIssuesFetchedLastSync?: unknown;
  };
}

interface SharedFiltersPage {
  filters?: SharedEsFilter[];
  page?: {
    startAt?: number;
    total?: number;
    pageSize?: number;
    isLast?: boolean;
  };
}

interface FilterSnapshot {
  filter: { jql: unknown; name: unknown };
  properties: Record<string, unknown>;
}

interface ProjectSearchPage {
  values?: Array<{ id?: string | number; key?: string }>;
  isLast?: boolean;
}

export interface UpdateEnhancedSearchFilterInput {
  jql: string;
  filterName: string;
  groupNames: string[];
  projectKeys: string[];
  shareWithAll: boolean;
  syncFilter: boolean;
}

export interface UpdateEnhancedSearchFilterResult {
  jiraBaseUrl: string;
  filterId: string;
  name: string;
  jql: string;
  groupNames: string[];
  projectKeys: string[];
  shareWithAll: boolean;
  syncFilter: boolean;
}

export interface CreateEnhancedSearchFilterInput {
  jql: string;
  filterName: string;
  groupNames: string[];
  projectKeys: string[];
  shareWithAll: boolean;
  syncFilter: boolean;
}

export interface CreateEnhancedSearchFilterResult {
  jiraBaseUrl: string;
  name: string;
  jql: string;
  groupNames: string[];
  projectKeys: string[];
  shareWithAll: boolean;
  syncFilter: boolean;
  created: unknown;
}

export interface DeletedFilter {
  id: string;
  name: string;
  owner: string;
}

export interface DeleteEnhancedSearchFiltersResult {
  jiraBaseUrl: string;
  deletedEnhancedSearch: DeletedFilter[];
  deletedJira: DeletedFilter[];
  notFound: string[];
}

function requireEnv(name: string): string {
  const value = process.env[name];
  if (!value) {
    throw new Error(`Missing required environment variable: ${name}`);
  }
  return value;
}

function normalizeJiraBaseUrl(value: string): string {
  const trimmed = value.trim();
  let url: URL;
  try {
    url = new URL(trimmed);
  } catch {
    throw new Error(
      `jiraBaseUrl must be a full Jira Cloud site URL, e.g. https://your-site.atlassian.net. Received: ${trimmed}`
    );
  }
  if (url.protocol !== "https:") {
    throw new Error(`jiraBaseUrl must start with https://. Received: ${trimmed}`);
  }
  if (url.username || url.password || url.search || url.hash || (url.pathname !== "/" && url.pathname !== "")) {
    throw new Error(
      `jiraBaseUrl must be the site origin only, e.g. https://your-site.atlassian.net. Received: ${trimmed}`
    );
  }
  return url.origin;
}

function basicAuthHeader(): string {
  const email = requireEnv("ATLASSIAN_EMAIL");
  const apiToken = requireEnv("ATLASSIAN_API_TOKEN");
  return "Basic " + Buffer.from(`${email}:${apiToken}`).toString("base64");
}

function preview(value: unknown): string {
  const text = typeof value === "string" ? value : JSON.stringify(value);
  if (!text) {
    return "";
  }
  return text.length > 800 ? `${text.slice(0, 800)}…` : text;
}

function orNull(value: unknown): unknown {
  return value === undefined ? null : value;
}

async function requestJson<T>(
  url: string,
  init: RequestInit = {}
): Promise<T> {
  const headers = new Headers(init.headers);
  if (!headers.has("Authorization")) {
    headers.set("Authorization", basicAuthHeader());
  }
  if (!headers.has("Accept")) {
    headers.set("Accept", "application/json");
  }
  if (init.body && !headers.has("Content-Type")) {
    headers.set("Content-Type", "application/json");
  }

  const res = await fetch(url, { ...init, headers });
  const text = await res.text();
  if (!res.ok) {
    throw new Error(
      `Request failed: ${init.method ?? "GET"} ${url} -> ${res.status} ${res.statusText} - ${text.slice(0, 800)}`
    );
  }
  if (!text) {
    return null as T;
  }
  try {
    return JSON.parse(text) as T;
  } catch {
    throw new Error(
      `Expected JSON from ${init.method ?? "GET"} ${url}, got: ${text.slice(0, 500)}`
    );
  }
}

async function postGraphql<T>(
  url: string,
  body: unknown,
  extraHeaders?: HeadersInit
): Promise<T> {
  const response = await requestJson<T>(url, {
    method: "POST",
    headers: extraHeaders,
    body: JSON.stringify(body),
  });
  if (response && typeof response === "object" && "errors" in response) {
    const errors = (response as { errors?: unknown }).errors;
    if (Array.isArray(errors) && errors.length > 0) {
      throw new Error(
        `GraphQL error from ${url}: ${errors.map((error) => preview(error)).join("; ")}`
      );
    }
  }
  return response;
}

function parseMaybeJson(value: unknown): unknown {
  if (typeof value !== "string") {
    return value;
  }
  const trimmed = value.trim();
  if (!trimmed) {
    return null;
  }
  if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
    return value;
  }
  try {
    return JSON.parse(trimmed);
  } catch {
    return value;
  }
}

function unwrapInvokeBody(data: unknown, method: string, path: string): unknown {
  if (!data || typeof data !== "object") {
    throw new Error(
      `Forge ${method} ${path} returned no data: ${preview(data)}`
    );
  }

  const invoke = (
    data as {
      data?: {
        invokeExtension?: {
          success?: boolean;
          errors?: unknown;
          response?: { statusCode?: number; status?: number; body?: unknown };
        };
      };
    }
  ).data?.invokeExtension;
  if (!invoke) {
    throw new Error(
      `Forge ${method} ${path} returned no invokeExtension payload: ${preview(data)}`
    );
  }
  if (invoke.success === false) {
    throw new Error(
      `Forge ${method} ${path} failed: ${preview(invoke.errors ?? invoke)}`
    );
  }

  const response = invoke.response ?? {};
  const statusCode = response.statusCode ?? response.status;
  let body = parseMaybeJson(response.body);
  if (body && typeof body === "object" && "payload" in body) {
    body = parseMaybeJson((body as { payload?: { body?: unknown } }).payload?.body);
  }
  if (typeof statusCode === "number" && statusCode >= 400) {
    throw new Error(
      `Forge ${method} ${path} failed (${statusCode}): ${preview(body)}`
    );
  }
  return body;
}

class ForgeEsClient {
  private clientKey = "";

  private constructor(
    readonly baseUrl: string,
    readonly cloudId: string,
    readonly workspaceId: string,
    private readonly extension: ExtensionContext,
    private readonly contextToken: string
  ) {}

  static async connect(baseUrl: string): Promise<ForgeEsClient> {
    const cloudId = await getCloudId(baseUrl);
    const contexts = await postGraphql<{ data?: RetrieveJiraContextsData }>(
      `${baseUrl}/gateway/api/graphql`,
      {
        operationName: "retrieveJiraContexts",
        query: RETRIEVE_JIRA_CONTEXTS_QUERY,
        variables: {
          cloudIds: [cloudId],
          contextIds: [`ari:cloud:jira::site/${cloudId}`],
          type: PAGE_TYPE,
        },
      }
    );

    const data = contexts?.data;
    const workspaceId = data?.tenantContexts?.[0]?.activationIdByProduct?.active;
    if (!workspaceId) {
      throw new Error(
        `Jira activation id was not returned for site ${cloudId}. Confirm the API user can access this Jira site.`
      );
    }

    const extension = data?.extensionContexts?.[0]?.extensionsByType?.find(
      (candidate) => candidate.appId === APP_ID && candidate.type === PAGE_TYPE
    );
    if (!extension?.id || !extension.key || !extension.environmentId || !extension.environmentType || !extension.appVersion) {
      throw new Error(
        `ScriptRunner for Jira Cloud (${APP_ID}) is not installed as a ${PAGE_TYPE} Forge extension on this site.`
      );
    }

    const tokenResponse = await requestJson<{ token?: string }>(
      `${baseUrl}/rest/internal/2/forge/context/token`,
      {
        method: "POST",
        headers: { "X-Atlassian-Token": "no-check" },
        body: JSON.stringify({
          extension,
          extensionData: {
            type: PAGE_TYPE,
            jira: { isNewNavigation: true },
          },
          useWorkspaceAri: true,
        }),
      }
    );
    if (!tokenResponse?.token) {
      throw new Error(
        `Forge context token response did not include a token: ${preview(tokenResponse)}`
      );
    }

    return new ForgeEsClient(
      baseUrl,
      cloudId,
      workspaceId,
      extension,
      tokenResponse.token
    );
  }

  async invoke<T>(path: string, method: string, body?: unknown): Promise<T> {
    if (!this.clientKey && path !== CLIENT_KEY_PATH) {
      await this.loadClientKey();
    }

    const call: Record<string, unknown> = {
      path,
      method,
      headers: {
        Accept: "application/json",
        ...(this.clientKey ? { clientKey: this.clientKey } : {}),
      },
      invokeType: "ui-remote-fetch",
    };
    if (body !== undefined) {
      call.body = body;
    }

    const url = new URL(
      `${this.baseUrl}/gateway/api/graphql/pq/${INVOKE_EXTENSION_PQ_HASH}`
    );
    url.searchParams.set("operation", INVOKE_EXTENSION_OPERATION_NAME);

    let response: unknown;
    try {
      response = await postGraphql(url.toString(), {
        operationName: INVOKE_EXTENSION_OPERATION_NAME,
        variables: {
          input: {
            contextIds: [
              `ari:cloud:jira:${this.cloudId}:workspace/${this.workspaceId}`,
            ],
            extensionId: this.extension.id,
            payload: {
              call,
              context: {
                cloudId: this.cloudId,
                localId: this.extension.id,
                environmentId: this.extension.environmentId,
                environmentType: this.extension.environmentType,
                moduleKey: this.extension.key,
                siteUrl: this.baseUrl,
                appVersion: this.extension.appVersion,
                extension: {
                  type: PAGE_TYPE,
                  jira: { isNewNavigation: true },
                },
              },
              contextToken: this.contextToken,
            },
            entryPoint: "resolver",
          },
        },
      });
    } catch (error) {
      const message = error instanceof Error ? error.message : String(error);
      throw new Error(`Forge ${method} ${path} failed: ${message}`);
    }

    return unwrapInvokeBody(response, method, path) as T;
  }

  private async loadClientKey(): Promise<void> {
    const body = await this.invoke<{ clientKey?: unknown }>(CLIENT_KEY_PATH, "GET");
    const clientKey = body?.clientKey;
    if (typeof clientKey !== "string" || !clientKey) {
      throw new Error(
        `Enhanced Search frontend context did not include a clientKey: ${preview(body)}`
      );
    }
    this.clientKey = clientKey;
  }
}

async function getCloudId(baseUrl: string): Promise<string> {
  const info = await requestJson<{ cloudId?: string }>(`${baseUrl}/_edge/tenant_info`);
  if (!info?.cloudId) {
    throw new Error(
      `Jira tenant info did not include a cloudId: ${preview(info)}`
    );
  }
  return info.cloudId;
}

async function getAccountId(baseUrl: string): Promise<string> {
  const me = await requestJson<{ accountId?: string }>(`${baseUrl}/rest/api/3/myself`);
  if (!me?.accountId) {
    throw new Error(`Jira /myself did not include an accountId: ${preview(me)}`);
  }
  return me.accountId;
}

async function getJiraFilter(baseUrl: string, filterId: string): Promise<JiraFilter> {
  const url = new URL(`${baseUrl}/rest/api/3/filter/${encodeURIComponent(filterId)}`);
  url.searchParams.set("overrideSharePermissions", "true");
  return requestJson<JiraFilter>(url.toString());
}

async function setFilterOwner(
  baseUrl: string,
  filterId: string,
  accountId: string
): Promise<void> {
  await requestJson(`${baseUrl}/rest/api/3/filter/${encodeURIComponent(filterId)}/owner`, {
    method: "PUT",
    body: JSON.stringify({ accountId }),
  });
}

async function resolveProjectIds(
  baseUrl: string,
  projectKeys: string[]
): Promise<string[]> {
  if (projectKeys.length === 0) {
    return [];
  }

  const ids: string[] = [];
  const foundKeys = new Set<string>();

  for (let i = 0; i < projectKeys.length; i += PROJECT_SEARCH_PAGE_SIZE) {
    const chunk = projectKeys.slice(i, i + PROJECT_SEARCH_PAGE_SIZE);
    let startAt = 0;
    for (;;) {
      const url = new URL(`${baseUrl}/rest/api/3/project/search`);
      for (const key of chunk) {
        url.searchParams.append("keys", key);
      }
      url.searchParams.set("startAt", String(startAt));
      url.searchParams.set("maxResults", String(PROJECT_SEARCH_PAGE_SIZE));
      const page = await requestJson<ProjectSearchPage>(url.toString());
      const values = page.values ?? [];
      for (const project of values) {
        if (project.id !== undefined) {
          ids.push(String(project.id));
        }
        if (project.key) {
          foundKeys.add(project.key);
        }
      }
      if (values.length === 0 || page.isLast !== false) {
        break;
      }
      startAt += values.length;
    }
  }

  const missing = projectKeys.filter((key) => !foundKeys.has(key));
  if (missing.length > 0) {
    throw new Error(`Could not resolve Jira project keys: ${missing.join(", ")}`);
  }

  return ids;
}

function filterSnapshot(
  jql: unknown,
  name: unknown,
  properties: {
    syncDate?: unknown;
    handlersOver25Seconds?: unknown;
    lastSyncSearchDuration?: unknown;
    rhsValuesExceeded?: unknown;
    syncFilter?: unknown;
    totalIssuesFetchedLastSync?: unknown;
  }
): FilterSnapshot {
  return {
    filter: { jql, name },
    properties: {
      query: orNull(jql),
      syncDate: orNull(properties.syncDate),
      handlersOver25Seconds: orNull(properties.handlersOver25Seconds),
      lastSyncSearchDuration: orNull(properties.lastSyncSearchDuration),
      rhsValuesExceeded: orNull(properties.rhsValuesExceeded),
      syncFilter: orNull(properties.syncFilter),
      totalIssuesFetchedLastSync: orNull(properties.totalIssuesFetchedLastSync),
    },
  };
}

async function oldFilterFromOwner(
  forge: ForgeEsClient,
  filterId: string,
  filterName: string
): Promise<FilterSnapshot> {
  const ownEsFilters = await forge.invoke<unknown>(
    "/sr-dispatcher/jira/token/enhanced-search-filters",
    "GET"
  );
  if (!Array.isArray(ownEsFilters)) {
    throw new Error(
      `Expected a list of owned Enhanced Search filters, got: ${preview(ownEsFilters)}`
    );
  }

  const current = (ownEsFilters as OwnEsFilter[]).find(
    (filter) => String(filter.id) === filterId
  );
  if (!current) {
    throw new Error(
      `Enhanced Search filter ${filterId} was not found in filters owned by the API user.`
    );
  }

  return filterSnapshot(current.jqlQuery, filterName, current);
}

async function oldFilterFromShared(
  forge: ForgeEsClient,
  filterId: string
): Promise<FilterSnapshot> {
  let startAt = 0;
  for (;;) {
    const sharedPage = await forge.invoke<SharedFiltersPage>(
      `/sr-dispatcher/jira/token/shared-filters?startAt=${startAt}`,
      "GET"
    );
    if (!sharedPage?.page) {
      throw new Error(
        `Shared Enhanced Search filters response did not include page info: ${preview(sharedPage)}`
      );
    }

    const current = (sharedPage.filters ?? []).find(
      (filter) => String(filter.filter?.id) === filterId
    );
    if (current) {
      const properties = current.properties ?? {};
      return filterSnapshot(properties.jqlQuery, current.filter?.name, properties);
    }

    const pageSize = Number(sharedPage.page.pageSize ?? 0);
    const total = Number(sharedPage.page.total ?? 0);
    if (sharedPage.page.isLast || pageSize <= 0) {
      break;
    }
    startAt += pageSize;
    if (startAt >= total) {
      break;
    }
  }

  throw new Error(
    `Enhanced Search filter ${filterId} was not found in filters shared with the API user.`
  );
}

function descriptionText(description: unknown): string {
  if (typeof description === "string") {
    return description.trim();
  }
  if (!description || typeof description !== "object") {
    return "";
  }

  const parts: string[] = [];
  const walk = (node: unknown) => {
    if (!node || typeof node !== "object") {
      return;
    }
    const record = node as { text?: unknown; content?: unknown };
    if (typeof record.text === "string") {
      parts.push(record.text);
    }
    if (Array.isArray(record.content)) {
      for (const child of record.content) {
        walk(child);
      }
    }
  };
  walk(description);
  return parts.join("").trim();
}

function isEsManaged(filter: JiraFilter): boolean {
  const description = descriptionText(filter.description);
  return ES_DESCRIPTION_PREFIXES.some((prefix) => description.startsWith(prefix));
}

function normalizeFilterIds(filterIds: string[]): string[] {
  const seen = new Set<string>();
  const unique: string[] = [];
  for (const raw of filterIds) {
    const id = raw.trim();
    if (!id || seen.has(id)) {
      continue;
    }
    seen.add(id);
    unique.push(id);
  }
  if (unique.length === 0) {
    throw new Error("No filter IDs were provided.");
  }
  return unique;
}

async function lookupFilters(
  baseUrl: string,
  ids: string[]
): Promise<Map<string, JiraFilter>> {
  const found = new Map<string, JiraFilter>();
  for (let i = 0; i < ids.length; i += FILTER_SEARCH_PAGE_SIZE) {
    const batch = ids.slice(i, i + FILTER_SEARCH_PAGE_SIZE);
    let startAt = 0;
    for (;;) {
      const url = new URL(`${baseUrl}/rest/api/3/filter/search`);
      url.searchParams.set("expand", "description,owner");
      url.searchParams.set("overrideSharePermissions", "true");
      url.searchParams.set("maxResults", String(FILTER_SEARCH_PAGE_SIZE));
      url.searchParams.set("startAt", String(startAt));
      for (const id of batch) {
        url.searchParams.append("id", id);
      }

      const page = await requestJson<FilterSearchPage>(url.toString());
      const values = page.values ?? [];
      for (const filter of values) {
        if (filter.id !== undefined) {
          found.set(String(filter.id), filter);
        }
      }
      if (values.length === 0 || page.isLast !== false) {
        break;
      }
      startAt += values.length;
    }
  }
  return found;
}

function describeDeleted(filter: JiraFilter): DeletedFilter {
  return {
    id: String(filter.id),
    name: filter.name,
    owner: filter.owner?.displayName ?? "unknown",
  };
}

export async function updateEnhancedSearchFilter(
  jiraBaseUrl: string,
  filterId: string,
  input: UpdateEnhancedSearchFilterInput
): Promise<UpdateEnhancedSearchFilterResult> {
  const baseUrl = normalizeJiraBaseUrl(jiraBaseUrl);
  const accountId = await getAccountId(baseUrl);
  const currentFilter = await getJiraFilter(baseUrl, filterId);
  if (!currentFilter.owner?.accountId) {
    throw new Error(`Filter ${filterId} did not include an owner accountId.`);
  }
  const originalOwnerAccountId = currentFilter.owner.accountId;
  const ownershipTransferred = originalOwnerAccountId !== accountId;
  const projectIds = await resolveProjectIds(baseUrl, input.projectKeys);
  const forge = await ForgeEsClient.connect(baseUrl);

  if (ownershipTransferred) {
    await setFilterOwner(baseUrl, filterId, accountId);
  }

  try {
    // Branch on the owner from the GET. A filter that was shared stays on the
    // shared-filters payload even after the temporary Jira owner change.
    const oldFilter =
      originalOwnerAccountId === accountId
        ? await oldFilterFromOwner(forge, filterId, currentFilter.name)
        : await oldFilterFromShared(forge, filterId);

    await forge.invoke(
      `/sr-dispatcher/jira/token/enhanced-search-filters/${encodeURIComponent(filterId)}`,
      "PUT",
      {
        newFilter: {
          filter: {
            jql: PLACEHOLDER_FILTER_JQL,
            name: input.filterName,
            groups: input.groupNames,
            projects: projectIds,
            shareWithAll: input.shareWithAll,
          },
          properties: {
            query: input.jql,
            syncDate: Date.now(),
            syncFilter: input.syncFilter,
          },
        },
        oldFilter,
      }
    );

    return {
      jiraBaseUrl: baseUrl,
      filterId,
      name: input.filterName,
      jql: input.jql,
      groupNames: input.groupNames,
      projectKeys: input.projectKeys,
      shareWithAll: input.shareWithAll,
      syncFilter: input.syncFilter,
    };
  } finally {
    if (ownershipTransferred) {
      await setFilterOwner(baseUrl, filterId, originalOwnerAccountId);
    }
  }
}

export async function createEnhancedSearchFilter(
  jiraBaseUrl: string,
  input: CreateEnhancedSearchFilterInput
): Promise<CreateEnhancedSearchFilterResult> {
  const baseUrl = normalizeJiraBaseUrl(jiraBaseUrl);
  const projectIds = await resolveProjectIds(baseUrl, input.projectKeys);
  const forge = await ForgeEsClient.connect(baseUrl);

  const created = await forge.invoke(
    "/sr-dispatcher/jira/token/enhanced-search-filters",
    "POST",
    {
      filter: {
        jql: PLACEHOLDER_FILTER_JQL,
        name: input.filterName,
        groups: input.groupNames,
        projects: projectIds,
        shareWithAll: input.shareWithAll,
      },
      properties: {
        query: input.jql,
        syncDate: Date.now(),
        syncFilter: input.syncFilter,
      },
    }
  );

  return {
    jiraBaseUrl: baseUrl,
    name: input.filterName,
    jql: input.jql,
    groupNames: input.groupNames,
    projectKeys: input.projectKeys,
    shareWithAll: input.shareWithAll,
    syncFilter: input.syncFilter,
    created,
  };
}

export async function deleteEnhancedSearchFilters(
  jiraBaseUrl: string,
  filterIds: string[]
): Promise<DeleteEnhancedSearchFiltersResult> {
  const baseUrl = normalizeJiraBaseUrl(jiraBaseUrl);
  const ids = normalizeFilterIds(filterIds);
  const filters = await lookupFilters(baseUrl, ids);

  const notFound = ids.filter((id) => !filters.has(id));
  const enhancedSearch = ids
    .filter((id) => filters.has(id) && isEsManaged(filters.get(id)!))
    .map((id) => filters.get(id)!);
  const jira = ids
    .filter((id) => filters.has(id) && !isEsManaged(filters.get(id)!))
    .map((id) => filters.get(id)!);

  const forge =
    enhancedSearch.length > 0 ? await ForgeEsClient.connect(baseUrl) : undefined;

  const deletedJira: DeletedFilter[] = [];
  for (const filter of jira) {
    const id = String(filter.id);
    try {
      await requestJson(`${baseUrl}/rest/api/3/filter/${encodeURIComponent(id)}`, {
        method: "DELETE",
      });
      deletedJira.push(describeDeleted(filter));
    } catch (error) {
      const message = error instanceof Error ? error.message : String(error);
      throw new Error(
        `${message} Deleted so far: Jira [${deletedJira.map((item) => item.id).join(", ")}].`
      );
    }
  }

  const deletedEnhancedSearch: DeletedFilter[] = [];
  for (const filter of enhancedSearch) {
    const id = String(filter.id);
    try {
      await forge!.invoke(
        `/sr-dispatcher/jira/token/enhanced-search-filters/${encodeURIComponent(id)}`,
        "DELETE"
      );
      deletedEnhancedSearch.push(describeDeleted(filter));
    } catch (error) {
      const message = error instanceof Error ? error.message : String(error);
      throw new Error(
        `${message} Deleted so far: Enhanced Search [${deletedEnhancedSearch.map((item) => item.id).join(", ")}], Jira [${deletedJira.map((item) => item.id).join(", ")}].`
      );
    }
  }

  return { jiraBaseUrl: baseUrl, deletedEnhancedSearch, deletedJira, notFound };
}
