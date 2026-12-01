package com.smg.identity;

import static com.smg.identity.IdentityDb.JSON;
import static com.smg.identity.IdentityDb.array;
import static com.smg.identity.IdentityDb.commit;
import static com.smg.identity.IdentityDb.mr;
import static com.smg.identity.IdentityDb.note;
import static com.smg.identity.IdentityDb.user;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

/** PR-F021 / CR-04: roles, provenance and confidence per source version; one row per role. */
class AttributionTest {
  final IdentityDb db = new IdentityDb();
  final long project = db.project(db.gitlab, "g/app");

  @AfterEach
  void close() {
    db.close();
  }

  long attribute(String type, ObjectNode payload) {
    long v = db.version(project, type, payload.toString());
    db.attribution.attribute(v);
    return v;
  }

  @Test
  void mergeRequestRolesAreDistinctAndReviewerOnlyIsNotAuthor() {
    ObjectNode p = mr(user(10, "ann", "Ann"), "merged", false);
    ((ObjectNode) p.get("merge_request")).set("merge_user", user(50, "mo", "Mo"));
    p.set("commits", array(commit("Ann", "ann@x.io", "ann@x.io", "work")));
    p.set("discussions", array(JSON.createObjectNode().set("notes", array(note(user(10, "ann", "Ann"), false),
        note(user(20, "rex", "Rex"), false), note(user(20, "rex", "Rex"), false), note(user(30, "sys", "Sys"), true)))));
    p.set("approvals", JSON.createObjectNode().set("approved_by", array(JSON.createObjectNode()
        .set("user", user(40, "pat", "Pat")), JSON.createObjectNode().set("user", user(10, "ann", "Ann")),
        JSON.createObjectNode().set("user", JSON.nullNode())))); // the author's self-approval earns nothing
    long v = attribute("MERGE_REQUEST", p);
    assertThat(db.links(v)).containsExactly("AUTHOR|GITLAB_USER|ann|1.00|-", "MERGER|GITLAB_USER|mo|1.00|-",
        "REVIEWER|GITLAB_USER|rex|1.00|-", "APPROVER|GITLAB_USER|pat|1.00|-");
    assertThat(db.count("SELECT link_count FROM attribution_state WHERE object_version_id = ?", v)).isEqualTo(4);
    // the system note author is not a developer of anything; Rex got exactly one REVIEWER row
    assertThat(db.count("SELECT COUNT(*) FROM developer WHERE username = 'sys'")).isZero();
    assertThat(db.identities.credits(db.developerId("rex"))).extracting(IdentityService.Credit::role)
        .containsExactly("REVIEWER");
  }

  @Test
  void mergerFallsBackToMergedByAndOnlyForMergedRequests() {
    ObjectNode merged = mr(user(10, "ann", "Ann"), "merged", false);
    ((ObjectNode) merged.get("merge_request")).set("merged_by", user(51, "mb", "Mb"));
    assertThat(db.links(attribute("MERGE_REQUEST", merged))).containsExactly("AUTHOR|GITLAB_USER|ann|1.00|-",
        "MERGER|GITLAB_USER|mb|1.00|-");
    ObjectNode open = mr(user(10, "ann", "Ann"), "opened", false);
    ((ObjectNode) open.get("merge_request")).set("merge_user", user(50, "mo", "Mo"));
    assertThat(db.links(attribute("MERGE_REQUEST", open))).containsExactly("AUTHOR|GITLAB_USER|ann|1.00|-");
  }

  @Test
  void squashKeepsOriginalAuthorsWhenShownAndLowersConfidenceWhenUnknown() {
    ObjectNode shown = mr(user(10, "ann", "Ann"), "merged", true);
    shown.set("commits", array(commit("Bob", "Bob@X.io", "bob@x.io", "impl")));
    assertThat(db.links(attribute("MERGE_REQUEST", shown))).containsExactly("AUTHOR|GITLAB_USER|ann|1.00|-",
        "AUTHOR|ORIGINAL_COMMIT|EMAIL:bob@x.io|0.90|-");
    ObjectNode unknown = mr(user(10, "ann", "Ann"), "merged", true);
    unknown.putNull("commits");
    assertThat(db.links(attribute("MERGE_REQUEST", unknown)))
        .containsExactly("AUTHOR|GITLAB_USER|ann|0.60|squash merge, original commits unavailable");
    ObjectNode plain = mr(user(10, "ann", "Ann"), "merged", false);
    plain.set("commits", array(commit("Bob", "bob@x.io", "bob@x.io", "impl")));
    assertThat(db.links(attribute("MERGE_REQUEST", plain))).containsExactly("AUTHOR|GITLAB_USER|ann|1.00|-");
  }

  @Test
  void commitAuthorCommitterAndCoAuthorTrailers() {
    long v = attribute("COMMIT", commit("Ann", "ann@x.io", "ci@x.io", "feat\n\nCo-authored-by: Bob B <BOB@x.io>\n"
        + "Co-authored-by: Ann <ann@x.io>\nco-authored-by: Junk <not-an-email>\nSigned-off-by: Z <z@x.io>"));
    assertThat(db.links(v)).containsExactly("AUTHOR|COMMIT_METADATA|EMAIL:ann@x.io|0.90|-",
        "COMMITTER|COMMIT_METADATA|EMAIL:ci@x.io|0.90|-",
        "CO_AUTHOR|CO_AUTHOR_TRAILER|EMAIL:bob@x.io|0.50|self-declared trailer");
    assertThat(db.aliases("EMAIL", "bob@x.io")).containsExactly("UNVERIFIED|SIGHTING|-|no GitLab profile has this email");
    assertThat(db.aliases("EMAIL", "z@x.io")).isEmpty();
  }

  @Test
  void sameCommitterAsAuthorAndMissingEmailsAddNothing() {
    assertThat(db.links(attribute("COMMIT", commit("Ann", "ann@x.io", "ANN@x.io", "x"))))
        .containsExactly("AUTHOR|COMMIT_METADATA|EMAIL:ann@x.io|0.90|-");
    ObjectNode none = JSON.createObjectNode().put("author_email", "no-at-sign").put("committer_email", "@x.io");
    long v = attribute("COMMIT", none);
    assertThat(db.links(v)).isEmpty();
    ObjectNode coOnly = JSON.createObjectNode().put("message", "Co-authored-by: Cy <cy@x.io>");
    assertThat(db.links(attribute("COMMIT", coOnly)))
        .containsExactly("CO_AUTHOR|CO_AUTHOR_TRAILER|EMAIL:cy@x.io|0.50|self-declared trailer");
    ObjectNode tooLong = JSON.createObjectNode().put("author_email", "a".repeat(316) + "@x.io");
    assertThat(db.links(attribute("COMMIT", tooLong))).isEmpty();
    ObjectNode longest = JSON.createObjectNode().put("author_email", "a".repeat(315) + "@x.io");
    assertThat(db.links(attribute("COMMIT", longest))).hasSize(1);
  }

  @Test
  void cherryPickKeepsAuthorAtLowerConfidence() {
    long v = attribute("COMMIT", commit("Ann", "ann@x.io", "bob@x.io", "fix\n\n(cherry picked from commit abc123)"));
    assertThat(db.links(v)).containsExactly(
        "AUTHOR|CHERRY_PICK|EMAIL:ann@x.io|0.60|cherry-pick, original authorship unverified",
        "COMMITTER|CHERRY_PICK|EMAIL:bob@x.io|0.60|cherry-pick, original authorship unverified");
  }

  @Test
  void pipelineTriggerAndUserlessPipeline() {
    ObjectNode p = JSON.createObjectNode();
    p.set("pipeline", JSON.createObjectNode().set("user", user(60, "pia", "Pia")));
    assertThat(db.links(attribute("PIPELINE", p))).containsExactly("PIPELINE_TRIGGER|GITLAB_USER|pia|1.00|-");
    ObjectNode none = JSON.createObjectNode();
    none.set("pipeline", JSON.createObjectNode().put("id", 1));
    long v = attribute("PIPELINE", none);
    assertThat(db.links(v)).isEmpty();
    assertThat(db.count("SELECT link_count FROM attribution_state WHERE object_version_id = ?", v)).isZero();
  }

  @Test
  void sonarAuthorIsLowConfidenceBlameAndOtherSonarObjectsHaveNoPeople() {
    long link = db.sonarLink("g/app", "k:app");
    ObjectNode issue = JSON.createObjectNode();
    issue.set("issue", JSON.createObjectNode().put("author", " Dev@X.io "));
    long v = db.sonarVersion(link, "SONAR_ISSUE", issue.toString());
    assertThat(db.attribution.attribute(v)).isEqualTo(1);
    assertThat(db.links(v))
        .containsExactly("SONAR_AUTHOR|SCM_BLAME|SONAR_AUTHOR:dev@x.io|0.30|SCM blame, not proof of introducing the issue");
    ObjectNode anonymous = JSON.createObjectNode();
    anonymous.set("issue", JSON.createObjectNode().put("author", ""));
    long a = db.sonarVersion(link, "SONAR_ISSUE", anonymous.toString());
    assertThat(db.attribution.attribute(a)).isZero();
    long m = db.sonarVersion(link, "SONAR_MEASURES", "{\"measures\":[]}");
    assertThat(db.attribution.attribute(m)).isZero();
    assertThat(db.count("SELECT COUNT(*) FROM attribution_state WHERE object_version_id IN (?, ?)", a, m)).isEqualTo(2);
  }

  @Test
  void attributionIsIdempotent() {
    long v = db.version(project, "COMMIT", commit("Ann", "ann@x.io", "ann@x.io", "x").toString());
    assertThat(db.attribution.attribute(v)).isEqualTo(1);
    assertThat(db.attribution.attribute(v)).isZero();
    assertThat(db.links(v)).hasSize(1);
  }

  @Test
  void developersFollowGitLabUserIdWithFallbacks() {
    ObjectNode ghost = mr(JSON.createObjectNode().put("username", "ghost"), "opened", false);
    assertThat(db.links(attribute("MERGE_REQUEST", ghost))).isEmpty();
    ObjectNode bare = mr(JSON.createObjectNode().put("id", 77), "opened", false);
    assertThat(db.links(attribute("MERGE_REQUEST", bare))).containsExactly("AUTHOR|GITLAB_USER|user-77|1.00|-");
    assertThat(db.jdbc.sql("SELECT display_name FROM developer WHERE gitlab_user_id = 77").query(String.class).single())
        .isEqualTo("user-77");
    // a rename updates the profile, the id stays
    attribute("MERGE_REQUEST", mr(user(77, "renamed", "N".repeat(300)), "opened", false));
    assertThat(db.jdbc.sql("SELECT username || ':' || LENGTH(display_name) FROM developer WHERE gitlab_user_id = 77")
        .query(String.class).single()).isEqualTo("renamed:255");
    attribute("MERGE_REQUEST", mr(user(77, "renamed", "Ned"), "opened", false));
    attribute("MERGE_REQUEST", mr(user(77, "re2", "Ned"), "opened", false));
    assertThat(db.jdbc.sql("SELECT username || ':' || display_name FROM developer WHERE gitlab_user_id = 77")
        .query(String.class).single()).isEqualTo("re2:Ned");
    assertThat(db.count("SELECT COUNT(*) FROM developer")).isEqualTo(1);
  }
}
