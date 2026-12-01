# Implementation Plan

## Overview

Generators

## Tasks

Plan Task 6

- [x] 1. `generators` POM: core, swagger-parser + SnakeYAML (test scope), bank.wsdl fixture
  - _Requirements: 1.9_
- [x] 2. `Names`, `JsonSchemas` (shared OpenAPI / MCP schema mapping, decimal-as-string option)
  - _Requirements: 1.4-1.7, 4.3, 5.4, 6.4_
- [x] 3. `Yaml` emitter with a jqwik round-trip property against SnakeYAML
  - _Requirements: 1.1, 1.9_
- [x] 3.1. `OpenApiGenerator` + golden `bank.openapi.yaml` + swagger-parser validation
  - _Requirements: 1.1-1.10_

Plan Task 7

- [x] 4. `SoapClient`, `SoapFaultException`, `SoapTransportException` in `runtime` with tests (stub HttpServer)
  - _Requirements: 2.4, 2.6, 2.9_
- [x] 4.1. POM: JMustache, runtime-src resource copy + index (antrun), filtered versions, maven-failsafe
  - _Requirements: 2.2, 7.2_
- [x] 5. `ProxyGenerator`: templates, copied runtime sources, `model.json`, Problem mapping, BigDecimal Jackson flags;
     `Escapes` for untrusted names/docs; in-process javac compile test (bank + hostile model), tagged `fast`
  - _Requirements: 2.1-2.8, 6.1_
- [x] 6. `Generator` + `GeneratedFiles` (layout, report, README, deterministic zip, path validation)
  - _Requirements: 5.1-5.5_
- [x] 7. `GeneratedProjectIT` part 1: mvn package generated proxy, run against mock-bank: GetBalance, Transfer
     (exact 1234567890.123456789 to the ledger), GetStatement, 400 path, SOAP Client fault, invalid JSON
  - _Requirements: 2.6, 6.1, 7.2, 7.3_

Plan Task 8

- [x] 8. `TestGenerator`: stub SOAP server, shared Spring context, contract tests per operation (fixed-seed
     valid requests, unknown field, Client/Server faults, non-SOAP error page), decimal-exactness cases
  - _Requirements: 3.1-3.4, 3.6, 6.3_
- [x] 9. Generated jqwik round-trip properties over model.json (3.1-3.3, 3.6), tagged `fast`
  - _Requirements: 3.5_
- [x] 9.1. `GeneratedProjectIT` asserts the generated tests ran inside the generated build (surefire reports,
      zero failures/skips). Mutation check: Client fault mapped to 502 in the template failed every contract class.
  - _Requirements: 3.6, 7.2_

Plan Task 9

- [x] 10. Decide MCP decimal handling: configured `JacksonMcpJsonMapper` (BigDecimal), decimals stay
      `type: number`; spike showed the SDK default turns 1234567890.123456789 into a double (decisions.md section 7)
  - _Requirements: 6.2, 6.4_
- [x] 11. `McpServerGenerator`: tools.json (JSON Schema with `$defs`, simple roots wrapped as `{value}`), main
      class, stderr logging, shaded jar, README + Kiro snippet; `$ref`-resolution property over random models;
      in-process javac against the real SDK
  - _Requirements: 4.1-4.6_
- [x] 12. `GeneratedProjectIT` part 2: mvn package the generated MCP server, java -jar over stdio:
      `tools/list`, `tools/call` GetBalance and Transfer (exact decimal to the ledger), SOAP fault as
      `isError`, schema-invalid argument rejected before SOAP. Mutation check: SDK default mapper in the
      template failed the exact-decimal test (bank received 1234567890.1234567)
  - _Requirements: 4.4, 4.5, 6.2, 7.2_
- [x] 13. Extend the Kiro hook to `generators` fast tests (done early, before Task 6 code)
  - _Requirements: 7.1, 7.3_

In-browser preview

- [x] 14. `SoapClient.envelope` / `requestHeaders` (static, used by `call`), `OpenApiGenerator.document`,
      `SampleRequests`, `PreviewGenerator` -> `preview.json`. Tests: OpenAPI JSON equals the YAML, the
      Transfer envelope keeps `1234567890.123456789`, envelope and headers equal what a real `SoapClient`
      sends to a stub (SOAP 1.1 and 1.2), required fan-out omitted in < 2 s, tight output budget still
      generates, and the preview's envelope posted to the in-process mock bank is parsed (web test)
  - _Requirements: 8.1-8.5_
- [x] 15. UI: Conversion Report, OpenAPI 3.0 Spec, MCP Server Tools, JSON ↔ SOAP Sample tabs plus the
      existing file browser as "All files"; all text rendered as text
  - _Requirements: 8.1, 8.6_

Hardening and SOAP 1.2 (added after the first pass; each verified against the code and tests)

- [x] 16. `SoapClient` hardening: whole-exchange read timeout (trickling body), `LimitedBody` size cap
      (`soap.max-response-bytes`, declared and chunked), Content-Type charset decoding, fault code resolved as a
      QName (`app:Client` is not a client fault), fault text truncated to `MAX_FAULT_STRING` = 1024, `soapAction`
      header quoting, endpoint must be http(s) with a host. Tests: `SoapClientHardeningTest`
  - _Requirements: 2.7, 2.9, 2.10, 2.11, 2.12_
- [x] 17. SOAP 1.2 in `runtime` and the generators: `SoapClient.envelope` / `requestHeaders` per version
      (`action` in the Content-Type, no `SOAPAction`), `Sender`/`Receiver` faults on any HTTP status, `Reason/Text`
      language choice, other-version envelope is a bad response, `Faults` names per version, version-aware stub
      and contract tests. Tests: `SoapClient12Test`, `PreviewGeneratorTest` (SOAP 1.2 sample), web
      `GenerateApiTest.soap12SampleGeneratesASoap12Project`
  - _Requirements: 2.4, 2.6, 3.2, 3.3, 8.4_
- [x] 18. `GeneratedProject12IT`: generate from the SOAP 1.2 sample WSDL, `mvn package` the generated proxy,
      run it against mock-bank `/mock-bank/ws12`: generated contract tests ran with zero failures and skips,
      GetBalance, Transfer (exact decimal to the ledger), `Sender` fault as 400 with fault fields
  - _Requirements: 2.4, 2.6, 3.2, 3.3, 3.6, 7.2_
- [x] 19. Output limits: `Generator.checkSchemaSize` via `JsonSchemas.reachableNamedCount` (`LIMIT_TOOL_SCHEMAS`,
      refused before building, under 2 s), `GeneratedFiles` byte budget (`LIMIT_OUTPUT`), `GenerationLimitException`
      answered as 422 by `web`. Tests: `GenerationLimitsTest`, `GenerateApiConfigTest`
  - _Requirements: 5.6_
- [x] 20. Recursive types: `ModelArbitraries` recursion cut-off (`MAX_TYPE_REPEATS`, `MAX_PATH`), `SampleRequests`
      skips optional recursion. Tests: `RecursiveTypeProperties` (runtime), `GenerationLimitsTest.recursiveTreeGeneratesAndCompiles`
  - _Requirements: 5.7, 8.5_
- [x] 21. Escaping and naming of untrusted WSDL text: `Escapes`, `Names` (bounded, reserved names, case-insensitive
      uniqueness), `GeneratedFiles` path validation, endpoint credentials never copied. Tests:
      `GeneratorHardeningTest`, `ProxyGeneratorTest.hostileNamesAndDocumentationStillCompile`
  - _Requirements: 2.5, 4.2, 5.4, 5.5_
- [x] 22. Exact decimals in the JSON tree of the generated MCP server: `JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES`
      disabled, plain BigDecimal output (`2500.00` stays `2500.00`). Tests: `McpServerGeneratorTest`,
      `GeneratedProjectIT` part 2
  - _Requirements: 6.2_
- [x] 23. Decimals as strings in MCP tool schemas, after a real Kiro tool call sent `1234567890.1234567`
      for `1234567890.123456789` (the client rounds JSON numbers to doubles): `JsonSchemas` decimal-as-string
      for tools, `DECIMAL_HINT` in descriptions, README and UI text. Tests:
      `McpServerGeneratorTest.req6_4_decimalsAreStringsSoNoClientCanRoundThem`, `GeneratedProjectIT`
      (string amount reaches the ledger exactly; a JSON number and `"12,50"` are refused before SOAP)
  - _Requirements: 6.4_

## Notes

- All tasks are complete; this plan documents the finished module. No unchecked work was found when
  comparing `requirements.md` and `design.md` with the code and tests.
- Correctness properties are covered by existing tasks: Property 1 by task 3, Property 2 by task 11,
  Property 3 by task 9 (and task 20 for recursion).
- `GeneratedProjectIT` and `GeneratedProject12IT` run in the `verify` phase only and never in hooks.

## Task Dependency Graph

```json
{
  "waves": [
    { "id": 0, "tasks": ["1", "2"] },
    { "id": 1, "tasks": ["3.1", "4.1"] },
    { "id": 2, "tasks": ["5", "10"] },
    { "id": 3, "tasks": ["6", "8", "11", "16"] },
    { "id": 4, "tasks": ["7", "12", "17", "19", "20", "21", "22"] },
    { "id": 5, "tasks": ["9.1", "13", "14", "18"] },
    { "id": 6, "tasks": ["15"] }
  ]
}
```
