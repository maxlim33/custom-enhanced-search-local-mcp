# Custom Enhanced Search MCP

The next Enhanced Search release runs issue functions in native Jira search. Those filters are ordinary Jira filters, so the standard Jira APIs can create, update, and delete them. This MCP is no longer needed once that version is available.

Until then, migrating ScriptRunner for Jira Data Center JQL filters to Cloud means recreating them as [Enhanced Search](https://docs.adaptavist.com/sr4jc/latest/features/scriptrunner-enhanced-search/) filters, which the Jira filter API cannot manage. This server covers that gap. Claude starts it as a local stdio server and talks to the Forge Enhanced Search app as the API user in the config.

This repository was created with AI. Use it carefully. It is a starting point, and it is outside the [Adaptavist product support SLA](https://www.theadaptavistgroup.com/policy/product-support-sla). The proof-of-concept scripts in [`poc/`](poc/) are the source of truth for the Forge request bodies:

- [`poc/createEsFilter.groovy`](poc/createEsFilter.groovy)
- [`poc/updateEsFilter.groovy`](poc/updateEsFilter.groovy)
- [`poc/deleteEsFilters.groovy`](poc/deleteEsFilters.groovy)

Create, update, and delete in this server also follow a later review of those scripts. Each tool defaults to a dry run, pauses one second between filters, stops after three minutes, reports each filter as done, failed, or skipped, and retries writes on HTTP 429 only. Update is two steps, `claim` then `apply`, because changing the owner and editing the filter in one call can run before Enhanced Search syncs. Delete of an Enhanced Search filter is two steps, `claim` then `delete`, and the previous owner is not restored. A native Jira filter is deleted without an owner change. `poc/updateEsFilter.groovy` takes every filter in one list and uses the same claim-then-apply flow, dry run, pause, time budget, and per-filter summary. `poc/deleteEsFilters.groovy` uses the two-step delete.

The Jira site is not stored in the server config. Each tool takes `jiraBaseUrl`, and Claude confirms that URL with you before it changes anything.

## Quick start

You need Node.js, a Jira Cloud site with ScriptRunner for Jira Cloud installed, and an API token for a user who can manage the filters you want to change.

```bash
npm install
npm run build
```

`dist/` is not committed, so build before Claude starts the server. After you change this project, run `npm run build` again and restart Claude.

Create the API token from an account that can create the filters and change their owner. New filters are created as that account. Set `ownerAccountId` when someone else should own them. [Create an Atlassian API token](https://id.atlassian.com/manage-profile/security/api-tokens).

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

Each tool takes `jiraBaseUrl`. Pass the site origin only, such as `https://your-site.atlassian.net`, after you have confirmed that exact site. A path, query string, or credentials in the URL are rejected. `https://your-site.atlassian.net/jira` fails.

## Enhanced Search filters and Jira filters

Each Enhanced Search filter has a corresponding native Jira filter. Enhanced Search stores the advanced query, evaluates it, and writes a normal Jira JQL query onto that native filter. The [technical background](https://docs.adaptavist.com/sr4jc/latest/features/scriptrunner-enhanced-search/scriptrunner-enhanced-search-technical-background/) describes how those queries are turned into a Jira search.

This MCP does not write the Enhanced Search JQL onto the native filter. Create and update set that filter's JQL to the temporary query `created > 3000-12-12` and keep the Enhanced Search query alongside it. On the next sync, Enhanced Search runs the saved query and updates the native filter.

How soon that sync runs is the [filter sync interval period](https://docs.adaptavist.com/sr4jc/latest/get-started/settings/#filter-sync-interval-period). The default is five minutes, and the longest interval is one hour. That interval applies to filters that are set to sync. A filter created with `syncFilter` left off keeps `created > 3000-12-12` until it is synced.

## Tools

Ask Claude in normal language. It should confirm the site, then call one of these tools.

### `create_enhanced_search_filter`

Creates one or more Enhanced Search filters in one call. Enhanced Search creates each filter as the API token account, so that account must be allowed to create it. Set `ownerAccountId` to hand the Jira owner to someone else after the create. Enhanced Search still lists that filter under the API user until the next [filter sync](https://docs.adaptavist.com/sr4jc/latest/get-started/settings/#filter-sync-interval-period). The default interval is 5 minutes. It works with ScriptRunner for Jira Cloud. It does not check that the JQL is valid.

`dryRun` defaults to `true`. The first call lists what it would create, including any owner change. A second call with `dryRun` false creates the filters. The result lists each filter as created, failed, or skipped, and lists owner changes in `ownersChanged`. When `waitForSync` is true, the Jira owner is already the target account and Enhanced Search catches up on the next sync. Creates and owner changes are retried only when Jira returns HTTP 429, because a server error on create can mean the filter was created already. The tool pauses one second between filters and stops starting new ones after three minutes.

| Argument | Required | Meaning |
| --- | --- | --- |
| `jiraBaseUrl` | yes | Confirmed Jira Cloud site, such as `https://your-site.atlassian.net`. |
| `dryRun` | no | When `true`, return the create requests without sending them. Default `true`. |
| `filters` | yes | One object per filter. |
| `filters[].name` | yes | Name of the new Jira filter. |
| `filters[].esJql` | yes | Enhanced Search JQL, for example `issueFunction in linkedIssuesOf("project = SHR")`. |
| `filters[].groups` | no | Jira group names to share with. Default `[]`. |
| `filters[].projectKeys` | no | Project keys to share with, such as `MLIM`. They are resolved to project ids. Default `[]`. |
| `filters[].shareWithAll` | no | When `true`, share with all logged-in users and ignore groups and projects. Default `false`. |
| `filters[].syncFilter` | no | When `true`, Enhanced Search keeps the Jira filter results in sync. Default `true`. |
| `filters[].ownerAccountId` | no | Account id that should own the filter. Omit it to leave the API user as the owner. |

Example: "On https://acme.atlassian.net, dry-run an Enhanced Search filter named Escalations, shared with the MLIM project, JQL `issueFunction in linkedIssuesOf("project = SHR")`, with sync on, owned by account id 5b10a2844c20165700ede21g."

### `update_enhanced_search_filter`

Updates one or more Enhanced Search filters. It does not check that the JQL is valid. `dryRun` defaults to `true`. The same batch rules as create apply: pause between filters, stop after three minutes, and report each filter as updated, failed, or skipped. Writes retry HTTP 429 only.

Jira only lets the owner edit a filter. Enhanced Search moves a filter's details to a new owner on its background sync. The default filter sync interval is 5 minutes. A site can use a longer interval, up to one hour, and that interval applies to filters that are set to sync. Changing the owner and editing the filter in one call can run before that sync, so the filter may briefly keep its old query and settings such as sync can be reset. Use two steps instead:

1. `step: "claim"` makes the API user the Jira owner and returns each `originalOwnerAccountId`. It does not edit the filter. When `waitForSync` is true, Claude asks you for your filter sync interval before it continues. The default is 5 minutes. You can view or change it in [ScriptRunner settings](https://docs.adaptavist.com/sr4jc/latest/get-started/settings/#filter-sync-interval-period). Wait at least the interval you give. During that wait the original owners cannot edit those filters.
2. `step: "apply"` updates an Enhanced Search filter, or adds an existing native Jira filter to Enhanced Search. The previous Jira JQL and name are sent as the old filter. If Enhanced Search has no record for that id, the sync properties are empty and the filter is still added. Pass `originalOwnerAccountId` from the claim result. After the update, the tool gives the filter back to that owner.

| Argument | Required | Meaning |
| --- | --- | --- |
| `jiraBaseUrl` | yes | Confirmed Jira Cloud site. |
| `dryRun` | no | When `true`, report the step without changing filters. Default `true`. |
| `step` | yes | `claim` or `apply`. |
| `filters` | yes | One object per filter. |
| `filters[].filterId` | yes | Jira filter id, such as `13494`. |
| `filters[].name` | yes | New name of the Jira filter. |
| `filters[].esJql` | yes | New Enhanced Search JQL. |
| `filters[].groups` | no | Jira group names to share with. Default `[]`. |
| `filters[].projectKeys` | no | Project keys to share with. Default `[]`. |
| `filters[].shareWithAll` | no | When `true`, share with all logged-in users and ignore groups and projects. Default `false`. |
| `filters[].syncFilter` | no | When `true`, keep the Jira filter results in sync. Default `true`. |
| `filters[].originalOwnerAccountId` | on apply | Account id from the claim result. Omit it when the API user already owned the filter. |

Example: "On https://acme.atlassian.net, claim filter 14460, then after the sync apply the name Escalations, JQL `issueFunction in linkedIssuesOf("project = SHR")`, share it with MLIM, and leave sync on."

### `delete_enhanced_search_filters`

Deletes one or more filters. `dryRun` defaults to `true`. A real run uses the same pause, three-minute budget, per-filter errors, and HTTP 429 retries as create.

A filter is treated as Enhanced Search when its description starts with `Filter managed by Enhanced Search` or `Filter managed by ScriptRunner`. Deleting one of those through the Enhanced Search app follows the same two steps as update, and the previous owner is not restored:

1. `step: "claim"` makes the API user the Jira owner. It does not delete the filter. When `waitForSync` is true, Claude asks you for your filter sync interval before it continues. The default is 5 minutes. You can view or change it in [ScriptRunner settings](https://docs.adaptavist.com/sr4jc/latest/get-started/settings/#filter-sync-interval-period). During that wait the original owners cannot edit those filters.
2. `step: "delete"` removes the filter only after Enhanced Search lists it as owned by the API user.

A native Jira filter does not need a claim. `step: "delete"` removes it with the Jira filter API and does not change its owner. Ids that are missing or hidden are returned in `notFound`.

| Argument | Required | Meaning |
| --- | --- | --- |
| `jiraBaseUrl` | yes | Confirmed Jira Cloud site. |
| `dryRun` | no | When `true`, report the step without changing filters. Default `true`. |
| `step` | yes | `claim` or `delete`. |
| `filterIds` | yes | Ids to delete, such as `["14516", "14515"]`. |

Example: "On https://acme.atlassian.net, claim Enhanced Search filters 14516 and 14515, then after the sync delete them."

## Next steps

The tools assume the values they are given are accurate and that the Enhanced Search call will succeed. A request is treated as done when Jira and Forge accept it. These checks are still open:

- Leave JQL validation to the caller. Create and update send the query they are given.
- `claim` does not check that Enhanced Search has caught up. `apply` reads the owned list, then filters shared with the API user. A native Jira filter is in neither list. Its old Jira JQL and name are sent, the Enhanced Search properties are empty, and the filter is added to Enhanced Search. The tool does not read the filter sync interval from the ScriptRunner settings page. Claude asks the user for it. The default is 5 minutes.
- Look up each group name before sending it. A missing or mistyped group is forwarded as-is. Project keys are the only share target that is resolved first.
- Confirm the filter is an Enhanced Search filter before claiming it. Claim changes the Jira owner without reading the Enhanced Search filter list. Delete treats every other visible filter as a normal Jira filter and deletes it with the Jira API.
- Read the filter back after create and update. Compare the name, Enhanced Search query, shares, and sync flag with what was sent, and fail when they differ.
- Keep the fields these tools do not accept. Update does not read or write the filter description or edit permissions.
- Check that the API user can change the filter owner and can share with the given projects and groups before the call changes anything.
- Reads retry HTTP 429 and 5xx. Creates, updates, and deletes retry HTTP 429 only. A server error on create can mean the filter already exists, so confirm a failed create before running it again.
- After a synced create or update, confirm the native Jira filter no longer uses `created > 3000-12-12`. The tool does not wait for the [filter sync interval](https://docs.adaptavist.com/sr4jc/latest/get-started/settings/#filter-sync-interval-period) or read the native JQL again.

## Contact

This repository is a custom tool. Help setting it up, and support for it, are outside the [Adaptavist product support SLA](https://www.theadaptavistgroup.com/policy/product-support-sla).

The calls below are for feedback on this tool, and for interest in the early access program for the next Enhanced Search:

- Me (Eastern Time): [ScriptRunner meetup with Max](https://hub.adaptavist.com/meetings/maxlim/scriptrunner-meetup-with-max)
- Every timezone: [ScriptRunner customer success team](https://www.scriptrunnerhq.com/locker/customer-success-team)
