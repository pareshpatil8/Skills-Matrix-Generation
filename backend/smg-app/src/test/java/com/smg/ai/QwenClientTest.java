package com.smg.ai;

import static com.smg.ai.QwenStub.body;
import static com.smg.ai.QwenStub.fixture;
import static com.smg.ai.QwenStub.ok;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.smg.ai.QwenException.Kind;
import com.smg.ai.QwenService.ChatResult;
import com.smg.ai.QwenService.Message;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

/** Transport and contract checks against a JDK HttpServer serving contracts/qwen (D-06, threat rows 11, 23, 24). */
class QwenClientTest {
  static final String KEY = "sk-SECRET-KEY";
  static final List<Message> PROMPT = List.of(new Message("system", "Return only JSON."),
      new Message("user", "Rate the skill 'testing'."));
  QwenStub stub;

  @AfterEach
  void stop() {
    if (stub != null) {
      stub.close();
    }
  }

  static QwenClient plain(QwenStub s, String key, String... more) {
    String[] all = new String[more.length + 2];
    all[0] = "base-url=" + s.url();
    all[1] = "allow-plaintext-http=true";
    System.arraycopy(more, 0, all, 2, more.length);
    return new QwenClient(QwenPropertiesTest.bind(all), key);
  }

  static Kind kindOf(Runnable r) {
    try {
      r.run();
    } catch (QwenException e) {
      return e.kind();
    }
    throw new AssertionError("no QwenException");
  }

  @Test
  void chatSendsTheContractRequestAndParsesTheResponse() throws Exception {
    stub = QwenStub.http(ok());
    ChatResult r = plain(stub, KEY, "max-output-tokens=256").chat(PROMPT, "rid-1");
    assertThat(r).isEqualTo(new ChatResult("{\"level\": 4, \"rationale\": \"Consistent merged work with solid coverage.\"}",
        "chatcmpl-00000000000000000000000000000000", 61, 30));
    assertThat(stub.paths).containsExactly("POST /v1/chat/completions");
    assertThat(stub.headers.get(0).getFirst("Authorization")).isEqualTo("Bearer " + KEY);
    assertThat(stub.headers.get(0).getFirst("X-Request-Id")).isEqualTo("rid-1");
    assertThat(stub.headers.get(0).getFirst("Content-Type")).isEqualTo("application/json");
    assertThat(stub.headers.get(0).getFirst("Accept")).isEqualTo("application/json");
    JsonNode sent = QwenStub.JSON.readTree(stub.bodies.get(0));
    JsonNode contract = QwenStub.JSON.readTree(fixture("chat-request.json").body());
    Set<String> contractFields = contract.propertyNames().stream().filter(n -> !n.startsWith("_")).collect(Collectors.toSet());
    assertThat(sent.propertyNames()).containsExactlyInAnyOrderElementsOf(contractFields);
    assertThat(sent.get("model").asString()).isEqualTo("qwen-placeholder-model");
    assertThat(sent.get("max_tokens").asInt()).isEqualTo(256);
    assertThat(sent.get("temperature").asInt()).isZero();
    assertThat(sent.get("stream").asBoolean()).isFalse();
    assertThat(sent.get("response_format")).isEqualTo(contract.get("response_format"));
    assertThat(sent.get("messages").get(1).get("content").asString()).isEqualTo("Rate the skill 'testing'.");
    assertThat(sent.get("messages").get(1).get("role").asString()).isEqualTo("user");
  }

  @Test
  void noKeyMeansNoAuthorizationHeader() throws Exception {
    stub = QwenStub.http(ok());
    plain(stub, " ").chat(PROMPT, "r");
    assertThat(stub.headers.get(0).containsKey("Authorization")).isFalse();
  }

  @ParameterizedTest
  @CsvSource({"error-400.response.json, CONTEXT_LENGTH", "error-401.response.json, REJECTED",
      "error-429.response.json, HTTP_RETRYABLE", "error-500.response.json, HTTP_RETRYABLE",
      "error-503.response.json, HTTP_RETRYABLE", "chat-response.truncated.json, TRUNCATED"})
  void contractErrorsMapToKinds(String file, Kind expected) throws Exception {
    stub = QwenStub.http(fixture(file));
    assertThat(kindOf(() -> plain(stub, KEY).chat(PROMPT, "r"))).isEqualTo(expected);
  }

  @Test
  void aBadRequestIsOnlyAContextErrorWhenItNamesTheContext() throws Exception {
    stub = QwenStub.http(body(400, "{\"error\":{\"message\":\"invalid temperature\"}}"),
        body(400, "{\"error\":{\"code\":\"context_length_exceeded\"}}"), body(400, "{\"error\":\"Context\"}"));
    QwenClient c = plain(stub, KEY);
    assertThat(kindOf(() -> c.chat(PROMPT, "r"))).isEqualTo(Kind.REJECTED);
    assertThat(kindOf(() -> c.chat(PROMPT, "r"))).isEqualTo(Kind.CONTEXT_LENGTH);
    assertThat(kindOf(() -> c.chat(PROMPT, "r"))).isEqualTo(Kind.CONTEXT_LENGTH);
    assertThat(Kind.CONTEXT_LENGTH.retryable()).isFalse();
    assertThat(Kind.CONTEXT_LENGTH.attemptStatus()).isEqualTo("REJECTED");
  }

  @ParameterizedTest
  @CsvSource({"499, REJECTED", "404, REJECTED", "201, REJECTED", "502, HTTP_RETRYABLE", "302, REDIRECT",
      "408, HTTP_RETRYABLE", "407, REJECTED", "409, REJECTED"})
  void otherStatusesMapToKinds(int status, Kind expected) throws Exception {
    stub = QwenStub.http(body(status, "{}"));
    assertThat(kindOf(() -> plain(stub, KEY).chat(PROMPT, "r"))).isEqualTo(expected);
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {
      "not json",
      "''",
      "{\"choices\":[{\"message\":{\"content\":\"{}\"},\"finish_reason\":\"tool_calls\"}]}",
      "{\"choices\":[{\"message\":{},\"finish_reason\":\"stop\"}]}",
      "{\"choices\":{\"finish_reason\":{}}}"})
  void malformedResponsesAreInvalid(String responseBody) throws Exception {
    stub = QwenStub.http(body(200, responseBody));
    assertThat(kindOf(() -> plain(stub, KEY).chat(PROMPT, "r"))).isEqualTo(Kind.INVALID_RESPONSE);
  }

  @Test
  void tokenCountsAreNullUnlessNonNegativeIntegers() throws Exception {
    stub = QwenStub.http(body(200, "{\"choices\":[{\"message\":{\"content\":\"{}\"},\"finish_reason\":\"stop\"}],"
        + "\"usage\":{\"prompt_tokens\":0,\"completion_tokens\":-1}}"), body(200,
        "{\"choices\":[{\"message\":{\"content\":\"{}\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":\"5\"}}"));
    QwenClient c = plain(stub, KEY);
    assertThat(c.chat(PROMPT, "r")).isEqualTo(new ChatResult("{}", null, 0, null));
    assertThat(c.chat(PROMPT, "r")).isEqualTo(new ChatResult("{}", null, null, null));
  }

  @Test
  void timeoutIsRetryableAndUncertain() throws Exception {
    stub = QwenStub.http(ok().delayed(2_000));
    assertThat(kindOf(() -> plain(stub, KEY, "request-timeout=200ms").chat(PROMPT, "r"))).isEqualTo(Kind.TIMEOUT);
  }

  @Test
  void connectionFailureIsRetryable() throws Exception {
    stub = QwenStub.http(ok());
    QwenClient c = plain(stub, KEY);
    stub.close();
    assertThat(kindOf(() -> c.chat(PROMPT, "r"))).isEqualTo(Kind.IO_ERROR);
  }

  @Test
  void interruptedCallStopsAndKeepsTheFlag() throws Exception {
    stub = QwenStub.http(ok().delayed(2_000));
    QwenClient c = plain(stub, KEY);
    Thread.currentThread().interrupt();
    assertThat(kindOf(() -> c.chat(PROMPT, "r"))).isEqualTo(Kind.INTERRUPTED);
    assertThat(Thread.interrupted()).isTrue();
  }

  @Test
  void redirectIsAnErrorAndNeverFollowed() throws Exception {
    try (QwenStub target = QwenStub.http(ok())) {
      stub = QwenStub.http(QwenStub.redirect(target.url() + "/v1/chat/completions"));
      assertThat(kindOf(() -> plain(stub, KEY).chat(PROMPT, "r"))).isEqualTo(Kind.REDIRECT);
      assertThat(target.requests).hasValue(0);
    }
  }

  @Test
  void modelsListsServedIds() throws Exception {
    stub = QwenStub.http(fixture("models-list.response.json"), body(200, "{\"data\":[{\"id\":\"a\"},{\"x\":1}]}"),
        body(200, "{}"));
    QwenClient c = plain(stub, KEY);
    assertThat(c.models("r")).containsExactly("qwen-placeholder-model");
    assertThat(c.models("r")).containsExactly("a");
    assertThat(c.models("r")).isEmpty();
    assertThat(stub.paths).allMatch("GET /v1/models"::equals);
    assertThat(stub.headers.get(0).getFirst("Authorization")).isEqualTo("Bearer " + KEY);
  }

  // ---- HTTPS (D-06): internal-CA truststore, hostname verification, mTLS ----

  static QwenClient tls(QwenStub s, boolean truststore, boolean keystore) throws Exception {
    List<String> o = new java.util.ArrayList<>(List.of("base-url=" + s.url()));
    if (truststore) {
      o.add("truststore.path=" + Tls.file("trust.p12"));
      o.add("truststore.password=" + Tls.PASS);
    }
    if (keystore) {
      o.add("keystore.path=" + Tls.file("client.p12"));
      o.add("keystore.password=" + Tls.PASS);
    }
    return new QwenClient(QwenPropertiesTest.bind(o.toArray(String[]::new)), KEY);
  }

  @Test
  void httpsWithInternalCaTruststore() throws Exception {
    stub = QwenStub.https(Tls.server("server"), false, ok());
    assertThat(tls(stub, true, false).chat(PROMPT, "r").providerId()).startsWith("chatcmpl-");
  }

  @Test
  void untrustedCertificateIsRefused() throws Exception {
    stub = QwenStub.https(Tls.server("server"), false, ok());
    QwenClient c = tls(stub, false, false); // JDK default trust does not know the self-signed server
    assertThat(kindOf(() -> c.chat(PROMPT, "r"))).isEqualTo(Kind.TLS);
    assertThat(stub.requests).hasValue(0);
  }

  @Test
  void hostnameMismatchIsRefused() throws Exception {
    stub = QwenStub.https(Tls.server("wrong"), false, ok());
    QwenClient c = tls(stub, true, false);
    assertThat(kindOf(() -> c.chat(PROMPT, "r"))).isEqualTo(Kind.TLS);
    assertThat(stub.requests).hasValue(0);
  }

  @Test
  void mutualTlsPresentsTheClientCertificate() throws Exception {
    stub = QwenStub.https(Tls.server("server"), true, ok());
    assertThat(tls(stub, true, true).chat(PROMPT, "r").promptTokens()).isEqualTo(61);
    QwenClient noCert = tls(stub, true, false);
    assertThat(kindOf(() -> noCert.chat(PROMPT, "r"))).isIn(Kind.TLS, Kind.IO_ERROR);
    assertThat(stub.requests).hasValue(1);
  }

  @Test
  void unreadableStoresFailStartup() throws Exception {
    assertThatThrownBy(() -> new QwenClient(QwenPropertiesTest.bind("truststore.path=" + Tls.file("missing.p12"),
        "truststore.password=x"), KEY)).isInstanceOf(IllegalStateException.class).hasMessageContaining("cannot load");
    assertThatThrownBy(() -> new QwenClient(QwenPropertiesTest.bind("keystore.path=" + Tls.file("client.p12"),
        "keystore.password=wrong"), KEY)).isInstanceOf(IllegalStateException.class).hasMessageContaining("cannot load");
  }
}
