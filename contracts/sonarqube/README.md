# SonarQube contract fixtures (T02a)

Base for sources: `SRC/` = `https://raw.githubusercontent.com/SonarSource/sonarqube/master/server/sonar-webserver-webapi/src/main/` (`resources/org/sonar/server/...` for examples, `java/org/sonar/server/...` for the `*Action.java` definitions). The examples are the open-source repo's own, so values (e.g. version `6.3.0.1234`) are illustrative and old; field names are what matter. Status: SRC verbatim, DER derived, ASM assumed (T02b must verify).

| Endpoint | File | Status | Source |
|---|---|---|---|
| `GET /api/server/version` (plain text) | `server-version.txt` | SRC | `resources/.../platform/ws/example-server-version.txt` |
| `GET /api/system/status` | `system-status.json` | SRC | `resources/.../platform/ws/example-status.json`, `StatusAction.java` |
| `GET /api/webservices/list` | `webservices-list.json` | SRC | `resources/.../ws/ws/list-example.json`, `ws/ws/ListAction.java` |
| same, edition probes | `webservices-list.community.json`, `webservices-list.developer.json` | DER (minimal; developer adds `api/project_pull_requests`) | shape of `webservices-list.json` |
| `GET /api/components/search_projects` | `components-search-projects.json` | SRC | `resources/.../component/ws/search_projects-example.json`, `SearchProjectsAction.java` |
| `GET /api/measures/component?metricKeys=coverage,bugs,vulnerabilities,code_smells,duplicated_lines_density` | `measures-component.json` | DER (shape of `measure/ws/component-example.json`, metric list swapped) | `resources/.../measure/ws/component-example.json`, `ComponentAction.java` |
| `GET /api/issues/search` | `issues-search.json` | SRC | `resources/.../issue/ws/search-example.json`, `SearchAction.java` |
| `GET /api/project_branches/list?project=` | `project-branches-list.json` | SRC | `resources/.../branch/ws/list-example.json`, `branch/ws/ListAction.java` |
| `GET /api/project_analyses/search?project=&ps=500` (T41) | `project-analyses-search.json` | DER (shape of `projectanalysis/ws/search-example.json`; `revision` optional) | `resources/.../projectanalysis/ws/search-example.json`, `SearchAction.java` |
| `GET /api/project_pull_requests/list?project=` (Developer+) | `project-pull-requests-list.json` | ASM: closed-source endpoint, not in the OSS repo; shape recalled from public web API docs | none in repo |
| same on Community | `project-pull-requests-list.community-absent.json` | ASM: 404 unknown-url expected | none in repo |

CR-05 notes:
- `issues/search` `author` is documented as "SCM accounts" (`PARAM_AUTHOR`), i.e. the blame email/name at the time of analysis, not a GitLab identity and not MR-scoped. Never credit a developer from it without an identity-mapping step.
- Community has no PR analysis and (without the branch plugin) only the main branch; `api/project_branches/list` therefore returns the main branch only. Detect with `api/webservices/list` (path present?) and treat 404 as "unsupported".
- `measures/component` is permission-gated: Browse or Execute Analysis; from 2026.6 missing permission returns 404 instead of 403.
- The measure keys `bugs`, `vulnerabilities`, `code_smells` were marked deprecated in 10.x (some un-deprecated in 10.8); check `api/metrics/search` at T02b rather than assume.
- Page size max 500 for `search_projects`; `issues/search` is capped at 10,000 results (standard Elasticsearch window; ASM, verify).
