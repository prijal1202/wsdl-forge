# Requirements Document

Generators (OpenAPI, generated proxy, generated tests, generated MCP server)

## Introduction

The `generators` module turns a `ParseResult` (canonical model + warnings) into the files of the
generated zip. It covers plan Tasks 6-9. Everything here is build time: the **generator** emits
files; the **generated proxy** and **generated MCP server** are what those files become at run time.

Generation is pure and in-memory: `ParseResult` in, ordered file map out. No disk, no network,
no state (see `.kiro/steering/tech.md`).

## Glossary

- **Generated project**: the `proxy/` or `mcp-server/` directory in the zip, each a standalone Maven project.
- **Runtime sources**: the `.java` files of the `runtime` module, including the canonical model
  records in `dev.wsdlforge.runtime.model`. Copied verbatim into the generated proxy.
- **Problem**: an RFC 7807 `application/problem+json` error body.

## Requirements

### Requirement 1: OpenAPI 3.0

**User Story:** As a REST client developer, I want an OpenAPI spec for the legacy service, so that
I can browse it in Swagger UI and generate clients.

#### Acceptance Criteria

1. The generator SHALL emit `openapi.yaml` as OpenAPI 3.0.3, built directly from the canonical model (no swagger-models at runtime).
2. The generator SHALL emit one `POST /{OperationName}` path per operation, with `operationId` = operation name and `summary` = the WSDL documentation (when present).
3. Each path SHALL have a required `application/json` request body referencing the input type, a `200` response referencing the output type, and `400`, `502` and `504` responses referencing a shared `Problem` schema.
4. Complex types SHALL map to `components/schemas` objects with properties in model order, `required` for fields with minOccurs >= 1, and `additionalProperties: false`. Enum types SHALL also be named components, so clients can generate enum classes. Built-ins and non-enum simple types SHALL be inlined.
5. Repeated fields SHALL map to arrays with `minItems`, and `maxItems` when bounded.
6. Built-ins SHALL map inline: string -> `string`; int -> `integer/int32`; long -> `integer/int64`; decimal -> `number` with `format: decimal`; boolean -> `boolean`; date -> `string/date`; dateTime -> `string/date-time`. Enums SHALL map to `string` with `enum` values in order.
7. Component names SHALL be the type ids with characters outside `[A-Za-z0-9._-]` replaced, and SHALL be unique.
8. The `servers` entry SHALL default to `http://localhost:8080` (the generated proxy).
9. The output SHALL be deterministic, and SHALL validate without errors using swagger-parser (test scope only).
10. WHEN `bank.wsdl` is generated THEN `openapi.yaml` SHALL equal the golden file.

### Requirement 2: Generated proxy

**User Story:** As a developer, I want a runnable Spring Boot REST service in front of the SOAP
endpoint, so that clients use JSON over HTTP and never see SOAP.

#### Acceptance Criteria

1. The generator SHALL emit `proxy/` as a standalone Maven project (Spring Boot 3.5.0, Java 21) that builds with `mvn package` and needs nothing from this repository.
2. The generator SHALL copy the runtime sources, including the model records, into the generated proxy, and SHALL NOT emit any other model, DTO or JAXB classes. The generated proxy SHALL load `model.json` from its classpath into those records at startup.
3. The generated proxy SHALL expose `POST /{OperationName}` for every operation, matching `openapi.yaml`.
4. For each request the generated proxy SHALL convert the JSON body with `JsonXmlConverter`, wrap it in an envelope of the model's SOAP version, POST it, and convert the response payload back to JSON. SOAP 1.1: `Content-Type: text/xml; charset=utf-8` and the operation's `SOAPAction` header. SOAP 1.2: `Content-Type: application/soap+xml; charset=utf-8; action="<soapAction>"` (no `action` parameter when the soapAction is empty) and no `SOAPAction` header. A response envelope of the other version is a bad response.
5. The SOAP endpoint SHALL default to the WSDL's `soap:address`, and SHALL be overridable with the `SOAP_ENDPOINT` environment variable. Connect and read timeouts SHALL be configurable (defaults 5 s and 30 s).
6. Errors SHALL map to Problem responses: invalid request JSON or a `ConversionException` on the request -> 400 with the JSON path; SOAP fault with a `Client` faultcode (SOAP 1.1) or a `Sender` code (SOAP 1.2) -> 400 with `faultcode` and `faultstring`; any other SOAP fault -> 502; unconvertible SOAP response -> 502; timeout -> 504; connection failure -> 502. For SOAP 1.2, `faultcode` carries `Code/Value` and `faultstring` the `Reason/Text` (English when several are given), so clients and the generated MCP server see the same Problem shape for both versions. A SOAP 1.2 fault SHALL be recognised on any HTTP status (the SOAP 1.2 HTTP binding sends `Sender` faults with 400).
7. The generated proxy SHALL NOT forward the backend's raw error body or stack traces to clients.
8. The generated proxy SHALL expose `GET /health`.
9. The SOAP client SHALL be added to `runtime` (JDK `HttpClient`, hardened XML parsing), so it is covered by runtime's dependency budget and copied like the converter.
10. The SOAP client SHALL bound every call: the read timeout covers the whole exchange including the response body (a backend that sends headers and then trickles the body times out), and a response larger than `soap.max-response-bytes` (default 10 MB) fails as a bad response without being buffered.
11. The SOAP client SHALL decode the response with the `charset` of its `Content-Type` when one is given (RFC 7303), and SHALL resolve the fault code as a QName, so only the SOAP envelope namespace's `Client` counts as a client fault.
12. The text of a SOAP fault forwarded to clients (Requirement 2.6) SHALL be truncated to 1024 characters.

### Requirement 3: Generated tests

**User Story:** As a developer, I want the generated proxy to ship with tests that prove it works
for this specific WSDL, without needing the real backend.

#### Acceptance Criteria

1. The generator SHALL emit REST Assured contract tests in `proxy/` that start the generated proxy on a random port against an in-test stub SOAP server (JDK `HttpServer`).
2. For each operation, a contract test SHALL check that a valid request returns 200, that the response matches the value the stub returned, and that the stub received the right action (the `SOAPAction` header for SOAP 1.1, the `action` content-type parameter for SOAP 1.2), content type and payload element.
3. For each operation, contract tests SHALL check that an unknown JSON field returns 400 with its path, that a stub client fault (`Client`, or `Sender` on HTTP 400 for SOAP 1.2) returns 400, and that a stub server fault (`Server` / `Receiver`) returns 502. The stub SHALL speak the model's SOAP version.
4. Valid requests and stub responses SHALL be generated from the model with the copied `ModelArbitraries`, using a fixed seed, so the tests work for any supported WSDL.
5. The generator SHALL emit jqwik round-trip properties over every operation's input and output types (converter Requirements 3.1-3.3 and 3.6), tagged `fast`, with the try count set by a Maven property.
6. `mvn test` in the generated proxy SHALL pass with no network access beyond localhost.

### Requirement 4: Generated MCP server

**User Story:** As an AI agent user, I want every SOAP operation available as an MCP tool, so that
an agent like Kiro can call the legacy service.

#### Acceptance Criteria

1. The generator SHALL emit `mcp-server/` as a standalone Maven project (plain Java 21, `io.modelcontextprotocol.sdk:mcp:2.1.0`, shaded jar) using the classic sync server and the stdio transport.
2. The generated MCP server SHALL register one tool per operation, named after the operation (characters outside `[A-Za-z0-9_-]` replaced), with the WSDL documentation as its description.
3. Each tool's `inputSchema` SHALL be a JSON Schema (2020-12) derived from the model with the same mapping as Requirement 1.4-1.6. Named complex types SHALL go under `$defs` and be referenced with `$ref`, so recursive types work.
4. A tool call SHALL POST the arguments to `{PROXY_URL}/{OperationName}` (default `http://localhost:8080`) and return the JSON response as text content. On a Problem response it SHALL return `isError: true` with the problem detail.
5. The generated MCP server SHALL write nothing but JSON-RPC to stdout, and SHALL log to stderr only.
6. The generator SHALL emit `mcp-server/README.md` with build steps and a Kiro `mcp.json` snippet (`java -jar ...`, `PROXY_URL` env).

### Requirement 5: Packaging

**User Story:** As a developer, I want one deterministic zip with a clear layout and a report, so
that I can unpack it, find every generated project, and trust that the same WSDL gives the same output.

#### Acceptance Criteria

1. The generator SHALL return files in this layout: `model.json`, `openapi.yaml`, `generator-report.json`, `README.md`, `preview.json` (Requirement 8), `proxy/**`, `mcp-server/**`.
2. `generator-report.json` SHALL list every parser warning (`code`, `message`, `location`) and the generator version.
3. The zip SHALL be deterministic: entries sorted, fixed timestamps, so the same WSDL always gives identical bytes.
4. Java package and artifact names SHALL be derived from the service name, sanitized to valid identifiers.
5. The generated `README.md` SHALL explain how to run the generated proxy and the generated MCP server, and list the warnings.
6. The generator SHALL refuse, without building them, outputs over a size budget: MCP tool schemas needing more than 20,000 `$defs` entries in total (`LIMIT_TOOL_SCHEMAS`; they grow as operations x reachable types), and a zip over 16 MB (`LIMIT_OUTPUT`). Both raise `GenerationLimitException`, reported as 422.
7. Types that recurse through optional fields SHALL generate, and their generated tests SHALL terminate (the copied `ModelArbitraries` cuts recursion once a type repeats on a path).

### Requirement 6: Decimal exactness end to end

**User Story:** As a bank, I want a transfer of 1234567890.123456789 to arrive at the SOAP backend
with every digit, so that money is never rounded by a JSON layer.

#### Acceptance Criteria

1. The generated proxy SHALL configure Jackson with `USE_BIG_DECIMAL_FOR_FLOATS` and `WRITE_BIGDECIMAL_AS_PLAIN`, so decimals never pass through `double`.
2. The generated MCP server SHALL parse tool arguments so that decimals are `BigDecimal`, and SHALL forward them to the generated proxy without exponent notation. Any Jackson `JsonNode` tree in that path SHALL use `JsonNodeFactory.withExactBigDecimals(true)`, because the default factory strips trailing zeros (`2500.00` becomes `2.5E+3`; found by `GeneratedProjectIT`).
3. Generated contract tests SHALL send `0.10` and `1234567890.123456789` to a decimal field (when the model has one) and assert that the stub received exactly that text.
4. Decimal fields in the MCP `inputSchema` SHALL be `type: string` with `format: decimal` and a decimal pattern, not `type: number`, and the description of a tool whose input contains a decimal SHALL ask for decimals as strings. A client can round a JSON number before the generated MCP server ever sees it: Kiro's tool calls turned `1234567890.123456789` into `1234567890.1234567` (recorded in `docs/decisions.md` section 7). The OpenAPI spec keeps `type: number`, because the generated proxy reads the raw HTTP body.

### Requirement 7: Verification layers

**User Story:** As the maintainer of the generator, I want fast tests on every save and slow
end-to-end tests before release, so that regressions show up quickly without slowing down editing.

#### Acceptance Criteria

1. Generator unit tests (golden files, schema validation, rendered file list) SHALL be tagged `fast` and run by the Kiro hook when templates change.
2. An integration test (`*IT`, maven-failsafe, `verify` phase only) SHALL generate from `bank.wsdl`, run `mvn package` on both generated projects, start mock-bank, the generated proxy and the generated MCP server, and call GetBalance and Transfer end to end, including via MCP `tools/call`.
3. The Kiro hook SHALL NOT run the integration test. It runs the `test` phase only, so failsafe tests are excluded by construction.

### Requirement 8: In-browser preview

**User Story:** As a judge or first-time user, I want to inspect what was generated from a WSDL (what
was converted and skipped, the REST API, the MCP tools, and the SOAP the proxy sends) in the
browser, without downloading and unzipping the zip.

#### Acceptance Criteria

1. The generator SHALL emit `preview.json` in the zip with: the service name and SOAP version, the OpenAPI document, the Kiro `mcp.json` entry for the generated MCP server (the same as in `mcp-server/README.md`), and one sample per operation. The UI SHALL read it from the zip it already received; there SHALL be no second request and no server-side state.
2. The OpenAPI document in `preview.json` SHALL be the same document as `openapi.yaml`, built once by `OpenApiGenerator`.
3. Each sample SHALL hold a request JSON with every required field (optional fields near the root while a budget lasts), as text, with every decimal set to `1234567890.123456789`, and the JSON paths of those decimals.
4. Each sample SHALL hold the exact SOAP envelope and HTTP headers the generated proxy sends for that request, produced by the runtime's `JsonXmlConverter` and `SoapClient` (not a re-implementation), for SOAP 1.1 and 1.2.
5. The preview SHALL be bounded and SHALL NOT make a generation fail: a sample needing more than 2,000 values is omitted with its reason, samples stop after 2 MB in total, and when the full preview would exceed the output limit (Requirement 5.6) a short note replaces it, or it is left out. Parsing and every parser and generator limit run before the preview is built; nothing is fetched.
6. The UI SHALL render all WSDL-derived text as text, never as HTML.
