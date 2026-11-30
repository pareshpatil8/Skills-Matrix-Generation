import { Routes } from '@angular/router';
import { authGuard } from './auth.guard';
import { pages } from './pages';
import { PlaceholderPage } from './placeholder-page';

const page = ({ id, title, path }: { id: string; title: string; path: string }) => ({
  path,
  title: `${title} (${id})`,
  component: PlaceholderPage,
  canActivate: [authGuard],
});

// The landing page is UI-02, served at the root as well as at its own path.
export const routes: Routes = [
  { path: 'login', title: 'Sign in (UI-01)', component: PlaceholderPage },
  page({ ...pages[0], path: '' }),
  ...pages.map(page),
];
