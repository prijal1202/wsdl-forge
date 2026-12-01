# Design Document

WSDL Parser and Canonical Model

## Overview

The `core` module turns an uploaded WSDL 1.1 document into the canonical model that every
generator and the `runtime` converter consume. Uploads are parsed with a hardened DOM, nothing is
fetched, and unsupported features become warnings with a location. Requirements:
`requirements.md` in this folder.

The module is finished (all tasks in `tasks.md` are done). This document describes what the code does.

## Architecture

```mermaid
flowchart LR
    IN["WSDL bytes"] --> SX["SecureXml.parse"]
    SX --> RC{"root is wsdl:definitions?"}
    RC --> W4["WSDL4J on a copy without wsdl:types"]
    RC --> SEC["WS-Policy / WS-Security scan"]
    RC --> XS["XmlSchemaCollection, no-fetch resolver"]
    W4 --> PC["port choice, SoapBinding"]
    PC --> OPS["operation checks"]
    OPS --> SW["SchemaWalker"]
    XS --> SW
    SW --> M["ServiceModel"]
    M --> CY["required-field cycle check"]
    CY --> PR["ParseResult"]
```

`WsdlParser.parse` runs these steps in order:

1. `SecureXml.parse(bytes)`: namespace-aware DOM from the JDK's built-in parser, DOCTYPE
   disallowed, no external access, element depth capped at 256.
2. The root must be `{http://schemas.xmlsoap.org/wsdl/}definitions`, else a fatal error (this
   rejects WSDL 2.0).
3. `WSDLReader.readWSDL(refusingLocator, definitions)` with `importDocuments=false`, on a copy with
   every `wsdl:types` removed (WSDL4J would otherwise fetch `xs:import` locations inside them). The
   locator answers every import with "not available", as a second guard. `wsdl:import` ->
   `EXTERNAL_IMPORT`.
4. DOM scan for WS-Policy / WS-Security namespaces -> one `WS_SECURITY` warning.
5. XmlSchema: every inline `xs:schema` element, from every `wsdl:types`, is read into one
   `XmlSchemaCollection` with a resolver that never fetches. It returns an empty schema and records
   `EXTERNAL_IMPORT`. More than one target namespace -> `MULTIPLE_NAMESPACES`.
6. Pick one port, walking `wsdl:service` / `wsdl:port` in document order (WSDL4J's own maps are
   hash-ordered): the first SOAP 1.1 port wins, else the first SOAP 1.2 port; the others are
   reported with `MULTIPLE_PORTS`. Ports with an undefined or non-SOAP binding are skipped with
   `UNSUPPORTED_BINDING`. A chosen port without an address emits `NO_ADDRESS`. Without any SOAP
   port, fall back to the first SOAP binding in document order (1.1 first),
   `endpointUrl = null` (`NO_ADDRESS`). Exactly one binding is used, so operations are never merged
   across bindings, and the model has one SOAP version.
   `SoapBinding` (one record per chosen binding) reads the `soap:` or the `soap12:` extensibility
   elements according to the binding's version, so the operation checks in step 7 exist once.
7. More than the operation limit -> fatal `LIMIT_OPERATIONS`. Then, for each binding operation in
   order: duplicate name (`DUPLICATE_OPERATION`), name pattern (`UNSUPPORTED_NAME`), style from the
   operation or else the binding (`RPC_STYLE`), missing input (`UNSUPPORTED_MESSAGE`), missing
   output (`ONE_WAY_OPERATION`), encoded use (`ENCODED_USE`), headers (`SOAP_HEADER`), and exactly
   one body part bound to an element (`UNSUPPORTED_MESSAGE`). Body parts are those named by
   `soap:body parts=`; without it, every part not bound by a `soap:header` of the same message, or
   every part when that leaves none. Then the input and output elements are walked.
8. Fatal (`WsdlParseException`) when zero operations remain.
9. The finished model is checked for required-field cycles (`UNSATISFIABLE_RECURSION`, fatal).
10. Any other exception from WSDL4J or XmlSchema is wrapped in `WsdlParseException`, with the
    exception type and a message cut to 200 characters, so the web layer answers 422, never 500.

## Components and Interfaces

Model records live in `runtime` (`dev.wsdlforge.runtime.model`). The `runtime` module is JDK-only
and its sources are copied into every generated proxy, so the generated proxy and the generator
share one definition of the model. The parser lives in `core` (`dev.wsdlforge.core`).

```
WsdlParser          bytes -> ParseResult; root check, WSDL4J and schema reading, port choice,
                    operation checks, operation limit, required-field cycle check
WsdlParser.Limits   maxOperations, maxTypes, maxTypeDepth; DEFAULT = (200, 1000, 64)
SchemaWalker        XSD core subset -> TypeModels; type ids, extension flattening, occurrence and
                    name checks, LIMIT_TYPES and LIMIT_DEPTH
SoapBinding         adapter over the soap: or soap12: elements of the chosen binding
                    (style, soapAction, body use, body parts, headers, address)
SecureXml           hardened namespace-aware DOM builder; DOCTYPE refused, depth capped at 256
ModelJson           deterministic model.json
Warning             code, message, location
ParseResult         model + warnings
WsdlParseException  fatal error: message + the warnings collected so far
```

Dependencies: `runtime`, WSDL4J 1.6.3, XmlSchema 2.3.3, Jackson (for `model.json` only).

## Data Models

```
ServiceModel(name, targetNamespace, endpointUrl, soapVersion: SOAP_11|SOAP_12, operations[], types{id -> TypeModel})
OperationModel(name, soapAction, documentation, input: ElementRef, output: ElementRef)
ElementRef(namespace, localName, typeId)            top-level element of a message part
TypeModel(id, kind: COMPLEX|SIMPLE, base: BuiltIn?, enumValues[], fields[])
FieldModel(name, namespace, typeId, minOccurs, maxOccurs)   maxOccurs -1 = unbounded
BuiltIn: STRING, INT, LONG, INTEGER, DECIMAL, BOOLEAN, DATE, DATE_TIME
Warning(code, message, location)
ParseResult(model: ServiceModel, warnings[])
```

A single `TypeModel` record (with `kind`) instead of a sealed hierarchy keeps `runtime` free of
JSON annotations and keeps Mustache templates simple. Built-ins appear in `types` as
`xs:string`, `xs:int` and so on (SIMPLE, no enum values). They are added only when used.
`INTEGER` (`xs:integer`) is arbitrary precision.

Built-in mapping (Requirements 3.1, 3.2):

| XSD type                                                                                                    | Built-in                                               |
| ----------------------------------------------------------------------------------------------------------- | ------------------------------------------------------ |
| `string`, `normalizedString`, `token`                                                                       | `STRING`                                               |
| `int`, `short`, `byte`, `unsignedByte`, `unsignedShort`                                                     | `INT`                                                  |
| `long`, `unsignedInt`                                                                                       | `LONG`                                                 |
| `integer`, `nonNegativeInteger`, `positiveInteger`, `negativeInteger`, `nonPositiveInteger`, `unsignedLong` | `INTEGER`                                              |
| `decimal`, `boolean`, `date`, `dateTime`                                                                    | `DECIMAL`, `BOOLEAN`, `DATE`, `DATE_TIME`              |
| any other `xs:` type, or an element with no type (`anyType`)                                                | `STRING` and `UNSUPPORTED_BUILTIN`, once per type name |

Narrower integer types widen so that no value the schema allows is refused. The converter does not
enforce the narrower range; the backend does. `xs:float` and `xs:double` stay strings because JSON
has no NaN or INF.

Type ids: named type -> its local name. Anonymous type of a top-level element -> the element
name. Anonymous type of a local element -> `<ParentTypeId><FieldName>`. On collision, a numeric
suffix is appended. Resolution is memoized by schema object identity, and the id is reserved
before recursing, so recursive types terminate.

Warning locations are readable paths, for example `binding[BankSoapBinding]/operation[GetBalance]`
or `type[Account]/choice`. Warnings are returned in the order they are found (Requirement 4.1).
`ModelJson` writes `model.json` deterministically (Requirement 4.2).

## Schema walk

`SchemaWalker` resolves each operation's input and output element and every type reachable from
them. Types that no operation reaches are not in the model.

- Content: an `xs:sequence` (nested sequences are inlined) becomes fields in document order.
  `xs:choice`, `xs:all`, `xs:any` and `xs:group` are dropped with `XSD_CHOICE`, `XSD_ALL`,
  `XSD_ANY` and `XSD_GROUP`. Occurrence bounds on a sequence itself are ignored with `XSD_GROUP`.
  Attributes are ignored with `XSD_ATTRIBUTE`. Mixed content keeps the elements and emits
  `XSD_DERIVATION`.
- `complexContent` extension (Requirements 3.14, 3.15): the base type is resolved first through
  the same memoized walk, so its fields are already flattened to any depth. Its fields are copied,
  then the extension's own fields follow. A base of `xs:anyType` adds nothing. When the base is
  still being resolved (its slot is reserved, so the type extends itself directly or through its
  bases) or is not a complex type, the extension keeps only its own fields and `XSD_DERIVATION`
  names the base. `complexContent` restriction and `simpleContent` produce an empty complex type
  and `XSD_DERIVATION`.
- Field namespace: from `form`, else `elementFormDefault`, else empty. A `ref=` field uses the
  referenced element's namespace. An unresolved `ref=` becomes a string field and
  `UNRESOLVED_TYPE`.
- Field names: a name that is not an XML NCName drops the field with `XSD_INVALID_NAME`
  (Requirement 3.12).
- Occurrences (Requirement 3.13): `maxOccurs` above the `int` range is unbounded. `minOccurs` is
  clamped to `0..min(maxOccurs, 1000)` with `XSD_OCCURS`. `maxOccurs="0"` drops the field with
  `XSD_OCCURS`.
- Duplicate names (Requirement 3.11): checked after flattening. The first field wins, so a base
  field beats an extension field of the same name; each dropped field emits `XSD_DUPLICATE_FIELD`.
- Simple types: a restriction takes the built-in of its base (through chains of named simple
  types) and keeps `xs:enumeration` values in order. `xs:list` and `xs:union` become string with
  `XSD_LIST_UNION`. `nillable` elements are kept and emit `XSD_NILLABLE`.

## Resource limits

Requirement 5. Defaults are `WsdlParser.Limits.DEFAULT`; tests pass smaller limits through
`new WsdlParser(new Limits(...))`.

| Limit              | Default | Where                                                                    | Result                           |
| ------------------ | ------- | ------------------------------------------------------------------------ | -------------------------------- |
| XML element depth  | 256     | `SecureXml.MAX_ELEMENT_DEPTH`, the JDK `maxElementDepth` parser property | fatal, before any schema is read |
| Binding operations | 200     | `Limits.maxOperations`, before any operation is walked                   | fatal, `LIMIT_OPERATIONS`        |
| Reachable types    | 1000    | `Limits.maxTypes`, in `SchemaWalker` before each new type                | fatal, `LIMIT_TYPES`             |
| Type nesting depth | 64      | `Limits.maxTypeDepth`, a depth counter in `SchemaWalker`                 | fatal, `LIMIT_DEPTH`             |

XmlSchema reads schemas recursively, so the XML depth cap protects its stack. The type limits are
checked before recursing, so the walk cannot overflow the stack either.

Required-field cycles: an iterative depth-first search over complex types, following only fields
with `minOccurs >= 1` whose type is complex. A cycle means no finite message exists; the error
names the path (for example `Node -> Node`). Recursion through optional or zero-minimum repeated
fields, such as a tree, is not followed and stays supported.

## Correctness Properties

_A property is a characteristic or behavior that should hold true across all valid executions of a system-essentially, a formal statement about what the system should do. Properties serve as the bridge between human-readable specifications and machine-verifiable correctness guarantees._

Only properties that have a jqwik test today are listed. Everything else is covered by example tests.
All three run in `BankRoundTripProperties` over values that `ModelArbitraries` generates for the
input and output element of every operation in the parsed `bank.wsdl` model.

### Property 1: JSON -> XML -> JSON is lossless

For any generated value, converting it to XML with the shipped `JsonXmlConverter` and back to JSON
returns an equal value.

**Validates: Requirements 3.3, 3.6** (and Converter Requirement 3.4)

### Property 2: Any valid backend rendering reads back

For any generated value, XML rendered from it by `XmlRenderer` with random rendering choices reads
back through the converter to an equal value.

**Validates: Requirements 3.3, 3.6** (and Converter Requirement 3.4)

### Property 3: Absent optional fields stay absent

For any generated value, the XML the converter writes contains no element for an optional field
that the value leaves out.

**Validates: Requirements 3.3** (and Converter Requirement 3.4)

## Error Handling

`WsdlParseException` carries a message and the warnings collected so far, including the limit and
cycle warnings that caused it. The web layer maps it to HTTP 422 with a JSON body.

| Situation                                                                   | Result                                                                   |
| --------------------------------------------------------------------------- | ------------------------------------------------------------------------ |
| Not well-formed XML, DOCTYPE, or XML deeper than 256 elements               | fatal                                                                    |
| Root is not `wsdl:definitions` (for example WSDL 2.0)                       | fatal, no warnings                                                       |
| WSDL4J or XmlSchema rejects the document                                    | fatal, with the warnings so far                                          |
| `LIMIT_OPERATIONS`, `LIMIT_TYPES`, `LIMIT_DEPTH`, `UNSATISFIABLE_RECURSION` | fatal, with that warning                                                 |
| No usable operation remains                                                 | fatal, with all warnings                                                 |
| Any other unchecked exception during parsing                                | wrapped as fatal; exception type and a message of at most 200 characters |
| Unsupported feature                                                         | warning with a location; parsing continues                               |

## Testing Strategy

Example tests cover structure, warnings, fatal cases, hardening and limits; jqwik properties cover
the round trip through the converter (Properties 1 to 3). Fast tests carry the `fast` tag so the
Kiro hook runs them.

- Fixtures are built inline with `Wsdls.Builder` (`soap12()` swaps the binding namespace);
  `Wsdls.resource("bank.wsdl")` loads the shared bank fixture. The golden model is
  `core/src/test/resources/bank.model.json`.
- `WsdlParserTest`: golden test (`bank.wsdl` -> `bank.model.json`, JSON tree equality, zero
  warnings); one negative fixture per warning code group (rpc/encoded, choice/attribute/any,
  derivation, ws-security, external import, unknown built-in, one-way, multi-part, duplicate
  fields); fatal cases (not XML, DOCTYPE, WSDL 2.0, no SOAP binding).
- `WsdlParserHardeningTest`: the production review cases (Task 8).
- `Soap12ParserTest`: the structure tests for SOAP 1.2, plus a dual-port test for the version
  preference.
- `XsdExtensionTest` (tagged `fast`): `complexContent` extension flattening and its
  `XSD_DERIVATION` cases.
- `ParserLimitsTest`: every Requirement 5 limit, the required-cycle error, and optional recursion.
- `SsrfCanary`: a localhost HTTP server that records every request, and a WSDL that points every
  fetch vector at it and at the cloud metadata address. A safe parse produces zero hits. It is
  exported in the core test-jar so the web module's upload test reuses it.
- `BankRoundTripProperties` (jqwik, tagged `fast`): Properties 1 to 3.
