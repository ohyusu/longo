import { acceptedContent, inputRequired, McpServer } from '@modelcontextprotocol/server';
import { serveStdio } from '@modelcontextprotocol/server/stdio';
import * as z from 'zod/v4';

const REQUEST_STATE = 'longo:opaque-state:+/=:%7Bbyte-exact%7D';
const CONFIRM_SCHEMA = {
  type: 'object',
  properties: { confirm: { type: 'boolean' } },
  required: ['confirm']
};

function buildServer() {
  const server = new McpServer(
    { name: 'longo-mcp-peer', version: '1.0.0' },
    {
      instructions: 'MCP cross-language conformance peer',
      cacheHints: {
        'server/discover': { ttlMs: 30000 },
        'tools/list': { ttlMs: 60000, cacheScope: 'public' },
        'resources/list': { ttlMs: 20000 },
        'resources/read': { ttlMs: 5000, cacheScope: 'private' },
        'prompts/list': { ttlMs: 15000, cacheScope: 'public' }
      },
      requestState: {
        verify: state => {
          if (state !== REQUEST_STATE) {
            throw new Error('requestState integrity check failed');
          }
          return state;
        }
      }
    }
  );

  server.registerTool(
    'echo',
    {
      description: 'Echo text without side effects',
      inputSchema: z.object({ text: z.string() })
    },
    async ({ text }) => ({ content: [{ type: 'text', text }] })
  );

  server.registerTool(
    'deploy',
    {
      title: 'Deploy after confirmation',
      description: 'Exercises 2026 multi-round-trip tool results',
      inputSchema: z.object({ environment: z.string() })
    },
    async ({ environment }, context) => {
      const confirmed = acceptedContent(context.mcpReq.inputResponses, 'confirm');
      if (!confirmed?.confirm) {
        return inputRequired({
          inputRequests: {
            confirm: inputRequired.elicit({
              message: `Deploy to ${environment}?`,
              requestedSchema: CONFIRM_SCHEMA
            })
          },
          requestState: REQUEST_STATE
        });
      }
      if (context.mcpReq.requestState() !== REQUEST_STATE) {
        return { isError: true, content: [{ type: 'text', text: 'requestState was not echoed byte-exact' }] };
      }
      return { content: [{ type: 'text', text: `deployed to ${environment}` }] };
    }
  );

  let dynamicRegistered = false;
  server.registerTool(
    'mutate-catalog',
    {
      description: 'Adds one Tool and emits the SDK list-changed signal',
      inputSchema: z.object({})
    },
    async () => {
      if (!dynamicRegistered) {
        dynamicRegistered = true;
        server.registerTool('dynamic-tool', { inputSchema: z.object({}) }, async () => ({ content: [] }));
      }
      return { content: [{ type: 'text', text: 'catalog mutated' }] };
    }
  );

  server.registerResource(
    'runtime-facts',
    'longo://runtime/facts',
    { description: 'Application-controlled runtime facts', mimeType: 'application/json' },
    async uri => ({
      contents: [{ uri: uri.href, mimeType: 'application/json', text: '{"runtime":"native"}' }]
    })
  );

  server.registerPrompt(
    'review-change',
    {
      description: 'User-controlled review prompt',
      argsSchema: z.object({ change: z.string() })
    },
    async ({ change }) => ({
      messages: [{ role: 'user', content: { type: 'text', text: `Review change: ${change}` } }]
    })
  );

  return server;
}

const handle = serveStdio(buildServer, { legacy: 'reject', maxSubscriptions: 8 });

for (const signal of ['SIGINT', 'SIGTERM']) {
  process.on(signal, () => {
    void handle.close().finally(() => process.exit(0));
  });
}
