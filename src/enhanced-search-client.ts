const APP_ID = "1dd33d5a-4685-4816-9851-1b36b2fb3dbd";
const PAGE_TYPE = "jira:globalPage";
const INVOKE_EXTENSION_PQ_HASH =
  "17357ad13472c97d7073c2a1eb4b600d98011b17893ba0a316e9e5de283bfc82";
const INVOKE_EXTENSION_OPERATION_NAME = "useInvokeExtensionRelayMutation";
const CLIENT_KEY_PATH = "/sr-dispatcher/jira/frontend-context/jql-search";
const PLACEHOLDER_FILTER_JQL = "created > 3000-12-12";
const ES_FILTERS_PATH = "/sr-dispatcher/jira/token/enhanced-search-filters";
const MAX_RETRIES = 4;
const BASE_BACKOFF_MS = 2_000;
const MAX_BACKOFF_MS = 30_000;
const PAUSE_BETWEEN_FILTERS_MS = 1_000;
const TIME_BUDGET_MS = 180_000;
const RETRY_READ = new Set([429, 500]);
const RETRY_WRITE = new Set([429]);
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

interface EsSnapshotFields {
  jqlQuery?: unknown;
  syncDate?: unknown;
  handlersOver25Seconds?: unknown;
  lastSyncSearchDuration?: unknown;
  rhsValuesExceeded?: unknown;
  syncFilter?: unknown;
  totalIssuesFetchedLastSync?: unknown;
}

interface OwnEsFilter extends EsSnapshotFields {
  id?: string | number;
  name?: string;
}

interface SharedEsFilter {
  filter?: { id?: string | number; name?: string };
  properties?: EsSnapshotFields;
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

export interface FilterToUpdate {
  filterId: string;
  name: string;
  esJql: string;
  groups: string[];
  projectKeys: string[];
  shareWithAll: boolean;
  syncFilter: boolean;
  originalOwnerAccountId?: string;
}

export type UpdateStep = "claim" | "apply";

export interface ClaimedFilter {
  filterId: string;
  name: string;
  originalOwnerAccountId: string;
  alreadyOwned: boolean;
}

export interface UpdateEnhancedSearchFiltersResult {
  jiraBaseUrl: string;
  dryRun: boolean;
  step: UpdateStep;
  claimed: ClaimedFilter[];
  updated: string[];
  restored: string[];
  failed: string[];
  skippedForTime: string[];
  planned?: unknown[];
  waitForSync: boolean;
}

export interface FilterToCreate {
  name: string;
  esJql: string;
  groups: string[];
  projectKeys: string[];
  shareWithAll: boolean;
  syncFilter: boolean;
  ownerAccountId?: string;
}

export interface CreateEnhancedSearchFiltersResult {
  jiraBaseUrl: string;
  dryRun: boolean;
  created: string[];
  ownersChanged: string[];
  failed: string[];
  skippedForTime: string[];
  planned?: unknown[];
  waitForSync: boolean;
}

export interface DeletedFilter {
  id: string;
  name: string;
  owner: string;
}

export type DeleteStep = "claim" | "delete";

export interface DeleteEnhancedSearchFiltersResult {
  jiraBaseUrl: string;
  dryRun: boolean;
  step: DeleteStep;
  claimed: ClaimedFilter[];
  nativeFilters: DeletedFilter[];
  deletedEnhancedSearch: DeletedFilter[];
  deletedJira: DeletedFilter[];
  failed: string[];
  skippedForTime: string[];
  notFound: string[];
  planned?: Array<{
    id: string;
    name: string;
    action: "claim" | "already-owned" | "delete-enhanced-search" | "delete-jira";
    originalOwnerAccountId?: string;
  }>;
  waitForSync: boolean;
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

interface AttemptResult {
  status: number;
  body: unknown;
  retryAfter: string | null;
}

function graphqlErrorStatus(body: unknown): number | null {
  if (!body || typeof body !== "object" || !("errors" in body)) {
    return null;
  }
  const errors = (body as { errors?: unknown }).errors;
  if (!errors) {
    return null;
  }
  const first = Array.isArray(errors) ? errors[0] : undefined;
  const code =
    first && typeof first === "object"
      ? (first as { extensions?: { statusCode?: unknown } }).extensions?.statusCode
      : undefined;
  return typeof code === "number" ? code : 400;
}

function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

async function requestRaw(url: string, init: RequestInit = {}): Promise<AttemptResult> {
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
  let body: unknown = null;
  if (text) {
    try {
      body = JSON.parse(text);
    } catch {
      body = text;
    }
  }
  return { status: res.status, body, retryAfter: res.headers.get("Retry-After") };
}

async function withRetry<T>(
  step: string,
  retryOn: Set<number>,
  call: () => Promise<AttemptResult>
): Promise<T> {
  for (let attempt = 0; ; attempt++) {
    const result = await call();
    let status = result.status;
    if (status < 300) {
      status = graphqlErrorStatus(result.body) ?? status;
    }
    if (status < 300) {
      return result.body as T;
    }

    const retryable = retryOn.has(status) || (retryOn.has(500) && status >= 500);
    if (!retryable || attempt >= MAX_RETRIES) {
      throw new Error(`${step} failed (HTTP ${status}): ${preview(result.body)}`);
    }

    const retryAfter = result.retryAfter;
    let waitMs =
      retryAfter && /^\d+$/.test(retryAfter)
        ? Number(retryAfter) * 1000
        : Math.min(MAX_BACKOFF_MS, BASE_BACKOFF_MS * 2 ** attempt);
    waitMs += Math.floor(Math.random() * 500);
    await sleep(waitMs);
  }
}

async function requestJson<T>(
  url: string,
  init: RequestInit = {},
  retryOn?: Set<number>
): Promise<T> {
  const method = (init.method ?? "GET").toUpperCase();
  const policy = retryOn ?? (method === "GET" || method === "HEAD" ? RETRY_READ : RETRY_WRITE);
  return withRetry(`${method} ${url}`, policy, () => requestRaw(url, init));
}

async function postGraphql<T>(
  url: string,
  body: unknown,
  extraHeaders?: HeadersInit,
  retryOn: Set<number> = RETRY_READ
): Promise<T> {
  return withRetry(`POST ${url}`, retryOn, () =>
    requestRaw(url, {
      method: "POST",
      headers: extraHeaders,
      body: JSON.stringify(body),
    })
  );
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

  async invoke<T>(
    path: string,
    method: string,
    body?: unknown,
    retryOn?: Set<number>
  ): Promise<T> {
    const httpMethod = method.toUpperCase();
    const policy = retryOn ?? (httpMethod === "GET" ? RETRY_READ : RETRY_WRITE);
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
    const query = {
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
    };

    return withRetry(`${httpMethod} ${path}`, policy, async () => {
      const outer = await requestRaw(url.toString(), {
        method: "POST",
        body: JSON.stringify(query),
      });
      let outerStatus = outer.status;
      if (outerStatus < 300) {
        outerStatus = graphqlErrorStatus(outer.body) ?? outerStatus;
      }
      if (outerStatus >= 300) {
        return { ...outer, status: outerStatus };
      }

      const invocation = (
        outer.body as {
          data?: { invokeExtension?: unknown };
        }
      ).data?.invokeExtension;
      const invocationError = graphqlErrorStatus(invocation);
      if (invocation == null || invocationError) {
        return {
          status: invocationError ?? 500,
          body: invocation ?? outer.body,
          retryAfter: null,
        };
      }

      const response = (
        invocation as { response?: { body?: unknown } }
      ).response;
      let payload = parseMaybeJson(response?.body);
      if (payload && typeof payload === "object" && "payload" in payload) {
        payload = (payload as { payload?: unknown }).payload;
      }
      const payloadRecord =
        payload && typeof payload === "object"
          ? (payload as { status?: unknown; statusCode?: unknown; body?: unknown })
          : {};
      const innerStatus = Number(payloadRecord.status ?? payloadRecord.statusCode ?? 200);
      return {
        status: Number.isFinite(innerStatus) ? innerStatus : 200,
        body: parseMaybeJson(payloadRecord.body),
        retryAfter: null,
      };
    });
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

function snapshotProperties(source: EsSnapshotFields | undefined): Record<string, unknown> {
  if (!source) {
    return {
      query: "",
      syncDate: 0,
      handlersOver25Seconds: [],
      lastSyncSearchDuration: 0,
      rhsValuesExceeded: [],
      syncFilter: false,
      totalIssuesFetchedLastSync: 0,
    };
  }
  return {
    query: orNull(source.jqlQuery),
    syncDate: orNull(source.syncDate),
    handlersOver25Seconds: orNull(source.handlersOver25Seconds),
    lastSyncSearchDuration: orNull(source.lastSyncSearchDuration),
    rhsValuesExceeded: orNull(source.rhsValuesExceeded),
    syncFilter: orNull(source.syncFilter),
    totalIssuesFetchedLastSync: orNull(source.totalIssuesFetchedLastSync),
  };
}

function oldFilterFromJira(jira: JiraFilter, source: EsSnapshotFields | undefined): FilterSnapshot {
  return {
    filter: { jql: jira.jql ?? "", name: jira.name },
    properties: snapshotProperties(source),
  };
}

async function findSharedEsFilter(
  forge: ForgeEsClient,
  filterId: string
): Promise<SharedEsFilter | undefined> {
  let startAt = 0;
  for (;;) {
    const sharedPage = await forge.invoke<SharedFiltersPage>(
      `/sr-dispatcher/jira/token/shared-filters?startAt=${startAt}`,
      "GET"
    );
    const current = (sharedPage?.filters ?? []).find(
      (filter) => String(filter.filter?.id) === filterId
    );
    if (current) {
      return current;
    }
    const pageSize = Number(sharedPage?.page?.pageSize ?? 0);
    const total = Number(sharedPage?.page?.total ?? 0);
    if (!sharedPage?.page || sharedPage.page.isLast || pageSize <= 0 || startAt + pageSize >= total) {
      return undefined;
    }
    startAt += pageSize;
  }
}

async function loadOwnEsFilters(forge: ForgeEsClient): Promise<OwnEsFilter[]> {
  const ownEsFilters = await forge.invoke<unknown>(ES_FILTERS_PATH, "GET");
  if (!Array.isArray(ownEsFilters)) {
    throw new Error(
      `Expected a list of owned Enhanced Search filters, got: ${preview(ownEsFilters)}`
    );
  }
  return ownEsFilters as OwnEsFilter[];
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

export async function updateEnhancedSearchFilters(
  jiraBaseUrl: string,
  filters: FilterToUpdate[],
  dryRun: boolean,
  step: UpdateStep
): Promise<UpdateEnhancedSearchFiltersResult> {
  if (filters.length === 0) {
    throw new Error("No filters were provided to update.");
  }

  const baseUrl = normalizeJiraBaseUrl(jiraBaseUrl);
  const accountId = await getAccountId(baseUrl);
  const startedAt = Date.now();
  const forge = step === "apply" ? await ForgeEsClient.connect(baseUrl) : undefined;
  const ownEsFilters = forge ? await loadOwnEsFilters(forge) : [];
  const claimed: ClaimedFilter[] = [];
  const updated: string[] = [];
  const restored: string[] = [];
  const failed: string[] = [];
  const skippedForTime: string[] = [];
  const planned: unknown[] = [];

  for (let i = 0; i < filters.length; i++) {
    const filter = filters[i];
    if (!filter) {
      continue;
    }
    if (Date.now() - startedAt > TIME_BUDGET_MS) {
      skippedForTime.push(filter.filterId);
      continue;
    }
    if (i > 0) {
      await sleep(PAUSE_BETWEEN_FILTERS_MS);
    }

    try {
      const currentFilter = await getJiraFilter(baseUrl, filter.filterId);
      const currentOwnerAccountId = currentFilter.owner?.accountId;
      if (!currentOwnerAccountId) {
        throw new Error(`Filter ${filter.filterId} did not include an owner accountId.`);
      }

      if (step === "claim") {
        const alreadyOwned = currentOwnerAccountId === accountId;
        const claimedFilter = {
          filterId: filter.filterId,
          name: currentFilter.name,
          originalOwnerAccountId: currentOwnerAccountId,
          alreadyOwned,
        };
        if (dryRun) {
          planned.push({
            action: alreadyOwned ? "already-owned" : "claim",
            ...claimedFilter,
          });
        } else if (!alreadyOwned) {
          await setFilterOwner(baseUrl, filter.filterId, accountId);
        }
        claimed.push(claimedFilter);
        continue;
      }

      if (currentOwnerAccountId !== accountId) {
        throw new Error(
          `Filter ${filter.filterId} is owned by ${currentOwnerAccountId}. Run step "claim", ask the user for their filter sync interval (the default is 5 minutes; they can change it in ScriptRunner settings: https://docs.adaptavist.com/sr4jc/latest/get-started/settings/#filter-sync-interval-period), wait at least that long, then run "apply" with originalOwnerAccountId.`
        );
      }

      const originalOwnerAccountId = filter.originalOwnerAccountId ?? accountId;
      const ownEsFilter = ownEsFilters.find((item) => String(item.id) === filter.filterId);
      const sharedEsFilter = ownEsFilter
        ? undefined
        : await findSharedEsFilter(forge!, filter.filterId);
      const oldFilter = oldFilterFromJira(
        currentFilter,
        ownEsFilter ?? sharedEsFilter?.properties
      );
      const newEsFilterBody = {
        newFilter: {
          filter: {
            jql: PLACEHOLDER_FILTER_JQL,
            name: filter.name,
            groups: filter.groups,
            projects: await resolveProjectIds(baseUrl, filter.projectKeys),
            shareWithAll: filter.shareWithAll,
          },
          properties: {
            query: filter.esJql,
            syncDate: Date.now(),
            syncFilter: filter.syncFilter,
          },
        },
        oldFilter,
      };

      if (dryRun) {
        planned.push({ filterId: filter.filterId, ...newEsFilterBody });
        updated.push(filter.filterId);
        continue;
      }

      await forge!.invoke(
        `${ES_FILTERS_PATH}/${encodeURIComponent(filter.filterId)}`,
        "PUT",
        newEsFilterBody,
        RETRY_WRITE
      );
      updated.push(`${filter.filterId} "${filter.name}"`);

      if (originalOwnerAccountId !== accountId) {
        try {
          await setFilterOwner(baseUrl, filter.filterId, originalOwnerAccountId);
          restored.push(filter.filterId);
        } catch (error) {
          const message = error instanceof Error ? error.message : String(error);
          failed.push(
            `${filter.filterId}: updated, but restoring owner ${originalOwnerAccountId} failed: ${message}`
          );
        }
      }
    } catch (error) {
      const message = error instanceof Error ? error.message : String(error);
      failed.push(`${filter.filterId}: ${message}`);
    }
  }

  return {
    jiraBaseUrl: baseUrl,
    dryRun,
    step,
    claimed,
    updated,
    restored,
    failed,
    skippedForTime,
    ...(dryRun ? { planned } : {}),
    waitForSync: claimed.some((item) => !item.alreadyOwned),
  };
}

export async function createEnhancedSearchFilters(
  jiraBaseUrl: string,
  filters: FilterToCreate[],
  dryRun: boolean
): Promise<CreateEnhancedSearchFiltersResult> {
  if (filters.length === 0) {
    throw new Error("No filters were provided to create.");
  }

  const baseUrl = normalizeJiraBaseUrl(jiraBaseUrl);
  const accountId = await getAccountId(baseUrl);
  const startedAt = Date.now();
  const forge = await ForgeEsClient.connect(baseUrl);
  const created: string[] = [];
  const ownersChanged: string[] = [];
  const failed: string[] = [];
  const skippedForTime: string[] = [];
  const planned: unknown[] = [];

  for (let i = 0; i < filters.length; i++) {
    const filter = filters[i];
    if (!filter) {
      continue;
    }
    if (Date.now() - startedAt > TIME_BUDGET_MS) {
      skippedForTime.push(filter.name);
      continue;
    }
    if (i > 0) {
      await sleep(PAUSE_BETWEEN_FILTERS_MS);
    }

    try {
      const newEsFilterBody = {
        filter: {
          jql: PLACEHOLDER_FILTER_JQL,
          name: filter.name,
          groups: filter.groups,
          projects: await resolveProjectIds(baseUrl, filter.projectKeys),
          shareWithAll: filter.shareWithAll,
        },
        properties: {
          query: filter.esJql,
          syncDate: Date.now(),
          syncFilter: filter.syncFilter,
        },
      };

      const ownerAccountId = filter.ownerAccountId?.trim();
      const transferTo =
        ownerAccountId && ownerAccountId !== accountId ? ownerAccountId : undefined;

      if (dryRun) {
        planned.push(
          transferTo ? { create: newEsFilterBody, ownerAccountId: transferTo } : { create: newEsFilterBody }
        );
        created.push(filter.name);
        if (transferTo) {
          ownersChanged.push(`${filter.name} -> ${transferTo}`);
        }
        continue;
      }

      const jiraFilter = await forge.invoke<{ id?: string | number }>(
        ES_FILTERS_PATH,
        "POST",
        newEsFilterBody,
        RETRY_WRITE
      );
      const filterId = jiraFilter?.id != null ? String(jiraFilter.id) : undefined;
      created.push(`${filter.name} (ID ${filterId ?? "unknown"})`);
      if (transferTo) {
        if (!filterId) {
          failed.push(
            `${filter.name}: created, but the response had no filter id, so the owner was not changed.`
          );
        } else {
          try {
            await setFilterOwner(baseUrl, filterId, transferTo);
            ownersChanged.push(`${filter.name} (ID ${filterId}) -> ${transferTo}`);
          } catch (error) {
            const message = error instanceof Error ? error.message : String(error);
            failed.push(
              `${filter.name} (ID ${filterId}): created, but setting owner ${transferTo} failed: ${message}`
            );
          }
        }
      }
    } catch (error) {
      const message = error instanceof Error ? error.message : String(error);
      failed.push(`${filter.name}: ${message}`);
    }
  }

  return {
    jiraBaseUrl: baseUrl,
    dryRun,
    created,
    ownersChanged,
    failed,
    skippedForTime,
    ...(dryRun ? { planned } : {}),
    waitForSync: ownersChanged.length > 0,
  };
}

export async function deleteEnhancedSearchFilters(
  jiraBaseUrl: string,
  filterIds: string[],
  dryRun: boolean,
  step: DeleteStep
): Promise<DeleteEnhancedSearchFiltersResult> {
  const baseUrl = normalizeJiraBaseUrl(jiraBaseUrl);
  const ids = normalizeFilterIds(filterIds);
  const filters = await lookupFilters(baseUrl, ids);
  const notFound = ids.filter((id) => !filters.has(id));
  const accountId = await getAccountId(baseUrl);
  const hasEnhancedSearch = ids.some((id) => {
    const filter = filters.get(id);
    return filter !== undefined && isEsManaged(filter);
  });
  const forge =
    step === "delete" && hasEnhancedSearch ? await ForgeEsClient.connect(baseUrl) : undefined;
  const ownIds = new Set(
    (forge ? await loadOwnEsFilters(forge) : []).map((filter) => String(filter.id))
  );
  const startedAt = Date.now();
  const claimed: ClaimedFilter[] = [];
  const nativeFilters: DeletedFilter[] = [];
  const deletedJira: DeletedFilter[] = [];
  const deletedEnhancedSearch: DeletedFilter[] = [];
  const failed: string[] = [];
  const skippedForTime: string[] = [];
  const planned: NonNullable<DeleteEnhancedSearchFiltersResult["planned"]> = [];

  for (let i = 0; i < ids.length; i++) {
    const id = ids[i];
    if (!id || !filters.has(id)) {
      continue;
    }
    const filter = filters.get(id)!;
    if (Date.now() - startedAt > TIME_BUDGET_MS) {
      skippedForTime.push(id);
      continue;
    }
    if (
      planned.length +
        claimed.length +
        nativeFilters.length +
        deletedJira.length +
        deletedEnhancedSearch.length +
        failed.length >
      0
    ) {
      await sleep(PAUSE_BETWEEN_FILTERS_MS);
    }

    try {
      const ownerAccountId = filter.owner?.accountId;
      if (!ownerAccountId) {
        throw new Error(`Filter ${id} did not include an owner accountId.`);
      }
      const enhancedSearch = isEsManaged(filter);

      if (step === "claim") {
        if (!enhancedSearch) {
          nativeFilters.push(describeDeleted(filter));
          if (dryRun) {
            planned.push({ id, name: filter.name, action: "delete-jira" });
          }
          continue;
        }
        const alreadyOwned = ownerAccountId === accountId;
        const claimedFilter: ClaimedFilter = {
          filterId: id,
          name: filter.name,
          originalOwnerAccountId: ownerAccountId,
          alreadyOwned,
        };
        if (dryRun) {
          planned.push({
            id,
            name: filter.name,
            action: alreadyOwned ? "already-owned" : "claim",
            originalOwnerAccountId: ownerAccountId,
          });
        } else if (!alreadyOwned) {
          await setFilterOwner(baseUrl, id, accountId);
        }
        claimed.push(claimedFilter);
        continue;
      }

      if (!enhancedSearch) {
        if (dryRun) {
          planned.push({ id, name: filter.name, action: "delete-jira" });
        } else {
          await requestJson(`${baseUrl}/rest/api/3/filter/${encodeURIComponent(id)}`, {
            method: "DELETE",
          });
        }
        deletedJira.push(describeDeleted(filter));
        continue;
      }

      if (ownerAccountId !== accountId) {
        throw new Error(
          `Filter ${id} is owned by ${ownerAccountId}. Run step "claim", ask the user for their filter sync interval (the default is 5 minutes; they can change it in ScriptRunner settings: https://docs.adaptavist.com/sr4jc/latest/get-started/settings/#filter-sync-interval-period), wait at least that long, then run "delete". Do not change the owner back.`
        );
      }
      if (!ownIds.has(id)) {
        throw new Error(
          `Enhanced Search has not caught up for filter ${id}. It is not in the API user's own Enhanced Search filters yet. Ask the user for their filter sync interval. The default is 5 minutes. They can view or change it in ScriptRunner settings: https://docs.adaptavist.com/sr4jc/latest/get-started/settings/#filter-sync-interval-period. Wait at least that long, then run delete again. Do not change the owner back.`
        );
      }
      if (dryRun) {
        planned.push({ id, name: filter.name, action: "delete-enhanced-search" });
      } else {
        await forge!.invoke(
          `${ES_FILTERS_PATH}/${encodeURIComponent(id)}`,
          "DELETE",
          undefined,
          RETRY_WRITE
        );
      }
      deletedEnhancedSearch.push(describeDeleted(filter));
    } catch (error) {
      const message = error instanceof Error ? error.message : String(error);
      failed.push(`${id}: ${message}`);
    }
  }

  return {
    jiraBaseUrl: baseUrl,
    dryRun,
    step,
    claimed,
    nativeFilters,
    deletedEnhancedSearch,
    deletedJira,
    failed,
    skippedForTime,
    notFound,
    ...(dryRun ? { planned } : {}),
    waitForSync: claimed.some((item) => !item.alreadyOwned),
  };
}
