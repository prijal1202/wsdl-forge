# Implementation Plan

Model-driven JSON <-> XML Converter

## Overview

This plan builds the model-driven JSON <-> XML converter in the `runtime` module, using only JDK DOM/StAX and no JAXB. The converter is copied into every generated proxy, and the generated MCP server reaches it through the generated proxy. The plan covers requests (`toXml`), responses (`toJson`), hardening, and jqwik round-trip properties.

## Tasks

- [x] 1. `ConversionException`, `RuntimeXml` (hardened parser, escaping, XML 1.0 char check)
  - _Requirements: 1.12, 1.13, 2.8_
- [x] 2. `JsonXmlConverter.toXml` with validation and namespace declarations
  - _Requirements: 1.1-1.11_
- [x] 3. `JsonXmlConverter.toJson` (lenient read, canonical output)
  - _Requirements: 2.1-2.7_
- [x] 4. Example tests: empty list, special characters, CR, decimals, invalid chars, input errors
  - _Requirements: 1.4-1.13, 2.1-2.7_
- [x] 5. jqwik `ModelArbitraries` + `XmlRenderer`; properties for 3.1-3.3, tagged `fast`; tries via Maven property
  - _Requirements: 3.1-3.3, 3.5_
- [x] 6. bank.wsdl round-trip properties in `core` via runtime test-jar
  - _Requirements: 3.4_
- [x] 7. Enforcer dependency budget on `runtime`; Kiro hook running fast tests on save
  - _Requirements: 3.5, 4.1_
- [x] 8. Decimal exactness property (31 digits, scale 0..20, trailing zeros) and bank-amount examples
  - _Requirements: 3.6_
- [x] 9. Hardening: depth limit (256) on read and write, `xsi:nil` as absent, number bounds on read, 40-character value quotes in errors; `ConverterHardeningTest` tagged `fast`
  - _Requirements: 1.8, 1.10, 1.14, 2.8-2.12_

## Task Dependency Graph

```json
{
  "waves": [
    { "id": 0, "tasks": ["1"] },
    { "id": 1, "tasks": ["2", "3"] },
    { "id": 2, "tasks": ["4", "5", "9"] },
    { "id": 3, "tasks": ["6", "7", "8"] }
  ]
}
```

## Notes

- Property tests use jqwik, tagged `fast` with 100 tries, and 1000 tries in full runs (Requirement 3.5).
- The generated-project build test is slow and is never run by hooks.
- Requirement numbers refer to `.kiro/specs/converter/requirements.md`.
