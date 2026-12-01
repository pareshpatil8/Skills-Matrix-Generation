package com.smg.ai;

import com.smg.ai.QwenStub.Reply;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/** Shared helpers for the fallback tests. */
final class FallbackFixtures {
  /** A 200 chat completion whose message content is {@code content}. */
  static Reply chat(String content) {
    String json = QwenStub.JSON.writeValueAsString(Map.of("id", "c1", "choices",
        List.of(Map.of("message", Map.of("role", "assistant", "content", content), "finish_reason", "stop")),
        "usage", Map.of("prompt_tokens", 5, "completion_tokens", 3)));
    return QwenStub.body(200, json);
  }

  static Reply verdict(String v) {
    return chat("{\"verdict\":\"" + v + "\"}");
  }

  /** Binds smg.ai.fallback.* with a localhost base url and model preset; "key=value" overrides, "key=NULL" removes. */
  static FallbackProperties props(String baseUrl, String... overrides) {
    Map<String, String> m = new HashMap<>(Map.of("base-url", baseUrl, "model", "tiny-cpu-model",
        "concurrency-wait", "0s"));
    for (String o : overrides) {
      String[] kv = o.split("=", 2);
      if (kv[1].equals("NULL")) {
        m.remove(kv[0]);
      } else {
        m.put(kv[0], kv[1]);
      }
    }
    Map<String, String> full = new HashMap<>();
    m.forEach((k, v) -> full.put("smg.ai.fallback." + k, v));
    return new Binder(new MapConfigurationPropertySource(full)).bind("smg.ai.fallback", FallbackProperties.class).get();
  }

  private FallbackFixtures() {
  }
}
