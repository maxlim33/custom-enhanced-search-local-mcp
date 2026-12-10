# Custom Enhanced Search MCP

The next Enhanced Search release runs issue functions in native Jira search. Those filters are ordinary Jira filters, so the standard Jira APIs can create, update, and delete them. This MCP is no longer needed once that version is available.

Until then, migrating ScriptRunner for Jira Data Center JQL filters to Cloud means recreating them as [Enhanced Search](https://docs.adaptavist.com/sr4jc/latest/features/scriptrunner-enhanced-search/) filters, which the Jira filter API cannot manage. This server covers that gap. Claude starts it as a local stdio server and talks to the Forge Enhanced Search app as the API user in the config.

This repository was created with AI. Use it carefully. It is a starting point, and it is outside the [Adaptavist product support SLA](https://www.theadaptavistgroup.com/policy/product-support-sla). The source of truth for create, update, and delete is the proof-of-concept scripts in [`poc/`](poc/):

- [`poc/createEsFilter.groovy`](poc/createEsFilter.groovy)
- [`poc/updateEsFilter.groovy`](poc/updateEsFilter.groovy)
- [`poc/deleteEsFilters.groovy`](poc/deleteEsFilters.groovy)

When the TypeScript tools and those scripts disagree, follow the Groovy files.

The Jira site is not stored in the server config. Each tool takes `jiraBaseUrl`, and Claude confirms that URL with you before it changes anything.

## Quick start

You need Node.js, a Jira Cloud site with ScriptRunner for Jira Cloud installed, and an API token for a user who can manage the filters you want to change.

```bash
npm install
npm run build
```

`dist/` is not committed, so build before Claude starts the server. After you change this project, run `npm run build` again and restart Claude.

Create the API token from the account that should own new filters and that can see the filters you update or delete. [Create an Atlassian API token](https://id.atlassian.com/manage-profile/security/api-tokens).

## Add it to Claude

Claude Desktop does not inherit your shell `PATH`, so the config uses an absolute path to `node` and to the built server. Copy [`claude-mcp.example.json`](claude-mcp.example.json), replace the email and token, and point `command` and `args` at your machine. On this Mac those paths are `/opt/homebrew/bin/node` and this repo's `dist/stdio.js`.

```json
{
  "mcpServers": {
    "custom-enhanced-search": {
      "type": "stdio",
      "command": "node",
      "args": [
        "/absolute/path/to/custom-enhanced-search-mcp/dist/stdio.js"
      ],
      "env": {
        "ATLASSIAN_EMAIL": "your-atlassian-email@example.com",
        "ATLASSIAN_API_TOKEN": "your-atlassian-api-token"
      }
    }
  }
}
```

| Variable | Purpose |
| --- | --- |
| `ATLASSIAN_EMAIL` | Atlassian account email for the API token. |
| `ATLASSIAN_API_TOKEN` | API token for that account. |

On macOS, merge the `custom-enhanced-search` entry into `~/Library/Application Support/Claude/claude_desktop_config.json` under `mcpServers`. Leave any other servers in that object. Quit Claude completely and open it again.

The same block works as a Claude Code project config (`.mcp.json`) or user config. Claude injects `env` when it starts the process. It does not read a `.env` file.

## Confirm the Jira site

Install the skill at [`.claude/skills/enhanced-search-filters`](.claude/skills/enhanced-search-filters/SKILL.md) so Claude asks you to confirm the site before it creates, updates, or deletes filters.

Copy that folder to `~/.claude/skills/enhanced-search-filters/`. Claude then follows this sequence:

1. Ask for the Jira Cloud site if you have not already given it, for example `https://your-site.atlassian.net`.
2. Repeat that exact URL and wait until you confirm it.
3. Call the tool with that URL as `jiraBaseUrl`.

A confirmation lasts for the rest of the conversation while the URL stays the same. A different site needs a new confirmation.

The tools also reject a URL that is not an `https` site origin. `https://your-site.atlassian.net/jira` and a URL with a query string both fail.

## Enhanced Search filters and Jira filters

Each Enhanced Search filter has a corresponding native Jira filter. Enhanced Search stores the advanced query, evaluates it, and writes a normal Jira JQL query onto that native filter. The [technical background](https://docs.adaptavist.com/sr4jc/latest/features/scriptrunner-enhanced-search/scriptrunner-enhanced-search-technical-background/) describes how those queries are turned into a Jira search.

This MCP does not write the Enhanced Search JQL onto the native filter. Create and update set that filter's JQL to the temporary query `created > 3000-12-12` and keep the Enhanced Search query alongside it. On the next sync, Enhanced Search runs the saved query and updates the native filter.

How soon that sync runs is the [filter sync interval period](https://docs.adaptavist.com/sr4jc/latest/get-started/settings/#filter-sync-interval-period). The default is five minutes, and the longest interval is one hour. That interval applies to filters that are set to sync. A filter created with `syncFilter` left off keeps `created > 3000-12-12` until it is synced.

## Tools

Ask Claude in normal language. It should confirm the site, then call one of these tools.

### `create_enhanced_search_filter`

Creates one Enhanced Search filter.

| Argument | Required | Meaning |
| --- | --- | --- |
| `jiraBaseUrl` | yes | Confirmed Jira Cloud site, such as `https://your-site.atlassian.net`. |
| `jql` | yes | Enhanced Search JQL, for example `issueFunction in linkedIssuesOf("project = SHR")`. |
| `filterName` | yes | Name of the new Jira filter. |
| `groupNames` | no | Jira group names to share with. Default `[]`. |
| `projectKeys` | no | Project keys to share with, such as `MLIM`. They are resolved to project ids. Default `[]`. |
| `shareWithAll` | no | When `true`, share with all logged-in users. This overrides groups and projects. Default `false`. |
| `syncFilter` | no | When `true`, Enhanced Search keeps the filter in sync. Default `false`. |

Example: "On https://acme.atlassian.net, create an Enhanced Search filter named Escalations shared with the MLIM project. JQL is `issueFunction in linkedIssuesOf("project = SHR")`. Do not sync it."

### `update_enhanced_search_filter`

Replaces the Enhanced Search query, filter name, sharing, and sync setting on an existing filter. Groups, projects, and share-with-all are sent together, so a call that leaves them out clears that sharing.

| Argument | Required | Meaning |
| --- | --- | --- |
| `jiraBaseUrl` | yes | Confirmed Jira Cloud site. |
| `filterId` | yes | Jira filter id, such as `13494`. |
| `jql` | yes | New Enhanced Search JQL. |
| `filterName` | yes | New name of the Jira filter. |
| `groupNames` | no | Jira group names to share with. Default `[]`, which clears group shares. |
| `projectKeys` | no | Project keys to share with, such as `MLIM`. They are resolved to project ids. Default `[]`, which clears project shares. |
| `shareWithAll` | no | When `true`, share with all logged-in users. This overrides groups and projects. Default `false`. |
| `syncFilter` | no | When `true`, Enhanced Search keeps the filter in sync. Default `false`. |

When the API user does not own the filter, the tool transfers ownership for the update, then restores the original owner. Owned filters are read from your Enhanced Search filters. Filters owned by someone else are read from filters shared with you.

Example: "On https://acme.atlassian.net, rename Enhanced Search filter 14460 to Escalations, set its JQL to `issueFunction in linkedIssuesOf("project = SHR")`, share it with the MLIM project, and turn sync off."

### `delete_enhanced_search_filters`

Deletes one or more filters by Jira id.

| Argument | Required | Meaning |
| --- | --- | --- |
| `jiraBaseUrl` | yes | Confirmed Jira Cloud site. |
| `filterIds` | yes | Ids to delete, such as `["14516", "14515"]`. |

A filter is treated as Enhanced Search when its description starts with `Filter managed by Enhanced Search` or `Filter managed by ScriptRunner`. Those are deleted through the Enhanced Search app. Any other filter the API user can see is deleted with the Jira filter API. Ids that are missing or hidden are returned in `notFound` and left in place.

Example: "Delete Enhanced Search filters 14516 and 14515 on https://acme.atlassian.net."

## Next steps

The tools assume the values they are given are accurate and that the Enhanced Search call will succeed. A request is treated as done when Jira and Forge accept it. These checks are still open:

- Validate the Enhanced Search JQL before create or update, and return the clause or function that the app cannot parse.
- Look up each group name before sending it. A missing or mistyped group is forwarded as-is. Project keys are the only share target that is resolved first.
- Confirm the filter is an Enhanced Search filter before changing it. Update can transfer ownership before it finds the filter in the owned or shared lists. Delete treats every other visible filter as a normal Jira filter and deletes it with the Jira API.
- Read the filter back after create and update. Compare the name, Enhanced Search query, shares, and sync flag with what was sent, and fail when they differ.
- Keep the fields these tools do not accept. Update does not read or write the filter description or edit permissions.
- Stop a delete batch on the first failure. Filters earlier in the list are already deleted, and nothing is rolled back.
- Check that the API user can change the filter owner and can share with the given projects and groups before the call changes anything.
- Treat an error inside a Forge `200` response as a failure. Only an HTTP error or a Forge status of 400 or higher is rejected today.
- After a synced create or update, confirm the native Jira filter no longer uses `created > 3000-12-12`. The tool does not wait for the [filter sync interval](https://docs.adaptavist.com/sr4jc/latest/get-started/settings/#filter-sync-interval-period) or read the native JQL again.

## Contact

This repository is a custom tool. Help setting it up, and support for it, are outside the [Adaptavist product support SLA](https://www.theadaptavistgroup.com/policy/product-support-sla).

The calls below are for feedback on this tool, and for interest in the early access program for the next Enhanced Search:

- Me (Eastern Time): [ScriptRunner meetup with Max](https://hub.adaptavist.com/meetings/maxlim/scriptrunner-meetup-with-max)
- Every timezone: [ScriptRunner customer success team](https://www.scriptrunnerhq.com/locker/customer-success-team)
