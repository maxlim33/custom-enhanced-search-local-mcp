import packageJson from "../package.json" with { type: "json" };
import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod";
import {
  createEnhancedSearchFilters,
  deleteEnhancedSearchFilters,
  updateEnhancedSearchFilters,
} from "./enhanced-search-client.js";

export function getServer(): McpServer {
  const server = new McpServer({
    name: "custom-enhanced-search-mcp",
    version: packageJson.version,
  });

  server.registerTool(
    "update_enhanced_search_filter",
    {
      title: "Update Enhanced Search filters",
      description:
        "Updates one or more filters through ScriptRunner for Jira Cloud Enhanced Search. Does not validate JQL. dryRun defaults to true. step \"claim\" only changes Jira ownership to the API user and returns each original owner. When waitForSync is true, ask the user to input their filter sync interval before apply. The default is 5 minutes. They can view or change it in ScriptRunner settings: https://docs.adaptavist.com/sr4jc/latest/get-started/settings/#filter-sync-interval-period. Wait at least the interval they give. step \"apply\" updates an Enhanced Search filter, or adds an existing native Jira filter to Enhanced Search. The previous Jira JQL and name are sent as oldFilter. If Enhanced Search has no record yet, empty sync properties are sent and the filter is still added. Then it restores originalOwnerAccountId when that is someone else. shareWithAll true ignores groups and projects. Pass jiraBaseUrl only after the user has explicitly confirmed that exact site.",
      annotations: {
        readOnlyHint: false,
        destructiveHint: false,
        idempotentHint: true,
        openWorldHint: true,
      },
      inputSchema: {
        jiraBaseUrl: z
          .string()
          .min(1)
          .describe(
            "Jira Cloud site the user confirmed, e.g. https://your-site.atlassian.net. Origin only, no path."
          ),
        dryRun: z
          .boolean()
          .default(true)
          .describe("When true, report what the step would do without changing filters. Set false only after the user accepts a dry run."),
        step: z
          .enum(["claim", "apply"])
          .describe(
            'claim transfers Jira ownership to the API user and does not edit the filter. apply updates an Enhanced Search filter, or adds an existing native Jira filter to Enhanced Search, then restores the original owner.'
          ),
        filters: z
          .array(
            z.object({
              filterId: z.string().min(1).describe("Jira filter ID to update, e.g. 13494"),
              name: z.string().min(1).describe("New name of the Jira filter"),
              esJql: z
                .string()
                .min(1)
                .describe(
                  'Desired Enhanced Search JQL, e.g. issueFunction in linkedIssuesOf("project = SHR")'
                ),
              groups: z
                .array(z.string().min(1))
                .default([])
                .describe("Jira group names to share the filter with. Pass [] to clear group shares."),
              projectKeys: z
                .array(z.string().min(1))
                .default([])
                .describe("Jira project keys to share the filter with, e.g. MLIM, SHR. Pass [] to clear project shares."),
              shareWithAll: z
                .boolean()
                .default(false)
                .describe("If true, share with all logged-in users and ignore groups and projects"),
              syncFilter: z
                .boolean()
                .default(true)
                .describe("When true, Enhanced Search keeps the Jira filter results in sync with the ES query"),
              originalOwnerAccountId: z
                .string()
                .min(1)
                .optional()
                .describe("Account id returned by claim. Required on apply when the original owner is not the API user."),
            })
          )
          .min(1)
          .describe("Filters to update. One entry per filter."),
      },
    },
    async ({ jiraBaseUrl, dryRun, step, filters }) => {
      try {
        const result = await updateEnhancedSearchFilters(
          jiraBaseUrl,
          filters,
          dryRun,
          step
        );
        return {
          content: [{ type: "text", text: JSON.stringify(result, null, 2) }],
        };
      } catch (error) {
        const message = error instanceof Error ? error.message : String(error);
        return {
          content: [{ type: "text", text: message }],
          isError: true,
        };
      }
    }
  );

  server.registerTool(
    "create_enhanced_search_filter",
    {
      title: "Create Enhanced Search filters",
      description:
        "Creates one or more ScriptRunner for Jira Cloud Enhanced Search filters. Does not validate JQL. The filter is always created as the API token account. ownerAccountId then changes the Jira owner to that account. Enhanced Search still lists the filter under the API user until the next filter sync. When waitForSync is true, tell the user the Jira owner is already the target account. The default sync interval is 5 minutes. They can view or change it in ScriptRunner settings: https://docs.adaptavist.com/sr4jc/latest/get-started/settings/#filter-sync-interval-period. Ask them for their interval when you say how long to wait. dryRun defaults to true and returns the requests it would send. A real run retries rate limits only, pauses between filters, stops after three minutes, and reports each filter as created, failed, or skipped. shareWithAll true ignores groups and projects. Pass jiraBaseUrl only after the user has explicitly confirmed that exact site.",
      annotations: {
        readOnlyHint: false,
        destructiveHint: false,
        idempotentHint: false,
        openWorldHint: true,
      },
      inputSchema: {
        jiraBaseUrl: z
          .string()
          .min(1)
          .describe(
            "Jira Cloud site the user confirmed, e.g. https://your-site.atlassian.net. Origin only, no path."
          ),
        dryRun: z
          .boolean()
          .default(true)
          .describe("When true, return the create requests without sending them. Set false only after the user accepts a dry run."),
        filters: z
          .array(
            z.object({
              name: z.string().min(1).describe("Name of the new Jira filter"),
              esJql: z
                .string()
                .min(1)
                .describe(
                  'Enhanced Search JQL, e.g. issueFunction in linkedIssuesOf("project = SHR")'
                ),
              groups: z
                .array(z.string().min(1))
                .default([])
                .describe("Jira group names to share the filter with"),
              projectKeys: z
                .array(z.string().min(1))
                .default([])
                .describe("Jira project keys to share the filter with, e.g. MLIM, SHR"),
              shareWithAll: z
                .boolean()
                .default(false)
                .describe("If true, share with all logged-in users and ignore groups and projects"),
              syncFilter: z
                .boolean()
                .default(true)
                .describe("When true, Enhanced Search keeps the Jira filter results in sync with the ES query"),
              ownerAccountId: z
                .string()
                .min(1)
                .optional()
                .describe(
                  "Atlassian account id that should own the filter. Omit it to leave the filter with the API token account. The filter is created first, then the Jira owner is changed."
                ),
            })
          )
          .min(1)
          .describe("Filters to create. One entry per filter."),
      },
    },
    async ({ jiraBaseUrl, dryRun, filters }) => {
      try {
        const result = await createEnhancedSearchFilters(jiraBaseUrl, filters, dryRun);
        return {
          content: [{ type: "text", text: JSON.stringify(result, null, 2) }],
        };
      } catch (error) {
        const message = error instanceof Error ? error.message : String(error);
        return {
          content: [{ type: "text", text: message }],
          isError: true,
        };
      }
    }
  );

  server.registerTool(
    "delete_enhanced_search_filters",
    {
      title: "Delete Enhanced Search filters",
      description:
        "Deletes one or more filters. dryRun defaults to true. step \"claim\" changes Jira ownership of Enhanced Search filters to the API user and does not delete them or restore the previous owner. Native Jira filters do not need a claim. When waitForSync is true, ask the user to input their filter sync interval before step \"delete\". The default is 5 minutes. They can view or change it in ScriptRunner settings: https://docs.adaptavist.com/sr4jc/latest/get-started/settings/#filter-sync-interval-period. step \"delete\" removes a caught-up Enhanced Search filter through the Forge app and does not change the owner back. It deletes any other visible filter with the Jira filter API and does not change that filter's owner. Missing ids are returned in notFound. A real run pauses between filters, stops after three minutes, and reports each id as deleted, failed, or skipped. Deletes retry HTTP 429 only. Pass jiraBaseUrl only after the user has explicitly confirmed that exact site.",
      annotations: {
        readOnlyHint: false,
        destructiveHint: true,
        idempotentHint: false,
        openWorldHint: true,
      },
      inputSchema: {
        jiraBaseUrl: z
          .string()
          .min(1)
          .describe(
            "Jira Cloud site the user confirmed, e.g. https://your-site.atlassian.net. Origin only, no path."
          ),
        dryRun: z
          .boolean()
          .default(true)
          .describe("When true, report the step without changing filters. Set false only after the user accepts a dry run."),
        step: z
          .enum(["claim", "delete"])
          .describe(
            'claim transfers Enhanced Search filters to the API user and does not delete them. delete removes Enhanced Search filters after Enhanced Search has caught up, and deletes native Jira filters without an owner change. Ownership is not restored.'
          ),
        filterIds: z
          .array(z.string().min(1))
          .min(1)
          .describe('Jira filter IDs to delete, e.g. ["14516", "14515"]'),
      },
    },
    async ({ jiraBaseUrl, dryRun, step, filterIds }) => {
      try {
        const result = await deleteEnhancedSearchFilters(jiraBaseUrl, filterIds, dryRun, step);
        return {
          content: [{ type: "text", text: JSON.stringify(result, null, 2) }],
        };
      } catch (error) {
        const message = error instanceof Error ? error.message : String(error);
        return {
          content: [{ type: "text", text: message }],
          isError: true,
        };
      }
    }
  );

  return server;
}
