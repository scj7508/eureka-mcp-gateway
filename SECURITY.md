# Security Policy

## Supported status

This repository is a **proof of concept / reference implementation**. It is maintained as an open-source example, not as a hardened production gateway.

## Demo credentials

The following values in `mcp-gateway/src/main/resources/application.yml` are local demo defaults only:

- `demo-analyst-key`
- `demo-bot-key`
- `demo-admin-key`

They are not secrets. Override them in any non-local environment:

```yaml
gateway:
  agents:
    - id: internal-analyst
      api-key: ${EMG_ANALYST_API_KEY:demo-analyst-key}
      # ...
```

Equivalent environment variables:

- `EMG_ANALYST_API_KEY`
- `EMG_BOT_API_KEY`
- `EMG_ADMIN_API_KEY`

Never reuse these demo values in production.

## Production hardening checklist

Before exposing real services to Agents:

- Replace all demo API keys and store them in a secret manager.
- Put the MCP endpoint behind TLS and network-level access control.
- Replace the HTTP/JSON-RPC boundary filter with a native MCP server handler or role-scoped MCP endpoints.
- Persist audit logs and OpenAPI change events outside process memory.
- Add per-tool rate limiting, circuit breaking, and request size limits.
- Review every `gateway.openapi.expose.path-patterns` entry; only GET operations are auto-exposed today.
- Add approval workflow before exposing write operations.
- Validate and sanitize backend responses before returning them to an LLM.
- Review dependency versions, especially Spring AI MCP and MCP protocol compatibility.

## Reporting a vulnerability

Please do **not** open a public issue for security problems.

Use GitHub's private vulnerability reporting for this repository, or contact the maintainers through a private channel. Include reproduction steps, affected version, and impact. Do not include real credentials or customer data in the report.
