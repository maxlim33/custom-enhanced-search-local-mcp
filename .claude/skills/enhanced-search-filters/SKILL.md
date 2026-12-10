---
name: enhanced-search-filters
description: Use when creating, updating, or deleting ScriptRunner Enhanced Search filters or Jira filters with the custom-enhanced-search MCP. Confirm the Jira site URL with the user before any create, update, or delete.
---

# Enhanced Search filters

The Jira site is not configured on the MCP server. Every create, update, and delete needs the site the user confirms in this conversation.

Before calling `create_enhanced_search_filter`, `update_enhanced_search_filter`, or `delete_enhanced_search_filters`:

1. Get the Jira Cloud site URL from the user if this conversation does not already contain one. It looks like `https://your-site.atlassian.net`.
2. Repeat that exact URL and ask them to confirm it is the site to change.
3. Wait for an explicit yes. Do not call a tool before that confirmation.
4. Pass the confirmed URL as `jiraBaseUrl`. Use the origin only, with no path, query, or credentials.

Create takes a list of filters and does not check that their JQL is valid. Ask the user to confirm the queries before a real run. Call `create_enhanced_search_filter` with `dryRun: true` first, show the planned requests, and set `dryRun` to false only after the user accepts that result. New filters are owned by the API token account. `syncFilter` defaults to true. `shareWithAll: true` ignores groups and projects.

Update and delete follow the same rules: dry run first, no JQL check, show the summary, and make the real call only after the user accepts it.

For filters the API user does not own, dry-run `update_enhanced_search_filter` with `step: "claim"` first. Set `dryRun` to false for that claim only after the user accepts it. Do not claim and apply in the same turn.

When that real claim returns `waitForSync: true`, stop and ask the user to input their filter sync interval before any `apply` call. Tell them the default is 5 minutes, and that they can view or change it in ScriptRunner settings: https://docs.adaptavist.com/sr4jc/latest/get-started/settings/#filter-sync-interval-period. Wait at least the interval they give. If they do not know it, wait 5 minutes and say that 5 minutes is the default. During that wait the original owners cannot edit those filters.

Then dry-run `step: "apply"`, and after they accept it call apply with `dryRun: false`. Pass each `originalOwnerAccountId` from the claim result, together with `name`, `esJql`, `groups`, `projectKeys`, `shareWithAll`, and `syncFilter`. If apply says Enhanced Search has not caught up, ask for the interval again, wait at least that long, and retry apply. Do not edit the filter another way in the meantime.

Delete uses `step: "claim"` and `step: "delete"`. Dry-run the step first, show the summary, and set `dryRun` to false only after the user accepts it.

`claim` changes the Jira owner of Enhanced Search filters to the API user. It does not delete them, and it does not give them back. Native Jira filters are reported in `nativeFilters` and are left unchanged. When a real claim returns `waitForSync: true`, stop and ask the user to input their filter sync interval before any `delete` call. Tell them the default is 5 minutes, and that they can view or change it in ScriptRunner settings: https://docs.adaptavist.com/sr4jc/latest/get-started/settings/#filter-sync-interval-period. Wait at least the interval they give. If they do not know it, wait 5 minutes and say that 5 minutes is the default. During that wait the original owners cannot edit those filters.

Then dry-run `step: "delete"`, and after they accept it call delete with `dryRun: false`. That step deletes a caught-up Enhanced Search filter through the Forge app and does not change the owner back. It deletes a native Jira filter with the Jira API and does not change that filter's owner. Native filters can be deleted without a claim. Do not claim and delete Enhanced Search filters in the same turn. If delete says Enhanced Search has not caught up, ask for the interval again, wait at least that long, and retry delete.

A confirmation applies to later actions in the same conversation only when the URL is unchanged. Ask again when the user names a different site. Do not reuse a URL from another chat, from the account email, or from a guess.
