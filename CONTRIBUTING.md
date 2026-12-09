# Contributing

Thanks for your interest in Eureka MCP Gateway.

## What belongs here

This project is intentionally narrow:

- Eureka service discovery for legacy Spring Cloud / REST services
- REST API -> MCP tool mapping
- OpenAPI-driven tool generation
- Agent authentication, per-tool ACL and audit
- Stable tool facade so backend parameter changes do not break Agent calls

Out of scope for now:

- Nacos / Consul / Zookeeper compatibility
- A full API gateway replacement for Higress / Kong / APISIX
- Multi-tenant admin UI, enterprise SSO, complex billing
- gRPC / Dubbo / A2A protocol support

If your change broadens the project into a general-purpose MCP gateway, please open an issue first.

## Development

Prerequisites:

- Docker + Docker Compose
- No local JDK or Maven required

```bash
docker compose up -d --build
docker compose ps
```

Use the container network for MCP verification on Docker Desktop:

```bash
docker run --rm --network eureka-mcp-gateway_emg-net docker.1ms.run/library/alpine:3.20 \
  wget -qO- --header="X-API-Key: demo-admin-key" \
  http://emg-gateway:8080/gateway/tools
```

## Pull requests

1. Keep the change focused and explain the Eureka / MCP scenario it solves.
2. Update `README.md` if behavior, configuration, or demo commands change.
3. Do not commit real credentials, private endpoints, customer data, or generated build output.
4. Make sure `docker compose up -d --build` still works.
5. By submitting a PR, you agree that your contribution is licensed under Apache-2.0.

## Reporting issues

Please include:

- Spring Boot / Spring Cloud / Spring AI versions
- Eureka server version and deployment mode
- MCP client and protocol version
- Minimal `application.yml` or OpenAPI snippet
- Expected vs. actual behavior and relevant logs (redact secrets)
