import { Routes } from '@angular/router';
import { AccessDeniedPage } from './access-denied-page';
import { authGuard, permissionGuard } from './auth.guard';
import { LoginPage } from './login-page';
import { pages } from './pages';
import { PlaceholderPage } from './placeholder-page';
import { SourcesPage } from './sources-page';

const page = ({ id, title, path, permission }: { id: string; title: string; path: string; permission: string[] }) => ({
  path,
  title: `${title} (${id})`,
  component: id === 'UI-11' ? SourcesPage : PlaceholderPage,
  canActivate: [permissionGuard(...permission)],
});

// The landing page is UI-02, served at the root as well as at its own path.
export const routes: Routes = [
  { path: 'login', title: 'Sign in (UI-01)', component: LoginPage },
  { path: 'access-denied', title: 'Access denied', component: AccessDeniedPage, canActivate: [authGuard] },
  page({ ...pages[0], path: '' }),
  ...pages.map(page),
];
