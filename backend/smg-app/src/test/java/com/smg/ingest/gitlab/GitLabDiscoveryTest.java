package com.smg.ingest.gitlab;

import static com.smg.ingest.gitlab.GitLabClientTest.fails;
import static com.smg.ingest.gitlab.GitLabStub.array;
import static com.smg.ingest.gitlab.GitLabStub.first;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.smg.ingest.gitlab.GitLabException.Kind;
import com.smg.ingest.gitlab.GitLabStub.Reply;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.node.ObjectNode;

class GitLabDiscoveryTest {
  final GitLabStub stub = GitLabClientTest.stub();
  final IngestDb db = new IngestDb(stub.base());
  final GitLabEndpoints endpoints = db.endpoints(d -> { });
  final GitLabDiscovery discovery = new GitLabDiscovery(endpoints, db.ds, new DataSourceTransactionManager(db.ds));

  @AfterEach
  void stop() {
    stub.close();
    db.close();
  }

  static ObjectNode project(long id, String path) {
    return first("projects-list.json").put("id", id).put("path_with_namespace", path);
  }

  void scope(String include, String exclude) {
    db.jdbc.sql("UPDATE source_endpoint SET project_include = ?, project_exclude = ?").params(include, exclude).update();
  }

  String status(long gitlabId) {
    return db.jdbc.sql("SELECT status || ':' || path_with_namespace FROM gitlab_project WHERE gitlab_project_id = ?")
        .param(gitlabId).query(String.class).single();
  }

  @Test
  void keysetDiscoveryAppliesIncludeAndExclude() {
    scope(" Diaspora/ ,\nother/keep", "diaspora/secret");
    String next = stub.api() + "/projects?pagination=keyset&id_after=5";
    stub.on("/projects",
        new Reply(200, Map.of("Link", "<" + next + ">; rel=\"next\""),
            array(first("projects-list.json"), project(5, "diaspora/secret/vault"))),
        new Reply(200, Map.of(), array(project(6, "other/keep"), project(7, "other/keeper"), project(8, "x/y"))));
    List<Long> active = discovery.discover(db.endpointId);
    assertThat(stub.calls("/projects").get(0)).isEqualTo("/api/v4" + GitLabDiscovery.PROJECTS);
    assertThat(status(4)).isEqualTo("ACTIVE:diaspora/diaspora-client");
    assertThat(status(5)).isEqualTo("EXCLUDED:diaspora/secret/vault");
    assertThat(status(6)).isEqualTo("ACTIVE:other/keep");
    assertThat(status(7)).isEqualTo("EXCLUDED:other/keeper");
    assertThat(status(8)).isEqualTo("EXCLUDED:x/y");
    assertThat(active).hasSize(2);
  }

  @Test
  void renamesKeepTheRowAndVanishedProjectsAreMissing() {
    scope(" , ", null); // only blank rules: everything visible is in scope
    stub.on("/projects", new Reply(200, Map.of(), array(project(4, "a/one"), project(9, "a/two"))),
        new Reply(200, Map.of(), array(project(4, "b/One-Renamed"))));
    List<Long> before = discovery.discover(db.endpointId);
    List<Long> after = discovery.discover(db.endpointId);
    assertThat(after).containsExactly(before.get(0));
    assertThat(status(4)).isEqualTo("ACTIVE:b/One-Renamed");
    assertThat(status(9)).isEqualTo("MISSING:a/two");
  }

  @Test
  void refreshDiscoversEveryGitLabEndpointAndAFailingOneKeepsItsRows() {
    db.jdbc.sql("INSERT INTO source_endpoint (kind, name, base_url) VALUES ('SONARQUBE', 'sq', 'https://sq')").update();
    stub.on("/projects", new Reply(200, Map.of(), array(project(4, "a/one"))), new Reply(500, Map.of(), array()));
    assertThat(discovery.refresh(null)).isOne(); // the Sonar endpoint is not a GitLab one
    assertThat(discovery.refresh(db.endpointId)).isZero(); // GitLab answered 500
    assertThat(status(4)).isEqualTo("ACTIVE:a/one");
    assertThat(discovery.refresh(999L)).isZero();
    GitLabEndpoints broken = new GitLabEndpoints(db.ds, id -> {
      throw new IllegalStateException("Secret could not be processed");
    }, url -> url, Duration.ofSeconds(5), d -> { });
    assertThat(new GitLabDiscovery(broken, db.ds, new DataSourceTransactionManager(db.ds)).refresh(null)).isZero();
    assertThat(status(4)).isEqualTo("ACTIVE:a/one");
  }

  @Test
  void invalidProjectRollsBackTheWholeDiscovery() {
    stub.on("/projects", new Reply(200, Map.of(), array(project(4, "a/one"))),
        new Reply(200, Map.of(), array(project(4, "a/renamed"), GitLabStub.json("{}"))));
    discovery.discover(db.endpointId);
    fails(() -> discovery.discover(db.endpointId), Kind.BAD_RESPONSE, 200);
    assertThat(status(4)).isEqualTo("ACTIVE:a/one");
  }

  @Test
  void endpointsThatCannotBeUsedAreNotConfigured() {
    fails(() -> endpoints.open(999), Kind.NOT_CONFIGURED, 0);
    db.jdbc.sql("UPDATE source_endpoint SET enabled = 0").update();
    fails(() -> endpoints.open(db.endpointId), Kind.NOT_CONFIGURED, 0);
    db.jdbc.sql("UPDATE source_endpoint SET enabled = 1, credential_alias_id = NULL").update();
    fails(() -> endpoints.open(db.endpointId), Kind.NOT_CONFIGURED, 0);
    db.jdbc.sql("UPDATE source_endpoint SET kind = 'SONARQUBE', credential_alias_id = ?").param(db.aliasId).update();
    fails(() -> endpoints.open(db.endpointId), Kind.NOT_CONFIGURED, 0);
    db.jdbc.sql("UPDATE source_endpoint SET kind = 'GITLAB'").update();
    GitLabEndpoints strict = new GitLabEndpoints(db.ds, id -> GitLabStub.TOKEN, url -> {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "no");
    }, Duration.ofSeconds(5), d -> { });
    fails(() -> strict.open(db.endpointId), Kind.NOT_CONFIGURED, 0);
    assertThat(endpoints.open(db.endpointId).id()).isEqualTo(db.endpointId);
  }

  @Test
  void scopeRules() {
    GitLabEndpoints.Endpoint all = new GitLabEndpoints.Endpoint(1, List.of(), List.of(), null);
    assertThat(all.inScope("Any/Thing")).isTrue();
    GitLabEndpoints.Endpoint some = new GitLabEndpoints.Endpoint(1, List.of("g/a", "solo"), List.of("g/a/x"), null);
    assertThat(some.inScope("G/A")).isTrue();
    assertThat(some.inScope("g/a/b/c")).isTrue();
    assertThat(some.inScope("solo")).isTrue();
    assertThat(some.inScope("g/ab")).isFalse();
    assertThat(some.inScope("g/a/x")).isFalse();
    assertThat(some.inScope("g/a/x/y")).isFalse();
    assertThat(some.inScope("other")).isFalse();
  }

  @Test
  void versionGateFailsBelowTheMinimumAndOnlyWarnsAbove() {
    GitLabClient client = endpoints.open(db.endpointId).client();
    endpoints.checkVersion(client);
    stub.ok("/version", "{\"version\":\"15.4.0\"}");
    assertThatThrownBy(() -> endpoints.checkVersion(client)).hasMessage("UNSUPPORTED_VERSION 200: GitLab is older than the supported major 16")
        .extracting(e -> ((GitLabException) e).kind).isEqualTo(Kind.UNSUPPORTED_VERSION);
    assertThat(new GitLabException(Kind.UNSUPPORTED_VERSION, 200).retryable()).isFalse();
    stub.ok("/version", "{\"version\":\"25.0.0\"}");
    endpoints.checkVersion(client);
    stub.ok("/version", "{\"version\":\"nightly\"}");
    fails(() -> endpoints.checkVersion(client), Kind.BAD_RESPONSE, 200);
    stub.ok("/version", "{}");
    fails(() -> endpoints.checkVersion(client), Kind.BAD_RESPONSE, 200);
    stub.ok("/version", "{\"version\":\"15.4.0\"}");
    new GitLabEndpoints(db.ds, id -> GitLabStub.TOKEN, url -> url, Duration.ofSeconds(5), d -> { }, 15, 19)
        .checkVersion(client);
    assertThatThrownBy(() -> new GitLabEndpoints(db.ds, id -> GitLabStub.TOKEN, url -> url, Duration.ofSeconds(5), d -> { }, 20, 19))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
