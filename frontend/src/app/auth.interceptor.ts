import { HttpErrorResponse, HttpInterceptorFn } from '@angular/common/http';
import { inject } from '@angular/core';
import { Router } from '@angular/router';
import { catchError, throwError } from 'rxjs';
import { SessionService } from './session';

// 401: session is gone, sign in again and come back. 403: the server refused, show access denied.
export const authInterceptor: HttpInterceptorFn = (req, next) => {
  const session = inject(SessionService);
  const router = inject(Router);
  return next(req.clone({ withCredentials: true })).pipe(
    catchError((e: HttpErrorResponse) => {
      if (!req.url.startsWith('/api/v1/auth/')) {
        if (e.status === 401) {
          session.clear();
          router.navigate(['/login'], { queryParams: { returnUrl: router.url } });
        } else if (e.status === 403) {
          router.navigateByUrl('/access-denied');
        }
      }
      return throwError(() => e);
    }),
  );
};
