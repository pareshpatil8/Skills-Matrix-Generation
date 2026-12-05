import { Component, inject, signal } from '@angular/core';
import { Router, RouterLink, RouterLinkActive, RouterOutlet } from '@angular/router';
import { pages } from './pages';
import { SessionService } from './session';

@Component({
  imports: [RouterOutlet, RouterLink, RouterLinkActive],
  selector: 'app-root',
  styles: `
    .skip {
      position: absolute;
      left: -999px;
      &:focus {
        left: 0;
        z-index: 1;
        background: #fff;
        padding: 0.5rem;
      }
    }
    header {
      display: flex;
      gap: 1rem;
      align-items: baseline;
      padding: 0.5rem 1rem;
      background: #1b2a41;
      color: #fff;
    }
    .disclaimer {
      font-size: 0.85rem;
    }
    .body {
      display: flex;
    }
    nav {
      min-width: 16rem;
      padding: 1rem;
      ul {
        list-style: none;
        margin: 0;
        padding: 0;
      }
      a.active {
        font-weight: bold;
      }
    }
    main {
      flex: 1;
      padding: 1rem;
    }
  `,
  template: `
    <a class="skip" href="#main" (click)="$event.preventDefault(); main.focus()"
      >Skip to main content</a
    >
    <header>
      <strong>Skill Matrix Generator</strong>
      <span class="disclaimer">{{ disclaimer }}</span>
      @if (session.user(); as user) {
        <span>{{ user.displayName }}</span>
        <button type="button" (click)="signOut()">Sign out</button>
      }
    </header>
    @if (signOutFailed()) {
      <p role="alert">
        Sign-out failed: the server could not end your session. You are still signed in. Try again.
      </p>
    }
    <div class="body">
      <nav aria-label="Main">
        <ul>
          @for (p of pages; track p.id) {
            @if (session.can(p.permission)) {
              <li>
                <a [routerLink]="p.path" routerLinkActive="active" ariaCurrentWhenActive="page"
                  >{{ p.id }} {{ p.title }}</a
                >
              </li>
            }
          }
        </ul>
      </nav>
      <main id="main" tabindex="-1" #main><router-outlet /></main>
    </div>
  `,
})
export class App {
  protected readonly pages = pages;
  protected readonly session = inject(SessionService);
  private readonly router = inject(Router);
  protected readonly disclaimer =
    'Evidence-based engineering advisory; does not measure all dimensions of professional performance.';

  protected readonly signOutFailed = signal(false);

  protected async signOut() {
    const ok = await this.session.logout();
    this.signOutFailed.set(!ok);
    if (ok) await this.router.navigateByUrl('/login');
  }
}
