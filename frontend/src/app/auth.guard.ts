import { inject } from '@angular/core';
import {
  ActivatedRouteSnapshot,
  CanActivateFn,
  Router,
  RouterStateSnapshot,
} from '@angular/router';
import { SessionService } from './session';

export const authGuard = async (_route: ActivatedRouteSnapshot, state: RouterStateSnapshot) => {
  const session = inject(SessionService);
  const router = inject(Router);
  return (
    session.user() !== null ||
    (await session.load()) ||
    router.createUrlTree(['/login'], { queryParams: { returnUrl: state.url } })
  );
};

// Self-sufficient (guards of one route run concurrently): authenticates first, then checks the permission.
export const permissionGuard =
  (...codes: string[]): CanActivateFn =>
  async (route, state) => {
    const session = inject(SessionService);
    const router = inject(Router);
    const auth = await authGuard(route, state);
    return auth !== true ? auth : session.can(codes) || router.createUrlTree(['/access-denied']);
  };
