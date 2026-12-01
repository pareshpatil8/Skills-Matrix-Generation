package com.smg.identity;

import static com.smg.audit.AuditService.Category.CONFIG;
import static com.smg.audit.AuditService.Outcome.SUCCESS;
import static com.smg.identity.IdentityDb.JSON;
import static com.smg.identity.IdentityDb.array;
import static com.smg.identity.IdentityDb.commit;
import static com.smg.identity.IdentityDb.mr;
import static com.smg.identity.IdentityDb.user;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.node.ObjectNode;

/** PR-F002 / PR-F052 / AT-01: verified aliases credit, ambiguous ones never do until a manager decides. */
class IdentityResolutionTest {
  final IdentityDb db = new IdentityDb();
  final long p1 = db.project(db.gitlab, "g/one");
  final long p2 = db.project(db.gitlab, "g/two");
  final long p3 = db.project(db.gitlab, "g/three");

  @AfterEach
  void close() {
    db.close();
  }

  long attribute(long project, String type, ObjectNode payload) {
    long v = db.version(project, type, payload.toString());
    db.attribution.attribute(v);
    return v;
  }

  /** An MR approved by {@code approver}, so the user object (with its emails) is seen. */
  long seen(long project, ObjectNode approver) {
    ObjectNode p = mr(user(1, "owner", "Owner"), "opened", false);
    p.set("approvals", JSON.createObjectNode().set("approved_by", array(JSON.createObjectNode().set("user", approver))));
    return attribute(project, "MERGE_REQUEST", p);
  }

  List<Long> credited(String username) {
    return db.identities.credits(db.developerId(username)).stream().map(IdentityService.Credit::objectVersionId).toList();
  }

  ResponseStatusException fails(Runnable r) {
    return (ResponseStatusException) org.assertj.core.api.Assertions.catchThrowable(r::run);
  }

  @Test
  void oneDeveloperAcrossReposIsOneProfile() { // AT-01
    long a = attribute(p1, "MERGE_REQUEST", mr(user(5, "dee", "Dee"), "opened", false));
    long b = attribute(p2, "MERGE_REQUEST", mr(user(5, "dee", "Dee"), "opened", false));
    long seen = seen(p2, user(5, "dee", "Dee").put("public_email", "Dee@X.io"));
    long c = attribute(p3, "COMMIT", commit("Dee", "dee@x.io", "dee@x.io", "x"));
    db.jdbc.sql("INSERT INTO analysis_task (id, compatibility_fingerprint, task_type, state, max_attempts) VALUES (9, 'f', 'T', 'READY', 3)")
        .update();
    db.jdbc.sql("INSERT INTO collection_coverage (project_id, item, status, task_id, updated_at) "
        + "VALUES (?, 'MR_CHANGES', 'TRUNCATED', 9, CURRENT_TIMESTAMP)").param(p3).update();
    db.jdbc.sql("INSERT INTO collection_coverage (project_id, item, status, task_id, updated_at) "
        + "VALUES (?, 'MR_NOTES', 'COLLECTED', 9, CURRENT_TIMESTAMP)").param(p1).update();
    assertThat(db.count("SELECT COUNT(*) FROM developer WHERE gitlab_user_id = 5")).isEqualTo(1);
    assertThat(credited("dee")).containsExactly(a, b, seen, c);
    assertThat(db.aliases("EMAIL", "dee@x.io")).containsExactly("VERIFIED|GITLAB_PROFILE|dee|-");
    IdentityService.Coverage cov = db.identities.coverage(db.developerId("dee"));
    assertThat(cov.sourcesSeen()).containsExactly("g/one", "g/three", "g/two");
    assertThat(cov.coverageGaps()).containsExactly("g/three MR_CHANGES TRUNCATED");
    assertThat(cov.creditedContributions()).isEqualTo(4);
    assertThat(cov.pendingContributions()).isZero();
    assertThat(cov.identities()).extracting(IdentityService.Developer::username).containsExactly("dee");
    assertThat(cov.aliases()).extracting(IdentityService.Alias::verification).containsExactly("VERIFIED");
  }

  @Test
  void ambiguousEmailIsUnverifiedAndNeverCredited() {
    seen(p1, user(6, "al", "Al").put("public_email", "team@x.io"));
    assertThat(db.aliases("EMAIL", "team@x.io")).containsExactly("VERIFIED|GITLAB_PROFILE|al|-");
    seen(p1, user(7, "bo", "Bo").put("email", "team@x.io"));
    assertThat(db.aliases("EMAIL", "team@x.io")).containsExactly("UNVERIFIED|GITLAB_PROFILE|al|email on 2 GitLab profiles",
        "UNVERIFIED|GITLAB_PROFILE|bo|email on 2 GitLab profiles");
    long c = attribute(p1, "COMMIT", commit("Al", "team@x.io", "team@x.io", "x"));
    assertThat(credited("al")).doesNotContain(c);
    assertThat(credited("bo")).doesNotContain(c);
    assertThat(db.identities.summary()).isEqualTo(new IdentityService.Summary(1, 2));
    assertThat(db.identities.coverage(db.developerId("al")).pendingContributions()).isEqualTo(1);
    // seeing the same claim again changes nothing
    seen(p1, user(7, "bo", "Bo").put("email", "team@x.io"));
    assertThat(db.aliases("EMAIL", "team@x.io")).hasSize(2);
    // rejecting one claimant leaves GitLab's single remaining claim, which is then verified
    db.identities.reject(db.aliasId("EMAIL", "team@x.io", "bo"), "mgr");
    assertThat(db.aliases("EMAIL", "team@x.io")).containsExactly("VERIFIED|GITLAB_PROFILE|al|-",
        "REJECTED|GITLAB_PROFILE|bo|email on 2 GitLab profiles");
    assertThat(credited("al")).contains(c);
    verify(db.audit).record(CONFIG, "IDENTITY_ALIAS_REJECTED", SUCCESS, "mgr", "ALIAS",
        String.valueOf(db.aliasId("EMAIL", "team@x.io", "bo")), "EMAIL");
    // a reviewed (rejected) claim is never revived automatically
    seen(p1, user(7, "bo", "Bo").put("email", "team@x.io"));
    assertThat(db.aliases("EMAIL", "team@x.io")).containsExactly("VERIFIED|GITLAB_PROFILE|al|-",
        "REJECTED|GITLAB_PROFILE|bo|email on 2 GitLab profiles");
  }

  @Test
  void nameOnlyMatchIsASuggestionUntilVerified() {
    attribute(p1, "MERGE_REQUEST", mr(user(8, "cy", "Cy Young"), "opened", false));
    long c = attribute(p1, "COMMIT", commit("cy young", "cy@home.io", "cy@home.io", "x"));
    assertThat(db.aliases("EMAIL", "cy@home.io")).containsExactly("UNVERIFIED|NAME_MATCH|cy|name-only match (1 candidate(s))");
    assertThat(credited("cy")).doesNotContain(c);
    assertThat(db.identities.coverage(db.developerId("cy")).pendingContributions()).isEqualTo(1);
    long alias = db.aliasId("EMAIL", "cy@home.io", "cy");
    db.identities.verify(alias, null, "mgr");
    assertThat(credited("cy")).contains(c);
    assertThat(db.jdbc.sql("SELECT reviewed_by FROM developer_alias WHERE id = ?").param(alias).query(String.class)
        .single()).isEqualTo("mgr");
    assertThat(db.aliases("EMAIL", "cy@home.io")).containsExactly("VERIFIED|NAME_MATCH|cy|-");
    verify(db.audit).record(CONFIG, "IDENTITY_ALIAS_VERIFIED", SUCCESS, "mgr", "ALIAS", String.valueOf(alias),
        "EMAIL -> developer " + db.developerId("cy"));
    assertThat(fails(() -> db.identities.verify(alias, null, "mgr")).getStatusCode().value()).isEqualTo(409);
  }

  @Test
  void twoNameCandidatesAreBothOnlySuggestions() {
    attribute(p1, "MERGE_REQUEST", mr(user(8, "cy1", "Cy"), "opened", false));
    attribute(p1, "MERGE_REQUEST", mr(user(9, "cy2", "Cy"), "opened", false));
    attribute(p1, "COMMIT", commit("Cy", "cy@home.io", "cy@home.io", "x"));
    assertThat(db.aliases("EMAIL", "cy@home.io")).containsExactly("UNVERIFIED|NAME_MATCH|cy1|name-only match (2 candidate(s))",
        "UNVERIFIED|NAME_MATCH|cy2|name-only match (2 candidate(s))");
  }

  @Test
  void unknownEmailNeedsATargetAndThenCredits() {
    attribute(p1, "MERGE_REQUEST", mr(user(8, "eve", "Eve"), "opened", false));
    long c = attribute(p1, "COMMIT", commit("Nobody", "ghost@x.io", "ghost@x.io", "x"));
    long alias = db.aliasId("EMAIL", "ghost@x.io", "-");
    assertThat(fails(() -> db.identities.verify(alias, null, "mgr")).getStatusCode().value()).isEqualTo(400);
    assertThat(fails(() -> db.identities.verify(alias, 999L, "mgr")).getStatusCode().value()).isEqualTo(404);
    assertThat(fails(() -> db.identities.verify(424242, 1L, "mgr")).getStatusCode().value()).isEqualTo(404);
    db.identities.verify(alias, db.developerId("eve"), "mgr");
    assertThat(db.aliases("EMAIL", "ghost@x.io")).containsExactly("VERIFIED|MANUAL|eve|-");
    assertThat(credited("eve")).contains(c);
    assertThat(db.identities.aliases("VERIFIED")).extracting(IdentityService.Alias::aliasValue).containsExactly("ghost@x.io");
    assertThat(db.identities.aliases("UNVERIFIED")).isEmpty();
    // a manual decision is final: a later GitLab profile claim by someone else stays unverified
    seen(p1, user(9, "fay", "Fay").put("public_email", "ghost@x.io"));
    assertThat(db.aliases("EMAIL", "ghost@x.io")).containsExactly("VERIFIED|MANUAL|eve|-",
        "UNVERIFIED|GITLAB_PROFILE|fay|-");
    // rejecting the verified alias removes its credit
    db.identities.reject(db.aliasId("EMAIL", "ghost@x.io", "eve"), "mgr");
    assertThat(credited("eve")).doesNotContain(c);
    assertThat(fails(() -> db.identities.reject(db.aliasId("EMAIL", "ghost@x.io", "eve"), "mgr")).getStatusCode().value())
        .isEqualTo(409);
    assertThat(fails(() -> db.identities.reject(424242, "mgr")).getStatusCode().value()).isEqualTo(404);
  }

  @Test
  void laterProfileClaimVerifiesSightingsRetroactively() {
    long c = attribute(p1, "COMMIT", commit("Gus", "gus@x.io", "gus@x.io", "x"));
    attribute(p1, "MERGE_REQUEST", mr(user(10, "hal", "Gus"), "opened", false)); // a namesake, seen after the sighting
    assertThat(db.aliases("EMAIL", "gus@x.io")).containsExactly("UNVERIFIED|SIGHTING|-|no GitLab profile has this email");
    seen(p1, user(11, "gus", "Gus").put("public_email", "gus@x.io"));
    assertThat(db.aliases("EMAIL", "gus@x.io")).containsExactly("VERIFIED|GITLAB_PROFILE|gus|-");
    assertThat(credited("gus")).contains(c);
  }

  @Test
  void profileClaimUpgradesItsOwnNameSuggestion() {
    attribute(p1, "MERGE_REQUEST", mr(user(12, "ida", "Ida"), "opened", false));
    attribute(p1, "MERGE_REQUEST", mr(user(13, "ida2", "Ida"), "opened", false));
    attribute(p1, "COMMIT", commit("Ida", "ida@x.io", "ida@x.io", "x"));
    seen(p1, user(12, "ida", "Ida").put("public_email", "ida@x.io"));
    assertThat(db.aliases("EMAIL", "ida@x.io")).containsExactly("VERIFIED|GITLAB_PROFILE|ida|-");
  }

  @Test
  void sonarAuthorIsOnlySuggestedEvenWhenItMatchesAVerifiedEmail() {
    seen(p1, user(14, "jo", "Jo").put("public_email", "jo@x.io"));
    long link = db.sonarLink("g/one", "k:one");
    ObjectNode issue = JSON.createObjectNode();
    issue.set("issue", JSON.createObjectNode().put("author", "jo@x.io"));
    long v = db.sonarVersion(link, "SONAR_ISSUE", issue.toString());
    db.attribution.attribute(v);
    long again = db.sonarVersion(link, "SONAR_ISSUE", issue.toString());
    db.attribution.attribute(again);
    ObjectNode other = JSON.createObjectNode();
    other.set("issue", JSON.createObjectNode().put("author", "zed"));
    db.attribution.attribute(db.sonarVersion(link, "SONAR_ISSUE", other.toString()));
    assertThat(db.aliases("SONAR_AUTHOR", "jo@x.io"))
        .containsExactly("UNVERIFIED|EMAIL_MATCH|jo|SCM blame author matches a verified email");
    assertThat(db.aliases("SONAR_AUTHOR", "zed")).containsExactly("UNVERIFIED|SIGHTING|-|SCM blame author, no verified match");
    assertThat(credited("jo")).doesNotContain(v);
    db.identities.verify(db.aliasId("SONAR_AUTHOR", "jo@x.io", "jo"), null, "mgr");
    assertThat(credited("jo")).contains(v, again);
    assertThat(db.identities.coverage(db.developerId("jo")).sourcesSeen()).containsExactly("g/one", "sonar:k:one");
  }

  @Test
  void mergeConsolidatesProfilesAcrossEndpoints() {
    long a = attribute(p1, "MERGE_REQUEST", mr(user(20, "kim", "Kim"), "opened", false));
    long other = db.project(db.gitlab2, "h/one");
    long b = attribute(other, "MERGE_REQUEST", mr(user(20, "kim2", "Kim"), "opened", false));
    long c = attribute(other, "MERGE_REQUEST", mr(user(21, "kim3", "Kim"), "opened", false));
    long kim = db.developerId("kim");
    long kim2 = db.developerId("kim2");
    long kim3 = db.developerId("kim3");
    db.identities.merge(kim3, kim2, "mgr");
    db.identities.merge(kim2, kim, "mgr");
    verify(db.audit).record(CONFIG, "DEVELOPER_MERGED", SUCCESS, "mgr", "DEVELOPER", String.valueOf(kim2), "into " + kim);
    assertThat(db.identities.canonical(kim3)).isEqualTo(kim);
    assertThat(db.identities.credits(kim2)).extracting(IdentityService.Credit::objectVersionId).containsExactly(a, b, c);
    IdentityService.Coverage cov = db.identities.coverage(kim3);
    assertThat(cov.developerId()).isEqualTo(kim);
    assertThat(cov.identities()).extracting(IdentityService.Developer::status).containsExactly("ACTIVE", "MERGED", "MERGED");
    assertThat(cov.sourcesSeen()).containsExactly("g/one", "h/one");
    assertThat(fails(() -> db.identities.merge(kim, kim, "mgr")).getStatusCode().value()).isEqualTo(400);
    assertThat(fails(() -> db.identities.merge(kim, 999, "mgr")).getStatusCode().value()).isEqualTo(404);
    assertThat(fails(() -> db.identities.merge(kim2, kim, "mgr")).getStatusCode().value()).isEqualTo(409);
    assertThat(fails(() -> db.identities.merge(kim, kim2, "mgr")).getStatusCode().value()).isEqualTo(409);
    assertThat(fails(() -> db.identities.canonical(999)).getStatusCode().value()).isEqualTo(404);
  }

  @Test
  void developerSearch() {
    attribute(p1, "MERGE_REQUEST", mr(user(30, "lee", "Lee Park"), "opened", false));
    attribute(p1, "MERGE_REQUEST", mr(user(31, "max", "Max"), "opened", false));
    assertThat(db.identities.developers(" ")).extracting(IdentityService.Developer::username).containsExactly("lee", "max");
    assertThat(db.identities.developers("PARK")).extracting(IdentityService.Developer::username).containsExactly("lee");
    assertThat(db.identities.developers("ma")).extracting(IdentityService.Developer::username).containsExactly("max");
    assertThatThrownBy(() -> db.identities.coverage(999)).isInstanceOf(ResponseStatusException.class);
  }
}
