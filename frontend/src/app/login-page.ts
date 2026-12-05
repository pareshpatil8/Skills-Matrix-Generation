import { Component, inject, signal } from '@angular/core';
import { FormBuilder, ReactiveFormsModule, Validators } from '@angular/forms';
import { ActivatedRoute, Router } from '@angular/router';
import { SessionService } from './session';

@Component({
  imports: [ReactiveFormsModule],
  selector: 'app-login-page',
  template: `
    <h1>Sign in</h1>
    <form [formGroup]="form" (ngSubmit)="submit()" novalidate>
      @if (failed()) {
        <p id="login-error" role="alert">
          Sign-in failed. Check your username and password and try again.
        </p>
      }
      <p>
        <label for="username">Username</label>
        <input
          id="username"
          formControlName="username"
          autocomplete="username"
          maxlength="100"
          [attr.aria-invalid]="invalid('username')"
          [attr.aria-describedby]="invalid('username') ? 'username-error' : null"
        />
        @if (invalid('username')) {
          <span id="username-error" role="alert">Enter your username.</span>
        }
      </p>
      <p>
        <label for="password">Password</label>
        <input
          id="password"
          type="password"
          formControlName="password"
          autocomplete="current-password"
          maxlength="128"
          [attr.aria-invalid]="invalid('password')"
          [attr.aria-describedby]="invalid('password') ? 'password-error' : null"
        />
        @if (invalid('password')) {
          <span id="password-error" role="alert">Enter your password.</span>
        }
      </p>
      <button type="submit" [disabled]="busy()">Sign in</button>
    </form>
  `,
})
export class LoginPage {
  private readonly session = inject(SessionService);
  private readonly router = inject(Router);
  private readonly returnUrl = inject(ActivatedRoute).snapshot.queryParamMap.get('returnUrl');
  protected readonly form = inject(FormBuilder).nonNullable.group({
    username: ['', Validators.required],
    password: ['', Validators.required],
  });
  protected readonly failed = signal(false);
  protected readonly busy = signal(false);

  constructor() {
    // Primes the XSRF cookie (a 401 is expected and ignored) so the first sign-in works.
    void this.session.load();
  }

  protected invalid(name: 'username' | 'password') {
    const c = this.form.controls[name];
    return c.touched && c.invalid;
  }

  protected async submit() {
    this.form.markAllAsTouched();
    if (this.form.invalid) return;
    this.busy.set(true);
    const { username, password } = this.form.getRawValue();
    const ok = await this.session.login(username, password);
    this.busy.set(false);
    this.failed.set(!ok);
    // Only same-origin paths: "//host" and "/\host" would be open redirects.
    const to = this.returnUrl;
    if (ok) await this.router.navigateByUrl(to && /^\/(?![/\\])/.test(to) ? to : '/ui-02');
  }
}
