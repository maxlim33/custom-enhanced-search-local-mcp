import packageJson from "../package.json" with { type: "json" };
import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod";
import {
  createEnhancedSearchFilter,
  deleteEnhancedSearchFilters,
  updateEnhancedSearchFilter,
} from "./enhanced-search-client.js";

export function getServer(): McpServer {
  const server = new McpServer({
    name: "custom-enhanced-search-mcp",
    version: packageJson.version,
  });

  server.registerTool(
    "update_enhanced_search_filter",
    {
      title: "Update Enhanced Search filter",
      description:
        "Replaces an Enhanced Search filter's query, name, group and project sharing, share-with-all flag, and sync setting through the Forge app. Pass jiraBaseUrl only after the user has explicitly confirmed that exact site. Omitted groups, projects, shareWithAll, and syncFilter clear sharing and turn sync off. Temporarily takes ownership when the API user does not own the filter, then restores the original owner.",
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
        filterId: z
          .string()
          .min(1)
          .describe("Jira filter ID to update, e.g. 13494"),
        jql: z
          .string()
          .min(1)
          .describe(
            'Desired Enhanced Search JQL, e.g. issueFunction in linkedIssuesOf("project = MLIM") and status != "Resolved"'
          ),
        filterName: z.string().min(1).describe("New name of the Jira filter"),
        groupNames: z
          .array(z.string().min(1))
          .default([])
          .describe("Jira group names to share the filter with. Replaces existing group shares."),
        projectKeys: z
          .array(z.string().min(1))
          .default([])
          .describe("Jira project keys to share the filter with, e.g. MLIM, SHR. Replaces existing project shares."),
        shareWithAll: z
          .boolean()
          .default(false)
          .describe("If true, share with all logged-in users and override groups/projects"),
        syncFilter: z
          .boolean()
          .default(false)
          .describe("Whether Enhanced Search should keep the filter in sync"),
      },
    },
    async ({
      jiraBaseUrl,
      filterId,
      jql,
      filterName,
      groupNames,
      projectKeys,
      shareWithAll,
      syncFilter,
    }) => {
      try {
        const result = await updateEnhancedSearchFilter(jiraBaseUrl, filterId, {
          jql,
          filterName,
          groupNames,
          projectKeys,
          shareWithAll,
          syncFilter,
        });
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
      title: "Create Enhanced Search filter",
      description:
        "Creates a ScriptRunner Enhanced Search filter through the Forge app. Pass jiraBaseUrl only after the user has explicitly confirmed that exact site. Resolves project keys to IDs, then creates the filter with group/project sharing (or share-with-all). The Enhanced Search JQL is stored in properties.query; the Jira filter JQL is a placeholder.",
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
        jql: z
          .string()
          .min(1)
          .describe(
            'Enhanced Search JQL, e.g. issueFunction in linkedIssuesOf("project = SHR")'
          ),
        filterName: z.string().min(1).describe("Name of the new Jira filter"),
        groupNames: z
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
          .describe("If true, share with all logged-in users and override groups/projects"),
        syncFilter: z
          .boolean()
          .default(false)
          .describe("Whether Enhanced Search should keep the filter in sync"),
      },
    },
    async ({ jiraBaseUrl, jql, filterName, groupNames, projectKeys, shareWithAll, syncFilter }) => {
      try {
        const result = await createEnhancedSearchFilter(jiraBaseUrl, {
          jql,
          filterName,
          groupNames,
          projectKeys,
          shareWithAll,
          syncFilter,
        });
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
        "Deletes filters on a Jira Cloud site. Pass jiraBaseUrl only after the user has explicitly confirmed that exact site. Filters whose description starts with \"Filter managed by Enhanced Search\" or \"Filter managed by ScriptRunner\" are deleted through the Enhanced Search Forge endpoint. Any other visible filter is deleted with the Jira filter API. IDs that are missing or not visible to the API user are returned in notFound and skipped.",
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
        filterIds: z
          .array(z.string().min(1))
          .min(1)
          .describe('Jira filter IDs to delete, e.g. ["14516", "14515"]'),
      },
    },
    async ({ jiraBaseUrl, filterIds }) => {
      try {
        const result = await deleteEnhancedSearchFilters(jiraBaseUrl, filterIds);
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
