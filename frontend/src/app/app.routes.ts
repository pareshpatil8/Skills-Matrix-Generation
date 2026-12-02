import { Type } from '@angular/core';
import { Routes } from '@angular/router';
import { AccessDeniedPage } from './access-denied-page';
import { AdminPage } from './admin-page';
import { AssessmentLaunchPage } from './assessment-launch-page';
import { AiAdminPage } from './ai-admin-page';
import { authGuard, permissionGuard } from './auth.guard';
import { DirectoryPage } from './directory-page';
import { EvidencePage } from './evidence-page';
import { JobsPage } from './jobs-page';
import { LoginPage } from './login-page';
import { MethodologyPage } from './methodology-page';
import { OverviewPage } from './overview-page';
import { pages } from './pages';
import { PilotPage } from './pilot-page';
import { ProfilePage } from './profile-page';
import { ProgressionPage } from './progression-page';
import { ReportsPage } from './reports-page';
import { SourcesPage } from './sources-page';
import { StaffingPage } from './staffing-page';
import { TeamPage } from './team-page';
import { TaxonomyPage } from './taxonomy-page';

const built: Record<string, Type<unknown>> = {
  'UI-02': OverviewPage,
  'UI-03': DirectoryPage,
  'UI-04': ProfilePage,
  'UI-05': EvidencePage,
  'UI-06': ProgressionPage,
  'UI-07': TeamPage,
  'UI-08': StaffingPage,
  'UI-09': AssessmentLaunchPage,
  'UI-10': JobsPage,
  'UI-11': SourcesPage,
  'UI-12': TaxonomyPage,
  'UI-13': MethodologyPage,
  'UI-14': AiAdminPage,
  'UI-15': ReportsPage,
  'UI-16': AdminPage,
  'UI-17': PilotPage,
};

const page = ({
  id,
  title,
  path,
  permission,
}: {
  id: string;
  title: string;
  path: string;
  permission: string[];
}) => ({
  path,
  title: `${title} (${id})`,
  component: built[id],
  canActivate: [permissionGuard(...permission)],
});

// The landing page is UI-02, served at the root as well as at its own path.
export const routes: Routes = [
  { path: 'login', title: 'Sign in (UI-01)', component: LoginPage },
  {
    path: 'access-denied',
    title: 'Access denied',
    component: AccessDeniedPage,
    canActivate: [authGuard],
  },
  page({ ...pages[0], path: '' }),
  ...pages.map(page),
];
