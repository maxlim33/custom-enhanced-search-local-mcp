/*
 * References:
 * - MCP SDK: https://modelcontextprotocol.io/docs/develop/build-server#typescript
 */
import { StdioServerTransport } from "@modelcontextprotocol/sdk/server/stdio.js";
import { getServer } from "./server.js";

async function main() {
  const server = getServer();
  const transport = new StdioServerTransport();
  await server.connect(transport);
}

main().catch((err) => {
  console.error("Fatal error starting stdio server:", err);
  process.exit(1);
});
