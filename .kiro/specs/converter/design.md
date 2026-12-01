# Design Document

Model-driven JSON <-> XML Converter

## Overview

`runtime` converts between JSON values and SOAP body payload XML using only the canonical model.
It ships inside every generated proxy, so it depends on the JDK alone (DOM and StAX), with no
JAXB or XJC. JSON values are plain Java objects (`Map`, `List`, `String`, `Number`, `Boolean`), so
the generated proxy (Jackson) and any other caller can hand over already-parsed JSON. Requirements:
`requirements.md` in this folder.

## Architecture

```mermaid
flowchart LR
    Client["REST client / generated MCP server"] -->|JSON| Proxy["generated proxy"]
    Proxy -->|"Map / List / scalars"| ToXml["JsonXmlConverter.toXml"]
    ToXml -->|payload XML| Soap["SoapClient"]
    Soap -->|SOAP 1.1 / 1.2| Backend["legacy SOAP service"]
    Backend --> Soap
    Soap -->|"body payload Element"| ToJson["JsonXmlConverter.toJson"]
    ToJson -->|canonical JSON| Proxy
    Model["ServiceModel (canonical model)"] -.-> ToXml
    Model -.-> ToJson
```

- Conversion is driven by the canonical model only: no generated classes per WSDL.
- Requests are validated strictly (Requirement 1). Responses are read leniently (Requirement 2.11).
- `SoapClient` builds the envelope; the converter handles only the body payload element.
- The generated MCP server never calls the converter directly. It forwards tool calls to the
  generated proxy over REST.

## Components and Interfaces

All in package `dev.wsdlforge.runtime`.

### `JsonXmlConverter`

```java
JsonXmlConverter(ServiceModel model)
String toXml(ElementRef root, Object json)                    // payload element only, no envelope
Object toJson(ElementRef root, String xml)
Object toJson(ElementRef root, org.w3c.dom.Element element)   // used by SoapClient
static final int MAX_DEPTH = 256                              // Requirements 1.14, 2.8
static final int MAX_NUMBER_DIGITS = 1000                     // Requirements 1.8, 2.10
```

The root type is normally complex (document/literal wrapped). A simple root is supported: its
JSON value is the scalar. A converter instance is thread-safe; per-root namespace plans and
per-type field-name sets are memoized in `ConcurrentHashMap`s.

### `RuntimeXml`

```java
static Document parse(String xml)
static Document parse(byte[] xml, Charset charset)   // transport charset overrides the XML declaration
static DocumentBuilder newBuilder()
static int appendEscaped(StringBuilder out, String text, boolean attribute)   // -1, or index of first bad char
static final int MAX_ELEMENT_DEPTH = 256
```

Hardened parsing and text escaping. It duplicates the settings of `core.SecureXml` because
`runtime` cannot depend on `core`.

### `ConversionException`

```java
ConversionException(String path, String message)   // message is "<path>: <message>"
String path()                                      // JSONPath-like, e.g. $.line[2].amount
```

### Writing (`toXml`)

A `StringBuilder` writer, not `XMLStreamWriter`, because StAX does not escape `\r`, and the
parser would normalize it to `\n` (breaks Requirement 1.12).

- Namespaces reachable from the root type are collected once per root (memoized) and declared on
  the root as `ns1..nN` in discovery order. Unqualified elements are written without a prefix; no
  default namespace is ever declared, so they stay in no namespace.
- Child elements are written in model field order, whatever the JSON key order.
- Each element increments a depth counter; past `MAX_DEPTH` the write fails (Requirement 1.14),
  so recursive types cannot recurse without bound.
- Text escaping: `&` `<` `>` `\r` become entities. Characters are checked by code point against
  the XML 1.0 `Char` production, so unpaired surrogates and control characters fail
  (Requirement 1.13).

### Reading (`toJson`)

- XML text is parsed with `RuntimeXml`. `SoapClient` passes the body payload `Element` directly.
- The root element's namespace and local name must match the `ElementRef` (Requirement 2.1).
- Children are grouped by `{namespace}localName` and then mapped in field order into a
  `LinkedHashMap`. Unknown children are ignored (Requirement 2.3).
- A child with `xsi:nil="true"` or `xsi:nil="1"` is skipped before grouping, so it yields no key
  for a single field and no item for a repeated field (Requirement 2.9).
- The reader keeps its own depth counter as well as the parser limit, because an `Element` passed
  in by `SoapClient` may come from a document the converter did not parse (Requirement 2.8).

## Data Models

The canonical model records live in `dev.wsdlforge.runtime.model` so the generator and the
generated proxy share them.

| Record / enum  | Fields                                                        | Notes                                                                                           |
| -------------- | ------------------------------------------------------------- | ----------------------------------------------------------------------------------------------- |
| `ServiceModel` | types by id, operations, SOAP version                         | `type(id)` looks up a `TypeModel`                                                               |
| `ElementRef`   | `namespace`, `localName`, `typeId`                            | A top-level schema element used as a body payload; `""` namespace = unqualified                 |
| `TypeModel`    | `id`, `kind` (COMPLEX/SIMPLE), `base`, `enumValues`, `fields` | `baseOrString()` treats a missing base as string; `isEnum()` = simple with values               |
| `FieldModel`   | `name`, `namespace`, `typeId`, `minOccurs`, `maxOccurs`       | `UNBOUNDED = -1`; `repeated()` when maxOccurs > 1 or unbounded; `optional()` when minOccurs = 0 |
| `BuiltIn`      | STRING, INT, LONG, INTEGER, DECIMAL, BOOLEAN, DATE, DATE_TIME | Narrower XSD integers are widened by the parser                                                 |

The field `name` is both the element local name and the JSON property name.

### Value mapping

| Built-in   | JSON in (accepted)                                                                 | XML               | JSON out                                     |
| ---------- | ---------------------------------------------------------------------------------- | ----------------- | -------------------------------------------- |
| STRING     | String                                                                             | as-is             | String, text kept exactly                    |
| INT / LONG | integral Number or numeric String, range-checked                                   | decimal digits    | Integer / Long                               |
| INTEGER    | integral Number or numeric String, digits bounded                                  | decimal digits    | BigInteger                                   |
| DECIMAL    | Number or numeric String, digits and scale bounded                                 | `toPlainString()` | BigDecimal (exponent form accepted)          |
| BOOLEAN    | Boolean or `"true"`/`"false"`                                                      | true/false        | Boolean (`1`/`0` accepted on read)           |
| DATE       | ISO-8601 date String (validated)                                                   | as-is             | String (trimmed lexical form)                |
| DATE_TIME  | ISO-8601 local or offset date-time String (validated); bracketed zone ids rejected | as-is             | String (trimmed lexical form)                |
| enum       | one of the declared values                                                         | as-is             | String; undeclared values returned unchanged |

- Every type except STRING and enums is trimmed on read (Requirement 2.6).
- `Double` and `Float` go through `BigDecimal.valueOf`; NaN and Infinity are rejected. The
  generated proxy configures Jackson with `USE_BIG_DECIMAL_FOR_FLOATS` so decimals never pass
  through binary floating point.
- Number bounds (Requirements 1.8, 2.10): at most `MAX_NUMBER_DIGITS` digits before the point and
  a scale within -1000..1000, checked before any arithmetic. INT and LONG values with more than
  19 integer digits fail before conversion to `BigInteger`. On read, an INTEGER text longer than
  1001 characters fails before `BigInteger` parsing, which is quadratic in length.

## Correctness Properties

Each property is a jqwik `@Property` (Requirement 3).

### Property 1: JSON round trip

For any generated model and canonical value `v` of its root type, `toJson(toXml(v))` equals `v`.
Test: `RoundTripProperties.jsonToXmlToJsonIsLossless`.

_Validates: Requirement 3.1_

### Property 2: Any rendering reads back

For any `v` rendered by `XmlRenderer` with random prefixes, default namespaces, whitespace and
CDATA as `x`, `toJson(x)` equals `v`, and so does `toJson(toXml(toJson(x)))`.
Test: `RoundTripProperties.anyXmlRenderingReadsBackToTheSameJson`.

_Validates: Requirement 3.2_

### Property 3: Absent optionals stay absent

Every optional single-valued field missing from `v` produces no element in `toXml(v)`.
Test: `RoundTripProperties.absentOptionalsProduceNoElements`.

_Validates: Requirement 3.3_

### Property 4: bank.wsdl

Properties 1 to 3 hold for every operation's input and output types in `bank.wsdl`.
Test: `core` `BankRoundTripProperties`.

_Validates: Requirement 3.4_

### Property 5: Decimal exactness

For any `BigDecimal` up to 31 significant digits and scale 0..20, the round trip keeps unscaled
value and scale, and the XML text is `toPlainString()`.
Test: `RoundTripProperties.decimalsSurviveExactly`.

_Validates: Requirement 3.6_

### Property 6: Recursive types terminate

Values of a recursive type round trip without unbounded recursion.
Test: `RecursiveTypeProperties.recursiveValuesRoundTrip`.

_Validates: Requirement 1.14_

## Error Handling

- All conversion failures throw `ConversionException` with a JSONPath-like `path`, such as
  `$.line[2].amount`, and a message saying what was expected (allowed fields, allowed enum
  values, the occurs range, the ISO-8601 form).
- Requests fail on: missing required fields or arrays, null array items, wrong JSON shape,
  unknown keys, occurs out of range, out-of-range or non-integral numbers, oversized numbers,
  non-ISO dates, undeclared enum values, characters not allowed in XML 1.0, and nesting deeper
  than 256 levels.
- Responses fail only on data that cannot be represented: root element mismatch, a single-valued
  field occurring more than once, invalid numbers or booleans, oversized numbers, invalid XML,
  a DOCTYPE, and nesting deeper than 256 levels (Requirement 2.11).
- Error messages quote at most 40 characters of any value, followed by `...` when cut
  (Requirement 2.12), so backend text such as a stack trace does not reach clients.
- A namespace URI containing a character not allowed in XML is a model bug, not bad input, and
  throws `IllegalStateException`.

### XML hardening (Requirement 2.8)

`RuntimeXml` uses `DocumentBuilderFactory.newDefaultInstance()` so a JAXP provider on the
generated proxy's classpath cannot override the settings. It is namespace-aware, disallows
DOCTYPE, disables external general and parameter entities, sets `FEATURE_SECURE_PROCESSING`,
empties `ACCESS_EXTERNAL_DTD` and `ACCESS_EXTERNAL_SCHEMA`, disables XInclude and entity
expansion, and sets the JDK `maxElementDepth` property to 256. Parse errors are rethrown.

## Testing Strategy

- `runtime` example tests: `JsonXmlConverterTest` (Requirements 1 and 2: empty lists, special
  characters, CR, decimals, invalid characters, input errors) and `ConverterHardeningTest`
  (Requirements 1.8, 1.10, 1.14, 2.8-2.12).
- `runtime` property tests: `ModelArbitraries` generates random models (nested complex types up
  to depth 3, namespaces from {urn:a, urn:b, unqualified}, occurs 0..1 / 1..1 / 0..2 / 0..\*, all
  built-ins, enums) and canonical values for them. `XmlRenderer` (test-only) renders values with
  random prefixes, default namespaces, whitespace and CDATA for Requirement 3.2.
- `core` tests: bank.wsdl round trips, reusing the arbitraries via the runtime test-jar.
- Tries: `jqwik.tries.default` comes from the Maven property `jqwik.tries` (default 1000). The Kiro
  hook runs `-Dgroups=fast -Djqwik.tries=100` (Requirement 3.5). All converter tests are tagged
  `fast`.
- Dependency budget: maven-enforcer `bannedDependencies` on compile and runtime scope in
  `runtime` (Requirement 4.1).
- The generated-project build test is slow and is never run by hooks.
