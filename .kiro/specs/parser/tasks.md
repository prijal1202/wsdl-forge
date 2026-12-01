# Implementation Plan

## Overview

WSDL Parser and Canonical Model

## Tasks

- [x] 1. Model records in `runtime` (`ServiceModel`, `OperationModel`, `ElementRef`, `TypeModel`, `FieldModel`, `BuiltIn`)
  - _Requirements: 3.1, 3.3, 3.4, 3.6_
- [x] 2. `SecureXml` hardened DOM parsing and `WsdlParseException`
  - _Requirements: 1.1, 1.4_
- [x] 3. WSDL structure: services, ports, SOAP 1.1/1.2, style/use, parts, headers, one-way, multiple ports
  - _Requirements: 2.1-2.8, 2.10-2.12_
- [x] 4. WS-Security / WS-Policy detection and external import warnings without fetching
  - _Requirements: 1.2, 1.3, 2.9_
- [x] 5. XSD walker: built-ins, sequences, occurs, enums, refs, forms, unsupported constructs, unique ids
  - _Requirements: 3.1-3.10_
- [x] 6. `ModelJson` deterministic serialization
  - _Requirements: 4.2_
- [x] 7. Tests: golden `bank.wsdl`, negative fixtures per warning group, fatal cases
  - _Requirements: 4.1, 4.3, and all warning codes_
- [x] 8. Hardening from the production review: every `wsdl:types` stripped before WSDL4J plus a refusing locator; every processing error is fatal or a warning; document-order port and binding choice; unsupported bindings, missing address, duplicate and invalid operation names, header parts, invalid element names and occurrence bounds
  - _Requirements: 1.5, 1.6, 2.6, 2.10, 2.13-2.17, 3.12, 3.13_
- [x] 9. SOAP 1.2 document/literal: `SoapVersion` in the model, a `SoapBinding` adapter over `soap:` and `soap12:` elements, version preference across ports
  - _Requirements: 2.2, 2.3, 2.8, 2.10, 2.12, 2.15_
- [x] 10. XSD flattening and field hygiene: `complexContent` extension flattened base-first to any depth, `xs:anyType` base adds nothing, self-extending or non-complex bases keep their own fields with `XSD_DERIVATION`, repeated field names dropped with `XSD_DUPLICATE_FIELD`
  - _Requirements: 3.11, 3.14, 3.15_
- [x] 11. Resource limits: XML depth 256 in `SecureXml`, `WsdlParser.Limits` for operations, reachable types and type depth checked while walking, `UNSATISFIABLE_RECURSION` for required-field cycles, optional recursion still supported
  - _Requirements: 5.1-5.6_

## Notes

- All tasks are complete; this plan documents the finished module. Tasks 10 and 11 were added
  afterwards to record work that was already implemented and tested, so every requirement is
  traced to a task.
- Properties 1 to 3 in `design.md` are checked by `BankRoundTripProperties`, tagged `fast`.

## Task Dependency Graph

```json
{
  "waves": [
    { "id": 0, "tasks": ["1", "2"] },
    { "id": 1, "tasks": ["3", "4", "5", "6"] },
    { "id": 2, "tasks": ["7"] },
    { "id": 3, "tasks": ["8"] },
    { "id": 4, "tasks": ["9", "10", "11"] }
  ]
}
```
