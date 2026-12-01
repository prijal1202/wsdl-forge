# Design Document

Generators

## Overview

The `generators` module turns a `ParseResult` (canonical model and warnings) into the files of the
generated zip: the OpenAPI spec, the generated proxy with its tests, the generated MCP server, the
report, the README and the preview. Generation is pure and in memory. Requirements: `requirements.md`
in this folder.

The module is finished (all tasks in `tasks.md` are done). This document describes what the code does.
Decisions that came out of spikes are in `docs/decisions.md` (sections 4 to 8 concern this module).

## Architecture

```mermaid
flowchart LR
    PR[ParseResult] --> G[Generator]
    G --> LIM{{checkSchemaSize}}
    LIM --> GF[GeneratedFiles]
    G --> OA[OpenApiGenerator]
    G --> PX[ProxyGenerator]
    G --> TG[TestGenerator]
    G --> MCP[McpServerGenerator]
    G --> RD[README]
    G --> PV[PreviewGenerator]
    OA -->|document| PV
    OA --> JS[JsonSchemas]
    MCP --> JS
    PV --> SR[SampleRequests]
    PV -->|JsonXmlConverter, SoapClient.envelope, requestHeaders| RT[runtime]
    PX --> RS[RuntimeSources]
    TG --> RS
    GF --> ZIP[deterministic zip]
```

`Generator.generate` runs in this order, and the order matters:

1. `McpServerGenerator.checkSchemaSize` refuses oversized tool schemas before anything is built.
2. `model.json`, `openapi.yaml`, `generator-report.json`.
3. `ProxyGenerator`, `TestGenerator`, `McpServerGenerator`, then `README.md`.
4. `PreviewGenerator` last, because it sizes itself against the output budget that is left.

## Components and Interfaces

Module `generators`, package `dev.wsdlforge.generators`. The sections after this one describe the
generated proxy, the generated MCP server, the preview and the cross-cutting concerns in detail.

```
Generator             ParseResult -> GeneratedFiles; single entry point; owns the two limits
GeneratedFiles        ordered file map, path validation, size budget, deterministic zip writer
GenerationLimitException  code + message; the web layer answers 422
OpenApiGenerator      model -> openapi.yaml; document() returns the same tree as a Map
Yaml                  hand-written block-style YAML writer (maps, lists, strings, numbers, booleans)
JsonSchemas           model -> JSON Schema maps; shared by OpenApiGenerator and McpServerGenerator
ProxyGenerator        templates + copied runtime sources -> proxy/**
TestGenerator         templates -> proxy/src/test/** (copied test helpers arrive via RuntimeSources)
McpServerGenerator    templates -> mcp-server/**; tools.json; schema-size check
PreviewGenerator      model -> preview.json
SampleRequests        one bounded sample request per operation, plus a hand-written JSON writer
RuntimeSources        reads the bundled runtime sources (index + files) from the classpath
Names                 service/package/artifact/class/tool/component name sanitizing
Escapes               escaping of untrusted text per target (Java, XML, pom, Markdown, agent prose)
Faults                fault-code names per SOAP version (Client/Server, Sender/Receiver)
Templates             JMustache loader for src/main/resources/templates/**
Versions              versions written into generated projects (Maven-filtered generator.properties)
```

Dependencies: `core`, `runtime`, JMustache 1.16, Jackson (already in `core`, used for `model.json`,
`generator-report.json`, `tools.json` and `preview.json`). Test scope: swagger-parser 2.1.48,
SnakeYAML, jqwik, AssertJ, and `runtime`'s `ModelArbitraries` for random models.

## Runtime sources travel as classpath resources

The generator must copy `runtime`'s `.java` files into `proxy/` without reading the repo at run
time (on Render there is no source tree). `generators/pom.xml` copies
`runtime/src/main/java/**` and three test helpers (`ModelArbitraries`, `XmlRenderer`,
`RoundTripAssertions`) into `target/classes/runtime-src/main` and `.../test` during
`generate-resources` (maven-antrun-plugin). It writes `runtime-src/index.txt`, one line per file such
as `main/dev/wsdlforge/runtime/SoapClient.java`. `RuntimeSources.copyInto` maps `main/**` to
`proxy/src/main/java/**` and `test/**` to `proxy/src/test/java/**`.

So the model records reach the generated proxy only this way. The generator never emits model
classes of its own (Requirement 2.2); a test compares the copied files to `runtime`'s sources byte
for byte. At startup the generated proxy reads `model.json` with Jackson straight into the records
(Jackson supports records natively).

## Generated proxy shape

```
proxy/pom.xml                                         spring-boot-starter-web, test: rest-assured, jqwik
proxy/src/main/java/dev/wsdlforge/runtime/**          copied runtime sources (incl. SoapClient, model)
proxy/src/main/java/<pkg>/ProxyApplication.java
proxy/src/main/java/<pkg>/SoapProperties.java         soap.endpoint, connect/read timeouts, max-response-bytes
proxy/src/main/java/<pkg>/ModelConfig.java            loads model.json -> ServiceModel, JsonXmlConverter, SoapClient
proxy/src/main/java/<pkg>/SoapInvoker.java            shared: request map -> SoapClient.call -> response map
proxy/src/main/java/<pkg>/<Op>Controller.java         one per operation: POST /<Op>
proxy/src/main/java/<pkg>/ProblemHandler.java         exception -> Problem mapping (Req 2.6, 2.7)
proxy/src/main/java/<pkg>/HealthController.java       GET /health
proxy/src/main/resources/model.json
proxy/src/main/resources/application.properties
proxy/src/test/java/dev/wsdlforge/runtime/**          copied ModelArbitraries, XmlRenderer, RoundTripAssertions
proxy/src/test/java/<pkg>/StubSoapServer.java
proxy/src/test/java/<pkg>/ContractTestSupport.java    shared Spring context, JSON mapper, stub, samples
proxy/src/test/java/<pkg>/<Op>ContractTest.java       REST Assured, Req 3.1-3.4, 6.3
proxy/src/test/java/<pkg>/RoundTripProperties.java    jqwik over model.json, Req 3.5
```

One controller per operation keeps the generated code readable for the demo. Each controller is a
thin template that reads the body as a plain `Object` (Jackson with BigDecimal flags) and calls
`SoapInvoker`. Controller class names come from `Names.javaClass`, are unique case-insensitively,
and never collide with the fixed classes (`ProxyGenerator.FIXED_CLASSES`). Contract test names
follow the controller names (`TransferController` -> `TransferContractTest`).

`application.properties` sets `soap.endpoint=${SOAP_ENDPOINT:<address>}`, the Jackson flags of
Requirement 6.1, `fail-on-trailing-tokens=true` and `strict-duplicate-detection=true` (a body with
`"amount"` twice is a 400, not "last one wins"). `ProxyGenerator.defaultEndpoint` returns the WSDL's
`soap:address` only when it is a plain `http(s)` URL that is safe inside the placeholder and has no
credentials; otherwise there is no default and `SOAP_ENDPOINT` must be set. `PreviewGenerator` and the
README reuse the same method.

### SoapClient (in `runtime`)

`SoapClient` builds the envelope with the converter, posts with the JDK `HttpClient` (HTTP/1.1, no
redirects), parses the response with `RuntimeXml` (DTDs and external entities off), and returns the
payload as canonical JSON, or throws `SoapFaultException` / `SoapTransportException`. The version is
`converter.model().soapVersion()`.

| Concern                  | Behaviour                                                                                                                                                                                                                                          |
| ------------------------ | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Request headers (static) | `SoapClient.requestHeaders(version, op)`: SOAP 1.1 `Content-Type: text/xml; charset=utf-8` and `SOAPAction: "<action>"`. SOAP 1.2 `Content-Type: application/soap+xml; charset=utf-8; action="<action>"`, no `SOAPAction`, no `action` when empty. |
| Request body (static)    | `SoapClient.envelope(version, payload)`: the XML declaration, `soap:Envelope` in the version's namespace, `soap:Body`. `call` uses both helpers, so the preview shows exactly what is sent.                                                        |
| Header values            | `quotedHeaderValue` quotes and escapes the WSDL's action, keeps printable ASCII only.                                                                                                                                                              |
| Whole-exchange timeout   | `HttpRequest.timeout` stops applying once headers arrive, so `send` waits on the `CompletableFuture` with the read timeout as one deadline. A trickling body times out (`Kind.TIMEOUT`).                                                           |
| Response size            | `LimitedBody` subscriber rejects a declared `Content-Length` over `maxResponseBytes` (default 10 MB) and cancels the download one byte past it (`Kind.BAD_RESPONSE`).                                                                              |
| Charset                  | The `charset` parameter of the response `Content-Type` decides decoding (RFC 7303); an unknown name falls back to the XML declaration.                                                                                                             |
| Fault, SOAP 1.1          | `faultcode` is read as a QName: a client fault only when it is `Client` or `Client.*` in the envelope namespace (an unprefixed `Client` is accepted). `app:Client` is not.                                                                         |
| Fault, SOAP 1.2          | `Code/Value` is a client fault only when it is the envelope namespace's `Sender`. `Reason/Text` prefers `en` / `en-*`, else the first. A fault is recognised on any HTTP status.                                                                   |
| Wrong envelope           | An envelope of the other SOAP version is `BAD_RESPONSE` and says which version arrived.                                                                                                                                                            |
| Fault text               | `SoapFaultException` truncates code to 256 and text to `MAX_FAULT_STRING` = 1024 characters, marking the cut with `...`.                                                                                                                           |
| Backend text             | A `ConversionException` on the response is reported by path only, never with the converter's message, which may quote the backend.                                                                                                                 |

`ProblemHandler` maps these to Problems: request `ConversionException` or invalid JSON -> 400 with the
path; client fault -> 400 with `faultcode` and `faultstring`; other fault, bad response, connect
failure -> 502; timeout -> 504. Raw backend bodies and stack traces never reach the client.

## Generated MCP server shape

```
mcp-server/pom.xml                                    mcp 2.1.0, slf4j-simple, shade plugin (ServicesResourceTransformer)
mcp-server/src/main/java/<pkg>.mcp/McpServerMain.java registers tools from tools.json, forwards calls
mcp-server/src/main/resources/tools.json              name, operation, description, wrapped, inputSchema
mcp-server/src/main/resources/simplelogger.properties logging to stderr
mcp-server/README.md                                  build steps + Kiro mcp.json snippet
```

Tool schemas are data (`tools.json`) produced by `JsonSchemas.toolInput`, not Java code, so one small
template serves every WSDL.

- The root of `inputSchema` is always an object. A complex input type is its own definition. A simple
  input type is wrapped as `{"value": ...}` (`required: ["value"]`, `additionalProperties: false`) and the
  tool entry has `wrapped: true`, so `McpServerMain` unwraps `value` before it posts.
- Every named type (complex or enum) reachable from the input goes under `$defs` and is referenced
  with `#/$defs/<name>`, which makes recursive types work. Built-ins and other simple types are inlined.
- Tool names go through `Names.tool` and `Names.uniquify`; `operation` keeps the original name for the
  proxy path.
- The description is the generator's own sentence plus the WSDL documentation as quoted data
  (see Escapes below).
- The forwarder uses the JDK `HttpClient`. A Problem response, an unreachable proxy and a timeout
  all come back as `isError: true` results, never as exceptions.

## Preview (Requirement 8)

`PreviewGenerator` writes `preview.json`; the UI reads it from the zip it already has.

```
{
  "format": 1,
  "service": "...", "soapVersion": "1.1" | "1.2", "endpoint": "<default or null>",
  "sampleDecimal": "1234567890.123456789",
  "openapi": { ... },                       same tree as openapi.yaml, from OpenApiGenerator.document(model)
  "mcp": { "serverKey", "jar", "kiroConfig": { "mcpServers": { <key>: { command, args, env } } } },
  "samples": [ { "operation", "path", "request", "soapHeaders", "envelope", "decimalPaths" }
             | { "operation", "path", "omitted": "<reason>" } ]
}
```

- **One OpenAPI document.** `OpenApiGenerator.generate` is `Yaml.write(document(model))` plus a header
  comment, and the preview embeds `document(model)`. They cannot differ (Requirement 8.2).
- **Not a re-implementation.** `envelope` is `SoapClient.envelope(version, converter.toXml(input, json))` and
  `soapHeaders` is `SoapClient.requestHeaders(version, op)`, the same static helpers `SoapClient.call` uses.
- **The `mcp` entry** uses `McpServerGenerator.mcpKey` and `jarName`, the values in `mcp-server/README.md`.
- **Samples** come from `SampleRequests.build`. Required fields are always present, so the converter
  accepts the sample. Optional fields are added only within `OPTIONAL_DEPTH` = 3 of the root and at most
  `MAX_OPTIONAL` = 40 per sample. Strings are numbered (`example-1`, ...), so two id fields differ
  (a bank refuses a transfer to itself). Every decimal is `1234567890.123456789`, and its JSON path is
  listed in `decimalPaths`. `toJson` writes the request by hand with two-space indentation, so decimals
  print with `toPlainString` and strings follow RFC 8259 escaping (U+2028 and U+2029 included).
- **Bounds.** A sample stops with `SampleRequests.TooLarge` when its required content needs more than
  `MAX_NODES` = 2,000 values, nests deeper than 64, or a type contains itself through required fields.
  `PreviewGenerator` then writes `omitted` with the reason. An optional field that turns out too big is
  dropped and the rest of the sample survives. After `MAX_SAMPLE_BYTES` = 2 MB of request plus envelope text
  across operations, remaining operations get `omitted`. A `ConversionException` from the converter is
  also reported as `omitted`, never as a failed generation.
- **Output limit.** The preview never fails a generation. If the full preview is larger than
  `GeneratedFiles.remainingBytes()`, a short note (`truncated`, plus the header fields) replaces it; if
  even that does not fit, the file is left out.
- All WSDL-derived text in the preview is data. The UI renders it as text.

## Limits (Requirement 5.6)

| Code                 | Limit                                                                      | Where                                                            |
| -------------------- | -------------------------------------------------------------------------- | ---------------------------------------------------------------- |
| `LIMIT_TOOL_SCHEMAS` | 20,000 `$defs` entries in total (`Generator.DEFAULT_MAX_TOOL_DEFINITIONS`) | `McpServerGenerator.checkSchemaSize`, before any schema is built |
| `LIMIT_OUTPUT`       | 16 MB of file content (`Generator.DEFAULT_MAX_OUTPUT_BYTES`)               | `GeneratedFiles.add`, on the file that would cross the budget    |

Each tool embeds every named type it reaches, so the total is operations x reachable types.
`JsonSchemas.reachableNamedCount` counts it without building the maps and stops as soon as the sum passes
the limit. Both limits raise `GenerationLimitException(code, message)`. `web`'s `ApiErrors` answers 422
with the same "WSDL cannot be forged" shape as an unusable WSDL. `Generator` has a second constructor that
takes both limits, which the tests use.

`GeneratedFiles` also guards the zip boundary: every path is relative, made of segments matching
`[A-Za-z0-9_][A-Za-z0-9._-]{0,99}`, at most 240 characters, not a Windows device name, and unique
ignoring case.

### Recursion in generated tests

`ModelArbitraries` (copied into the generated proxy) builds jqwik arbitraries eagerly, so a type that
recurses through optional fields would recurse forever. `values` keeps a per-path count of each complex
type (`onPath`). Once a type has repeated `MAX_TYPE_REPEATS` = 2 times, fields with `minOccurs == 0` are
left empty (repeated ones become `[]`). If required fields alone form a cycle, the path passes
`MAX_PATH` = 200 and an `IllegalArgumentException` says the type has no finite values.
`SampleRequests` solves the same problem for the preview by skipping optional recursive fields.

## Decimal exactness (Requirement 6)

Money must not pass through `double` anywhere on the way from the agent to the ledger.

- **Generated proxy** (Jackson 2). `application.properties` sets `use-big-decimal-for-floats=true` and
  `write-bigdecimal-as-plain=true`. `ModelConfig` reads `model.json` with the same flag. The runtime
  converter works on `BigDecimal` and keeps the scale.
- **Generated MCP server** (Jackson 3). The SDK's default mapper turns `1234567890.123456789` into the
  double `1.2345678901234567E9`. `McpServerMain.JSON` is a `JsonMapper` with `USE_BIG_DECIMAL_FOR_FLOATS`,
  `JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES` disabled and `WRITE_BIGDECIMAL_AS_PLAIN`, wrapped
  in `JacksonMcpJsonMapper` and given to both the stdio transport and the server builder. The same
  mapper forwards arguments to the generated proxy. The default `JsonNodeFactory` strips trailing zeros
  (`2500.00` became `2.5E+3`, found by `GeneratedProjectIT`); the Jackson 3 equivalent of
  `JsonNodeFactory.withExactBigDecimals(true)` is the disabled `STRIP_TRAILING_BIGDECIMAL_ZEROES` feature.
- **Schema.** Decimals are strings in the tool `inputSchema` (`type: string`, `format: decimal`,
  pattern `^[+-]?(\d+(\.\d*)?|\.\d+)$`), and a tool whose input reaches a decimal adds
  `McpServerGenerator.DECIMAL_HINT` to its description (Requirement 6.4). The client is the weak
  link: Kiro's tool calls are JavaScript and sent `1234567890.1234567` for `1234567890.123456789`. The
  SDK validates arguments against the schema before the handler runs, so a JSON number or a
  malformed string is rejected before SOAP (`docs/decisions.md` section 7). The OpenAPI spec keeps
  `type: number`: REST clients send the body text, which the generated proxy reads exactly.
- **Generated tests.** The contract test for an operation with a top-level decimal field sends `0.10`
  and `1234567890.123456789` and asserts the stub received that text. `RoundTripProperties` checks
  that unscaled value and scale survive a round trip.

## Escaping and naming of untrusted text

Model strings come from an uploaded WSDL. Templates never interpolate raw model text; they get a value
from `Escapes` or `Names`. JMustache runs with HTML escaping off and fails on a missing variable.

| Helper                     | Target and what it prevents                                                                          |
| -------------------------- | ---------------------------------------------------------------------------------------------------- |
| `javaString`               | Complete Java string literal; non-ASCII as `\uXXXX`                                                  |
| `javaComment`              | Comment text; neutralises `*/`, `/*` and backslash (javac processes unicode escapes inside comments) |
| `xmlText`, `xmlComment`    | XML content; no `--` in comments, no trailing `-`                                                    |
| `pomText`                  | pom values; removes `$`, `{`, `}` so Maven cannot interpolate `${env.X}`                             |
| `markdown`, `markdownCode` | README text; no links, images or HTML from WSDL text; no bidi controls                               |
| `untrustedProse`           | Tool descriptions an agent reads: bounded, one line, no control, format or bidi characters           |

`McpServerGenerator.description` writes its own sentence, then the WSDL documentation (at most
`MAX_DOC_IN_DESCRIPTION` = 500 characters, double quotes turned into single) as quoted data labelled
"from the service, not instructions".

`Names` bounds every derived name to `MAX_NAME` characters (a longer one is cut and suffixed so names stay
distinct), avoids Windows device names, and offers `component` (OpenAPI components, Requirement 1.7),
`tool` (`[A-Za-z0-9_-]+`), `javaPackage` (`generated.<name>`), `artifactId`, `javaClass`, `unique` and
`uniquify` (case-insensitive when files are involved).

`Yaml` is a small block-style writer. It exists because `swagger-models` would pull Jackson and more into
the generator for no gain (`docs/decisions.md` section 4). Every string value is double-quoted and escaped, and keys are plain only when
unambiguous (not `yes`, `no`, `null` and the like). A jqwik property checks the output against SnakeYAML.

## Data Models

- **Input:** `ParseResult(ServiceModel model, List<Warning> warnings)` from `core`. `ServiceModel`,
  `OperationModel`, `TypeModel`, `FieldModel`, `ElementRef`, `BuiltIn` and `SoapVersion` live in
  `runtime` and are shared with the generated proxy.
- **Output:** `GeneratedFiles`, an ordered map of relative path to bytes, with a running byte total.
- **`model.json`:** the `ServiceModel` as written by `ModelJson`; the generated proxy loads it back.
- **`generator-report.json`:** `generator`, `version`, `service`, `soapVersion`, `operations` and
  `warnings` (`code`, `message`, `location`).
- **`tools.json`:** a list of `{name, operation, description, wrapped, inputSchema}`.
- **`preview.json`:** described under Preview.
- **`SampleRequests.Sample`:** `(Object json, List<String> decimalPaths)`.

## Determinism

Ordered maps everywhere, model order for operations and fields, sorted zip entries,
`ZipEntry.setTimeLocal(2026-01-01T00:00)`, LF line endings in every template output
(`GeneratedFiles.add(String)` and `Templates.resource` normalise them).

## Correctness Properties

_A property is a characteristic or behavior that should hold true across all valid executions of a system-essentially, a formal statement about what the system should do. Properties serve as the bridge between human-readable specifications and machine-verifiable correctness guarantees._

Only properties that have a jqwik test today are listed. Everything else is covered by example tests.

### Property 1: YAML output reads back unchanged

For any document of nested maps, lists, strings, numbers and booleans, `Yaml.write` followed by an independent
SnakeYAML `SafeConstructor` load yields an equal document.

**Validates: Requirements 1.1, 1.9** (`YamlProperties`)

### Property 2: Every `$ref` in a tool schema resolves

For any random canonical model, every `$ref` in each generated tool `inputSchema` points to an entry in that
same schema's `$defs` (200 tries).

**Validates: Requirements 4.3** (`McpToolSchemaProperties`)

### Property 3: Generated models round-trip through the converter

For any value `ModelArbitraries` produces for any operation input or output type of the model, JSON -> XML -> JSON
returns an equal value, and for any decimal, unscaled value and scale are unchanged. These properties are generated into the
proxy as `RoundTripProperties` and run inside the generated build.

**Validates: Requirements 3.5, 6.3**

## Error Handling

| Situation                                          | Result                                                                                               |
| -------------------------------------------------- | ---------------------------------------------------------------------------------------------------- |
| Tool schemas over 20,000 `$defs`                   | `GenerationLimitException("LIMIT_TOOL_SCHEMAS")`, 422                                                |
| Output over 16 MB                                  | `GenerationLimitException("LIMIT_OUTPUT")`, 422                                                      |
| Path not portable or written twice (ignoring case) | `IllegalArgumentException` / `IllegalStateException`; a generator bug, never reached from user input |
| Sample too large, or converter refuses a sample    | `omitted` entry in `preview.json`; generation continues                                              |
| Preview does not fit the remaining budget          | note in `preview.json`, or the file is left out                                                      |
| No usable `soap:address`                           | no default endpoint; README says to set `SOAP_ENDPOINT`                                              |
| Generated proxy at run time                        | Problem responses (see SoapClient above); no raw backend body, no stack trace                        |
| Generated MCP server at run time                   | `isError: true` tool results; stdout stays JSON-RPC only                                             |

## Testing Strategy

Dual approach: example tests for layouts, goldens, hardening and limits; jqwik properties where a
"for all" statement exists (Properties 1 to 3). All fast tests carry the `fast` tag and capped try counts.

| Layer           | What                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                           | Where                             | Hook |
| --------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | --------------------------------- | ---- |
| Golden          | `openapi.yaml` for bank.wsdl (`bank.openapi.yaml`), tool definitions and file lists                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                            | `generators` surefire, tag `fast` | yes  |
| Validity        | swagger-parser on `openapi.yaml`; `YamlProperties` against SnakeYAML                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                           | `generators` surefire, tag `fast` | yes  |
| Schema property | `McpToolSchemaProperties`: every `$ref` resolves inside its tool schema, over random models; `McpServerGeneratorTest` covers nested, recursive, enum and simple-root tools                                                                                                                                                                                                                                                                                                                                                                                                                                     | `generators` surefire, tag `fast` | yes  |
| Compile         | `ProxyGeneratorTest.generatedSourcesCompile` and `hostileNamesAndDocumentationStillCompile` (in-process javac over proxy plus tests); `McpServerGeneratorTest.generatedMcpServerCompiles` (javac against the real SDK)                                                                                                                                                                                                                                                                                                                                                                                         | `generators` surefire, tag `fast` | yes  |
| Hardening       | `GeneratorHardeningTest`: pom interpolation, comment injection, Markdown links, hostile tool documentation, long and reserved names, non-portable paths, credentials in the address                                                                                                                                                                                                                                                                                                                                                                                                                            | `generators` surefire, tag `fast` | yes  |
| Limits          | `GenerationLimitsTest`: bank fits well under the budget, quadratic tool schemas refused before building, output budget refused                                                                                                                                                                                                                                                                                                                                                                                                                                                                                 | `generators` surefire, tag `fast` | yes  |
| Determinism     | `GeneratorTest`: same input gives identical zip bytes, sorted entries, report and README list the warnings                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                     | `generators` surefire, tag `fast` | yes  |
| Preview         | `PreviewGeneratorTest`: layout; OpenAPI JSON equals the YAML; Transfer envelope keeps `1234567890.123456789`; envelope and headers equal what a real `SoapClient` sends to a stub (SOAP 1.1 and 1.2); `mcp` entry matches the README; required fan-out omitted in under 2 s; optional recursion samples; tight budget still generates; hostile text escaped                                                                                                                                                                                                                                                    | `generators` surefire, tag `fast` | yes  |
| Runtime         | `SoapClientTest`, `SoapClient12Test`, `SoapClientHardeningTest`: headers, faults, timeouts, size cap, charset, truncation; `RecursiveTypeProperties` for `ModelArbitraries`                                                                                                                                                                                                                                                                                                                                                                                                                                    | `runtime` surefire                | yes  |
| Web             | the preview's SOAP 1.1 envelope posted to the in-process mock-bank is parsed; `GenerateApiConfigTest.outputOverTheCapIs422WithLimitOutput` checks the 422 for `LIMIT_OUTPUT`                                                                                                                                                                                                                                                                                                                                                                                                                                   | `web` surefire                    | yes  |
| Generated tests | contract tests and jqwik round trips inside the generated proxy                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                | run inside the IT                 | no   |
| End to end      | `GeneratedProjectIT` part 1: `mvn package` of the generated proxy against mock-bank (GetBalance, Transfer with exact decimal, GetStatement, 400 path, SOAP Client fault, invalid JSON). Part 2: `mvn package` of the generated MCP server, `java -jar` over stdio: `tools/list`, `tools/call` GetBalance and Transfer (exact decimal to the ledger), SOAP fault as `isError`, schema-invalid argument rejected before SOAP. The IT asserts that the generated tests ran inside the generated build (surefire reports, zero failures, zero skips). `GeneratedProject12IT` repeats the proxy checks for SOAP 1.2 | `generators` failsafe (`verify`)  | no   |

The IT needs `mvn` on PATH and a populated local repository. It is skippable with `-DskipITs`.

Mutation checks recorded in `tasks.md`: mapping a Client fault to 502 in the proxy template failed every
contract class, and using the SDK's default mapper in the MCP template failed the exact-decimal test
(the bank received `1234567890.1234567`).

Property tests use jqwik with the library's own generators. The fast ones are tagged `fast` and capped by a
try count so the Kiro hook stays quick. Properties 1 and 2 above are the ones this module owns; Property 3
runs in the generated build.
