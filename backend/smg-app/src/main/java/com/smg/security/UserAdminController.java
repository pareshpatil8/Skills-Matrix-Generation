package com.smg.security;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Minimal user administration for UI-16. shortcut: no paging on the user list, add it if accounts exceed a few hundred. */
@RestController
@RequestMapping("/api/v1/users")
@PreAuthorize("hasAuthority('MANAGE_USERS')")
class UserAdminController {
  record CreateUser(@NotNull @Size(max = 100) String username, @NotBlank @Size(max = 200) String displayName,
      @NotNull @Size(max = 128) String password, @NotNull @Size(max = 20) List<@NotBlank @Size(max = 64) String> roles) {
    @Override
    public String toString() { // request bodies are DEBUG-logged by Spring MVC
      return "CreateUser[username=" + username + ", roles=" + roles + ", password=[PROTECTED]]";
    }
  }

  enum Status { ACTIVE, DISABLED }

  record StatusChange(@NotNull Status status) {}

  private final UserService users;

  UserAdminController(UserService users) {
    this.users = users;
  }

  @GetMapping
  List<UserService.UserView> list() {
    return users.list();
  }

  @GetMapping("/sessions")
  List<UserService.SessionView> sessions() {
    return users.activeSessions();
  }

  @DeleteMapping("/sessions/{id}")
  ResponseEntity<Void> revokeSession(@PathVariable("id") @Size(max = 36) String id, Authentication auth) {
    users.revokeSession(id, auth.getName());
    return ResponseEntity.noContent().build();
  }

  @GetMapping("/roles")
  List<String> roles() {
    return users.roles();
  }

  @PostMapping
  ResponseEntity<Void> create(@Valid @RequestBody CreateUser body, Authentication auth) {
    long id = users.create(body.username(), body.displayName(), body.password(), body.roles(), auth.getName());
    return ResponseEntity.created(URI.create("/api/v1/users/" + id)).build();
  }

  @PutMapping("/{id}/status")
  ResponseEntity<Void> status(@PathVariable("id") long id, @Valid @RequestBody StatusChange body, Authentication auth) {
    users.refuseSelf(id, auth.getName());
    users.setStatus(id, body.status().name(), auth.getName());
    return ResponseEntity.noContent().build();
  }

  @PostMapping("/{id}/unlock")
  ResponseEntity<Void> unlock(@PathVariable("id") long id, Authentication auth) {
    users.refuseSelf(id, auth.getName());
    users.unlock(id, auth.getName());
    return ResponseEntity.noContent().build();
  }

  @PutMapping("/{id}/roles/{role}")
  ResponseEntity<Void> grant(@PathVariable("id") long id, @PathVariable("role") @Size(max = 64) String role, Authentication auth) {
    users.refuseSelf(id, auth.getName());
    users.grant(id, role, auth.getName());
    return ResponseEntity.noContent().build();
  }

  @DeleteMapping("/{id}/roles/{role}")
  ResponseEntity<Void> revoke(@PathVariable("id") long id, @PathVariable("role") @Size(max = 64) String role, Authentication auth) {
    users.refuseSelf(id, auth.getName());
    users.revoke(id, role, auth.getName());
    return ResponseEntity.noContent().build();
  }
}
