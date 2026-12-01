package dev.wsdlforge.generators;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import dev.wsdlforge.core.WsdlParser;
import dev.wsdlforge.mockbank.BankLedger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Generators spec, Requirement 7.2: generate from bank.wsdl, build the
 * generated proxy with Maven,
 * run it against mock-bank, and call it over HTTP. Slow (it runs Maven), so
 * failsafe runs it in
 * the verify phase only. The Kiro hook runs "test" and never reaches it. Skip
 * with -DskipITs.
 */
class GeneratedProjectIT {
    private static final Path WORK = Path.of("target", "it", "bank").toAbsolutePath();
    /**
     * Exact node factory: the default one strips trailing zeros (2500.00 ->
     * 2.5E+3).
     */
    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .nodeFactory(com.fasterxml.jackson.databind.node.JsonNodeFactory.withExactBigDecimals(true))
            .build();
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @SpringBootApplication(scanBasePackages = "dev.wsdlforge.mockbank")
    static class MockBankApp {
    }

    private static ConfigurableApplicationContext mockBank;
    private static Process proxy;
    private static String proxyUrl;

    @BeforeAll
    static void generateBuildAndStart() throws Exception {
        deleteRecursively(WORK);
        GeneratedFiles files = new Generator()
                .generate(new WsdlParser().parse(OpenApiGeneratorTest.resource("bank.wsdl")));
        for (Map.Entry<String, byte[]> e : files.files().entrySet()) {
            Path p = WORK.resolve(e.getKey());
            Files.createDirectories(p.getParent());
            Files.write(p, e.getValue());
        }

        mockBank = new SpringApplicationBuilder(MockBankApp.class).properties("server.port=0").run();
        int bankPort = ((WebServerApplicationContext) mockBank).getWebServer().getPort();

        Path proxyDir = WORK.resolve("proxy");
        // "package" runs the generated proxy's own generated tests (contract tests +
        // jqwik properties).
        run(proxyDir, WORK.resolve("proxy-build.log"), Duration.ofMinutes(10),
                maven("-B", "package", "-Djqwik.tries=200"));

        Path jar = proxyDir.resolve("target").resolve(ProxyGenerator.artifactId(
                new WsdlParser().parse(OpenApiGeneratorTest.resource("bank.wsdl")).model()) + "-1.0.0.jar");
        assertThat(jar).exists();

        int port = freePort();
        proxyUrl = "http://127.0.0.1:" + port;
        ProcessBuilder pb = new ProcessBuilder(javaBin(), "-Xmx256m", "-jar", jar.toString())
                .redirectErrorStream(true)
                .redirectOutput(WORK.resolve("proxy-run.log").toFile());
        pb.environment().put("PORT", String.valueOf(port));
        pb.environment().put("SOAP_ENDPOINT", "http://127.0.0.1:" + bankPort + "/mock-bank/ws");
        proxy = pb.start();
        awaitHealthy(proxy, proxyUrl, WORK.resolve("proxy-run.log"), Duration.ofSeconds(90));

        // Generated MCP server, launched the way Kiro does: java -jar over stdio,
        // PROXY_URL set.
        Path mcpDir = WORK.resolve("mcp-server");
        run(mcpDir, WORK.resolve("mcp-build.log"), Duration.ofMinutes(10), maven("-B", "package"));
        Path mcpJar = mcpDir.resolve("target").resolve(McpServerGenerator.artifactId(
                new WsdlParser().parse(OpenApiGeneratorTest.resource("bank.wsdl")).model()) + "-1.0.0.jar");
        assertThat(mcpJar).exists();
        ProcessBuilder mpb = new ProcessBuilder(javaBin(), "-Xmx128m", "-jar", mcpJar.toString())
                .redirectError(WORK.resolve("mcp-stderr.log").toFile());
        mpb.environment().put("PROXY_URL", proxyUrl);
        mcp = mpb.start();
        mcpIn = new java.io.BufferedWriter(
                new java.io.OutputStreamWriter(mcp.getOutputStream(), StandardCharsets.UTF_8));
        mcpOut = new java.io.BufferedReader(
                new java.io.InputStreamReader(mcp.getInputStream(), StandardCharsets.UTF_8));
        JsonNode init = rpc("initialize",
                "{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"GeneratedProjectIT\",\"version\":\"1\"}}");
        assertThat(init.get("result").get("serverInfo").get("name").asText()).isEqualTo("LegacyBankService");
        send("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
    }

    private static Process mcp;
    private static java.io.BufferedWriter mcpIn;
    private static java.io.BufferedReader mcpOut;
    private static int rpcId = 1;

    @AfterAll
    static void stop() throws InterruptedException {
        if (mcp != null) {
            mcp.destroy();
            if (!mcp.waitFor(10, TimeUnit.SECONDS))
                mcp.destroyForcibly();
        }
        if (proxy != null) {
            proxy.destroy();
            if (!proxy.waitFor(15, TimeUnit.SECONDS))
                proxy.destroyForcibly();
        }
        if (mockBank != null)
            mockBank.close();
    }

    @BeforeEach
    void resetLedger() {
        mockBank.getBean(BankLedger.class).reset();
    }

    // ------------------------------------------------------------------ generated
    // tests (Requirement 3.6)

    /**
     * The generated tests ran inside the generated proxy's own build, with no real
     * SOAP backend.
     */
    @Test
    void generatedContractTestsAndPropertiesRanAndPassed() throws Exception {
        Path reports = WORK.resolve("proxy/target/surefire-reports");
        Map<String, Integer> minTests = Map.of(
                "GetBalanceContractTest", 5, "GetStatementContractTest", 5, "TransferContractTest", 6,
                "RoundTripProperties", 4);
        for (Map.Entry<String, Integer> e : minTests.entrySet()) {
            Path xml = reports.resolve("TEST-generated.legacybankservice." + e.getKey() + ".xml");
            assertThat(xml).as("surefire report for %s", e.getKey()).exists();
            String head = Files.readString(xml, StandardCharsets.UTF_8);
            head = head.substring(0, head.indexOf('>', head.indexOf("<testsuite")));
            assertThat(attr(head, "tests")).as("%s tests", e.getKey()).isGreaterThanOrEqualTo(e.getValue());
            assertThat(attr(head, "failures") + attr(head, "errors")).as("%s failures+errors", e.getKey()).isZero();
            assertThat(attr(head, "skipped")).as("%s skipped", e.getKey()).isZero();
        }
    }

    static int attr(String tag, String name) {
        var m = java.util.regex.Pattern.compile("\\b" + name + "=\"(\\d+)\"").matcher(tag);
        if (!m.find())
            throw new AssertionError("no " + name + " in " + tag);
        return Integer.parseInt(m.group(1));
    }

    // ------------------------------------------------------------------ calls

    @Test
    void getBalanceReturnsJsonFromTheSoapBackend() throws Exception {
        HttpResponse<String> r = post("/GetBalance", "{\"accountId\":\"ACC-1001\"}");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(r.headers().firstValue("Content-Type"))
                .hasValueSatisfying(v -> assertThat(v).startsWith("application/json"));
        // The wire text itself: scale kept, plain notation.
        assertThat(r.body()).contains("\"balance\":2500.00");
        JsonNode body = JSON.readTree(r.body());
        assertThat(body.get("accountId").asText()).isEqualTo("ACC-1001");
        assertThat(body.get("balance").decimalValue()).isEqualTo(new BigDecimal("2500.00"));
        assertThat(body.get("overdraftAllowed").asBoolean()).isFalse();
        assertThat(body.get("asOf").asText()).isNotBlank();
    }

    /**
     * Generators Requirement 6: every digit reaches the backend and comes back, no
     * exponent.
     */
    @Test
    void transferKeepsEveryDigitEndToEnd() throws Exception {
        HttpResponse<String> r = post("/Transfer",
                "{\"fromAccountId\":\"ACC-1002\",\"toAccountId\":\"ACC-2001\",\"amount\":1234567890.123456789,\"memo\":\"Necromancy\"}");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"newBalance\":-1234567740.123456789").doesNotContain("E+").doesNotContain("E-");
        assertThat(mockBank.getBean(BankLedger.class).account("ACC-2001").balance())
                .isEqualTo(new BigDecimal("1234567890.123456789"));

        HttpResponse<String> statement = post("/GetStatement", "{\"accountId\":\"ACC-2001\",\"maxLines\":5}");
        JsonNode lines = JSON.readTree(statement.body()).get("line");
        assertThat(lines).hasSize(1);
        assertThat(lines.get(0).get("type").asText()).isEqualTo("CREDIT");
        assertThat(lines.get(0).get("description").asText()).isEqualTo("Necromancy");
        assertThat(lines.get(0).get("amount").decimalValue().toPlainString()).isEqualTo("1234567890.123456789");
    }

    @Test
    void emptyStatementIsAnEmptyArray() throws Exception {
        HttpResponse<String> r = post("/GetStatement", "{\"accountId\":\"ACC-2001\"}");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(r.body()).get("line").isArray()).isTrue();
        assertThat(JSON.readTree(r.body()).get("line")).isEmpty();
    }

    // ------------------------------------------------------------------ errors
    // (Requirement 2.6)

    @Test
    void unknownFieldIs400WithItsPath() throws Exception {
        HttpResponse<String> r = post("/GetBalance", "{\"acountId\":\"ACC-1001\"}");
        assertThat(r.statusCode()).isEqualTo(400);
        assertThat(r.headers().firstValue("Content-Type"))
                .hasValueSatisfying(v -> assertThat(v).startsWith("application/problem+json"));
        assertThat(JSON.readTree(r.body()).get("path").asText()).isEqualTo("$.acountId");
    }

    @Test
    void soapClientFaultIs400WithFaultFields() throws Exception {
        HttpResponse<String> r = post("/Transfer",
                "{\"fromAccountId\":\"ACC-2001\",\"toAccountId\":\"ACC-1001\",\"amount\":5}");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
        JsonNode p = JSON.readTree(r.body());
        assertThat(p.get("faultcode").asText()).isEqualTo("soap:Client");
        assertThat(p.get("faultstring").asText()).contains("Insufficient funds");
    }

    @Test
    void invalidJsonIs400() throws Exception {
        HttpResponse<String> r = post("/GetBalance", "{\"accountId\":");
        assertThat(r.statusCode()).isEqualTo(400);
        assertThat(JSON.readTree(r.body()).get("path").asText()).isEqualTo("$");
    }

    // ------------------------------------------------------------------ generated
    // MCP server (Requirement 4)

    @Test
    void mcpListsOneToolPerOperationWithObjectSchemas() throws Exception {
        JsonNode tools = rpc("tools/list", "{}").get("result").get("tools");
        List<String> names = new ArrayList<>();
        tools.forEach(t -> {
            names.add(t.get("name").asText());
            assertThat(t.get("inputSchema").get("type").asText()).isEqualTo("object");
        });
        assertThat(names).containsExactlyInAnyOrder("GetBalance", "Transfer", "GetStatement");
    }

    @Test
    void mcpGetBalanceReturnsTheBackendsData() throws Exception {
        JsonNode r = callTool("GetBalance", "{\"accountId\":\"ACC-1001\"}");
        assertThat(r.get("isError").asBoolean()).as(r.toString()).isFalse();
        assertThat(text(r)).contains("\"balance\":2500.00").contains("\"currency\":\"USD\"");
    }

    /**
     * Generators Requirements 6.2 and 6.4: an agent's decimal, sent as the schema
     * asks (a string, so no
     * JavaScript client can round it), reaches the SOAP ledger digit for digit.
     */
    @Test
    void mcpTransferKeepsEveryDigit() throws Exception {
        JsonNode r = callTool("Transfer",
                "{\"fromAccountId\":\"ACC-1002\",\"toAccountId\":\"ACC-2001\",\"amount\":\"1234567890.123456789\"}");
        assertThat(r.get("isError").asBoolean()).as(r.toString()).isFalse();
        assertThat(text(r)).contains("\"newBalance\":-1234567740.123456789");
        assertThat(mockBank.getBean(BankLedger.class).account("ACC-2001").balance())
                .isEqualTo(new BigDecimal("1234567890.123456789"));
    }

    @Test
    void mcpSoapFaultIsAnErrorResultTheAgentCanRead() throws Exception {
        JsonNode r = callTool("Transfer",
                "{\"fromAccountId\":\"ACC-2001\",\"toAccountId\":\"ACC-1001\",\"amount\":\"5\"}");
        assertThat(r.get("isError").asBoolean()).isTrue();
        assertThat(text(r)).contains("HTTP 400").contains("Insufficient funds");
    }

    /**
     * The schema is the contract: a JSON number for a decimal (which a JavaScript
     * client may already
     * have rounded) and a malformed decimal string are both refused before anything
     * reaches SOAP.
     */
    @Test
    void mcpRejectsArgumentsThatBreakTheSchemaBeforeCallingSoap() throws Exception {
        for (String amount : List.of("12.50", "\"12,50\"")) {
            JsonNode r = callTool("Transfer",
                    "{\"fromAccountId\":\"ACC-1001\",\"toAccountId\":\"ACC-2001\",\"amount\":" + amount + "}");
            assertThat(r.get("isError").asBoolean()).as(amount).isTrue();
        }
        assertThat(mockBank.getBean(BankLedger.class).account("ACC-2001").balance()).isEqualByComparingTo("0");
    }

    private static JsonNode callTool(String name, String argumentsJson) throws Exception {
        JsonNode response = rpc("tools/call", "{\"name\":\"" + name + "\",\"arguments\":" + argumentsJson + "}");
        assertThat(response.has("result")).as(response.toString()).isTrue();
        return response.get("result");
    }

    private static String text(JsonNode toolResult) {
        return toolResult.get("content").get(0).get("text").asText();
    }

    private static synchronized JsonNode rpc(String method, String paramsJson) throws Exception {
        int id = rpcId++;
        send("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"" + method + "\",\"params\":" + paramsJson + "}");
        while (true) {
            String line = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try {
                    return mcpOut.readLine();
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }).get(30, TimeUnit.SECONDS);
            if (line == null) {
                throw new AssertionError(
                        "generated MCP server closed stdout:\n" + tail(WORK.resolve("mcp-stderr.log")));
            }
            JsonNode node = JSON.readTree(line); // every stdout line must be JSON-RPC (Requirement 4.5)
            if (node.has("id") && node.get("id").asInt() == id)
                return node;
        }
    }

    private static void send(String json) throws IOException {
        mcpIn.write(json);
        mcpIn.write("\n");
        mcpIn.flush();
    }

    // ------------------------------------------------------------------ helpers

    private static HttpResponse<String> post(String path, String json) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(proxyUrl + path))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();
        return HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    static void awaitHealthy(Process proxy, String proxyUrl, Path log, Duration max) throws Exception {
        Instant deadline = Instant.now().plus(max);
        while (Instant.now().isBefore(deadline)) {
            if (!proxy.isAlive()) {
                throw new AssertionError("generated proxy exited with " + proxy.exitValue() + ":\n" + tail(log));
            }
            try {
                HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create(proxyUrl + "/health"))
                        .timeout(Duration.ofSeconds(2)).build(), HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() == 200)
                    return;
            } catch (IOException notYet) {
                // still starting
            }
            Thread.sleep(500);
        }
        throw new AssertionError("generated proxy not healthy after " + max + ":\n" + tail(log));
    }

    static void run(Path dir, Path log, Duration timeout, List<String> command) throws Exception {
        Process p = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true)
                .redirectOutput(log.toFile()).start();
        if (!p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
            p.destroyForcibly();
            throw new AssertionError(command + " timed out:\n" + tail(log));
        }
        assertThat(p.exitValue()).as("%s failed:%n%s", command, tail(log)).isZero();
    }

    static List<String> maven(String... args) {
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        List<String> cmd = new ArrayList<>(windows ? List.of("cmd", "/c", "mvn") : List.of("mvn"));
        cmd.addAll(List.of(args));
        return cmd;
    }

    static String javaBin() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    static String tail(Path log) {
        try {
            List<String> lines = Files.readAllLines(log, StandardCharsets.UTF_8);
            return String.join("\n", lines.subList(Math.max(0, lines.size() - 60), lines.size()));
        } catch (IOException e) {
            return "(no log: " + e.getMessage() + ")";
        }
    }

    static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir))
            return;
        try (var walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList())
                Files.delete(p);
        }
    }
}
