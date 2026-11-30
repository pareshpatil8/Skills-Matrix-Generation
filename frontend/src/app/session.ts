import { HttpClient } from '@angular/common/http';
import { computed, inject, Injectable, signal } from '@angular/core';
import { catchError, firstValueFrom, of } from 'rxjs';

export interface Me {
  username: string;
  displayName: string;
  permissions: string[];
}

// Session lives only in memory; the server's HttpOnly cookie is the credential (nothing in web storage).
@Injectable({ providedIn: 'root' })
export class SessionService {
  private readonly http = inject(HttpClient);
  private readonly me = signal<Me | null>(null);
  readonly user = this.me.asReadonly();
  readonly permissions = computed(() => this.me()?.permissions ?? []);

  // Any-of: true if the user holds at least one of the codes.
  can(codes: string[]) {
    return codes.some((c) => this.permissions().includes(c));
  }

  async load() {
    try {
      this.me.set(await firstValueFrom(this.http.get<Me>('/api/v1/auth/me')));
      return true;
    } catch {
      this.clear();
      return false;
    }
  }

  async login(username: string, password: string) {
    try {
      await firstValueFrom(this.http.post('/api/v1/auth/login', { username, password }));
      return await this.load();
    } catch {
      return false;
    }
  }

  async logout() {
    await firstValueFrom(this.http.post('/api/v1/auth/logout', null).pipe(catchError(() => of(null))));
    this.clear();
  }

  clear() {
    this.me.set(null);
  }
}
