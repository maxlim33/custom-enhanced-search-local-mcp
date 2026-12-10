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

An update replaces the query, name, group shares, project shares, share-with-all flag, and sync setting together. Ask for any of those the user did not already give. Leaving groups, projects, or sync unset clears that sharing and turns sync off.

A confirmation applies to later actions in the same conversation only when the URL is unchanged. Ask again when the user names a different site. Do not reuse a URL from another chat, from the account email, or from a guess.
