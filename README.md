# Yaver OAS Generator

Custom [OpenAPI Generator](https://openapi-generator.tech/) plugins for the Pairs platform.
Built on top of **openapi-generator 7.21.0**, targeting **Java 21** and **Maven**.

## Generators

| Generator name           | Language   | Description                                                  |
| ------------------------ | ---------- | ------------------------------------------------------------ |
| `yaver-cs-fastendpoints` | C#         | FastEndpoints server-side endpoints, request/response models |
| `yaver-cs-gateway`       | C#         | YARP gateway/proxy route configurations                      |
| `yaver-cs-minimal-api`   | C#         | ASP.NET Core Minimal API server for Native AOT: routes, handler interfaces, `readonly struct` models, plain C# validation, one STJ `JsonSerializerContext` |
| `yaver-proxy`            | C#         | gRPC service contracts + Mapperly mappers                    |
| `yaver-fetch-client`     | TypeScript | Modern Fetch API client (ESM, middleware support, TS ≥ 5.9)  |
| `yaver-ts-angular`       | TypeScript | Angular client library (Angular 9.x–18.x, ng-packagr build)  |
| `yaver-ng-client`            | TypeScript | Final Angular 22.1 client: zoneless, `httpResource` queries, Observable commands, Signal Forms schemas, APF package (see [docs/yaver-ng-client.md](docs/yaver-ng-client.md)) |

## Build

```bash
# Build the custom codegen JAR
./build.sh

# Build + run sample tests
./run-all.sh

# Focused Native AOT smoke test for yaver-cs-gateway
cd sample && ./test-gateway-aot.sh

# Run the same smoke for splitSchemas=false
cd sample && ./test-gateway-aot.sh --split-schemas false

# Run against explicit fixture
cd sample && ./test-gateway-aot.sh --fixture fixtures/pairs-auth-admin.yaml --split-schemas true

# Full yaver-ng-client pipeline: generate -> ng-packagr build -> quality gates
# -> npm pack -> determinism -> wire check -> zoneless consumer tests (local + tarball)
sample/test-ng-client.sh
```

`build.sh` runs `mvn clean package` and copies the output JAR to `cli/yaver-generator-cli.jar`.

`sample/test-gateway-aot.sh` generates `yaver-cs-gateway` output to `sample/out/gateway/...`, creates a separate smoke host under `sample/out/gateway-aot-smoke/...`, then publishes with `PublishAot=true`.

The script keeps full raw logs under `sample/out/logs/gateway-aot/...` and reports complete warning inventory (`warnings-all.txt`) plus IL AOT/trimming subset (`warnings-il.txt`).

## Usage

```bash
java -cp cli/openapi-generator-cli.jar:cli/yaver-generator-cli.jar \
  org.openapitools.codegen.OpenAPIGenerator generate \
  -g yaver-cs-gateway \
  -i spec.yaml \
  -o out/ \
  --additional-properties packageName=Pairs.App.Features,...
```

### Key Additional Properties (C# generators)

| Property                  | Default   | Description                                              |
| ------------------------- | --------- | -------------------------------------------------------- |
| `packageName`             | —         | Root namespace / project name                            |
| `targetFramework`         | `net10.0` | .NET TFM                                                 |
| `fastEndpointsVersion`    | `8.2.0`   | FastEndpoints NuGet version                              |
| `riokMapperlyVersion`     | `4.3.0`   | Riok.Mapperly NuGet version                              |
| `yaverResultVersion`      | `2.3.1`   | Yaver.Result NuGet version                               |
| `messagePackVersion`      | `3.1.8`   | MessagePack version used by `yaver-cs-gateway`           |
| `splitSchemas`            | `false`   | Split DTOs/validators into a separate `.Schemas` project |
| `fluentValidationVersion` | `12.1.1`  | FluentValidation version (used when `splitSchemas=true`) |

### RPC bridge response contract

`yaver-proxy` and `yaver-cs-gateway` deliberately keep the RPC result contract
transport-generic:

- every operation must declare exactly one concrete numeric `2xx` response;
- the declared success status is emitted unchanged, including `201`;
- bodyless success responses use `IRpcCommand<Result>` so failures still cross
  the RPC boundary without inventing a response DTO;
- `204` and `205` emit the declared HTTP status with no response body; no
  `EmptyResponse` transport workaround is generated;
- every `4xx`, `5xx`, and `default` response must use
  `application/problem+json` with the canonical `ProblemDetails` schema;
- the validator checks the required canonical `ProblemDetails` and nested
  `ProblemDetailsError` fields and types;
- domain-specific error DTOs and multiple success alternatives fail generation.

Services continue to return `Result<T>`. Yaver.Result and FastEndpoints map
failure statuses to RFC 9457 problem details, while service-provided safe error
messages override the generic detail without changing the response type.

Run `sample/test-response-contracts.sh` for the focused positive and negative
generation regression suite.

### splitSchemas Feature

When `splitSchemas=true`, the `yaver-cs-gateway` generator produces **two** projects:

- **`*.Schemas`** — DTOs and `AbstractValidator<T>` validators. Depends only on FluentValidation (no FastEndpoints dependency).
- **`*.Features`** — Endpoints, request handlers, mappers. References the Schemas project via `<ProjectReference>`.

This allows non-endpoint projects (e.g., gRPC services, background workers) to reference DTOs without pulling in the FastEndpoints dependency chain.

## Release

Pushing a `v*` tag triggers the [GitHub Actions workflow](.github/workflows/relase.yml):

1. Builds the Maven project and generator JAR
2. Runs generated proxy/gateway compilation, response-contract negative tests,
   dependency-default checks, and bodyless `Result` success/failure MessagePack
   round trips
3. Publishes and starts split and non-split gateway Native AOT smoke hosts
4. Packages `openapi-generator-cli.jar` + `yaver-generator-cli.jar` into `codegen.cli.zip`
5. Publishes as a GitHub Release

Consumers download the release ZIP at:
```
https://github.com/yaver-dev/oas-generator/releases/download/<tag>/codegen.cli.zip
```

## Directory Structure

```
cli/                          # Runtime JARs (openapi-generator-cli + built output)
sample/                       # Sample specs, fixtures and test scripts
  fixtures/ng-client.yaml         #   representative fixture for yaver-ng-client
  ng-client-consumer/             #   zoneless Angular 22 consumer fixture (Vitest)
  test-ng-client.sh               #   full yaver-ng-client test pipeline
  ng-client-quality-gate.py       #   static gates over built dist artifacts
  ng-client-wire-check.py         #   wire-equivalence check vs yaver-ts-angular
docs/                         # Generator documentation
  yaver-ng-client.md
yaver-codegen/                # Maven project with all custom generators
  src/main/java/dev/yaver/codegen/
    YaverCsFastendpoints.java
    YaverCsGateway.java
    YaverFetchClient.java
    YaverProxyCodegen.java
    YaverTsAngular.java
    YaverNgClient.java
  src/main/resources/
    yaver-cs-gateway/         # Mustache templates for C# gateway generator
    yaver-fetch-client/       # Mustache templates for Fetch client
    yaver-ng-client/              # Mustache templates for the Angular 22 generator
    ...
```
